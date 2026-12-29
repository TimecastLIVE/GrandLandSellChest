package com.grandland.sellchest;

import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class GrandLandSellChestPlugin extends JavaPlugin implements Listener, TabCompleter {

    private static final BlockFace[] HORIZONTAL_FACES = {
        BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    };

    private NamespacedKey sellChestKey;
    private NamespacedKey labelKey;
    private Economy economy;

    // EconomyShopGUI-Premium reflection handles (zero compile-time dep on paid JAR)
    private Method esguiGetSellPrice;
    private Method esguiSellItem;
    private Method sellPriceGetPrices;
    private Method sellPriceGetShopItem;
    private boolean esguiReady;

    // Config values
    private double chestPrice;
    private double convenienceFee;
    private LocalTime dailySellTime;
    private int defaultLimit;
    private boolean onlyLoadedChunks;
    private String currencySymbol;

    // Persistent data
    private File dataFile;
    private final Map<String, ChestRecord> chests = new LinkedHashMap<>();
    private final Map<UUID, PendingNotice> pendingNotices = new HashMap<>();
    private String lastRunDate = "";

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        this.sellChestKey = new NamespacedKey(this, "sell_chest");
        this.labelKey = new NamespacedKey(this, "sell_chest_label");
        this.dataFile = new File(getDataFolder(), "data.yml");

        if (!setupVault()) {
            getLogger().severe("Vault Economy not found! Disabling GrandLandSellChest.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        setupEconomyShopGUI();
        loadData();

        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("sellchest") != null) {
            getCommand("sellchest").setExecutor(this);
            getCommand("sellchest").setTabCompleter(this);
        }

        // Check every 30 seconds for daily sweep time
        Bukkit.getScheduler().runTaskTimer(this, this::checkDailySchedule, 200L, 600L);

        getLogger().info("GrandLandSellChest v" + getDescription().getVersion()
            + " enabled (" + chests.size() + " chests registered, daily sweep at "
            + dailySellTime.format(DateTimeFormatter.ofPattern("HH:mm"))
            + ", ESGUI hook=" + esguiReady + ").");
    }

    @Override
    public void onDisable() {
        saveData();
    }

    private void loadSettings() {
        reloadConfig();
        this.chestPrice = getConfig().getDouble("chest-price", 50000.0);
        this.convenienceFee = Math.max(0.0, Math.min(0.95, getConfig().getDouble("convenience-fee", 0.15)));
        this.defaultLimit = Math.max(1, getConfig().getInt("default-limit", 2));
        this.onlyLoadedChunks = getConfig().getBoolean("only-loaded-chunks", false);
        this.currencySymbol = getConfig().getString("currency-symbol", "\u26C3");

        String timeStr = getConfig().getString("daily-sell-time", "23:55");
        try {
            this.dailySellTime = LocalTime.parse(timeStr, DateTimeFormatter.ofPattern("H:mm"));
        } catch (Exception e) {
            getLogger().warning("Invalid daily-sell-time '" + timeStr + "', defaulting to 23:55.");
            this.dailySellTime = LocalTime.of(23, 55);
        }
    }

    private boolean setupVault() {
        if (getServer().getPluginManager().getPlugin("Vault") == null) {
            return false;
        }
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) {
            return false;
        }
        this.economy = rsp.getProvider();
        return this.economy != null;
    }

    private void setupEconomyShopGUI() {
        try {
            Class<?> hookClass = Class.forName("me.gypopo.economyshopgui.api.EconomyShopGUIHook");
            Class<?> shopItemClass = Class.forName("me.gypopo.economyshopgui.objects.ShopItem");
            Class<?> sellPriceClass = Class.forName("me.gypopo.economyshopgui.api.objects.SellPrice");

            this.esguiGetSellPrice = hookClass.getMethod("getSellPrice", OfflinePlayer.class, ItemStack.class);
            this.esguiSellItem = hookClass.getMethod("sellItem", shopItemClass, int.class);
            this.sellPriceGetPrices = sellPriceClass.getMethod("getPrices");
            this.sellPriceGetShopItem = sellPriceClass.getMethod("getShopItem");
            this.esguiReady = true;
        } catch (Exception e) {
            this.esguiReady = false;
            getLogger().severe("Failed to hook EconomyShopGUIHook: " + e.getMessage());
        }
    }

    // -------------------- Daily Schedule & Sweep --------------------

    private void checkDailySchedule() {
        LocalDate today = LocalDate.now();
        String todayStr = today.toString();
        if (todayStr.equals(lastRunDate)) {
            return;
        }
        if (!LocalTime.now().isBefore(dailySellTime)) {
            lastRunDate = todayStr;
            saveData();
            runDailySweep(false);
        }
    }

    private SweepSummary runDailySweep(boolean manual) {
        if (!esguiReady) {
            setupEconomyShopGUI();
            if (!esguiReady) {
                getLogger().warning("Skipping Auto-Sell Chest sweep: EconomyShopGUIHook not available.");
                return new SweepSummary(0, 0, 0, 0.0);
            }
        }

        Map<UUID, OwnerSweepResult> perOwner = new LinkedHashMap<>();
        int chestsProcessed = 0;
        int totalItemsSold = 0;
        double totalPaid = 0.0;
        boolean dirty = false;

        Iterator<Map.Entry<String, ChestRecord>> it = chests.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ChestRecord> entry = it.next();
            ChestRecord rec = entry.getValue();
            World world = Bukkit.getWorld(rec.world);
            if (world == null) {
                continue;
            }

            int cx = rec.x >> 4;
            int cz = rec.z >> 4;
            boolean alreadyLoaded = world.isChunkLoaded(cx, cz);
            if (onlyLoadedChunks && !alreadyLoaded) {
                continue;
            }

            // Access chunk briefly without force-loading it (never acts as a chunk loader)
            if (!alreadyLoaded) {
                world.getChunkAt(cx, cz);
            }

            Block block = world.getBlockAt(rec.x, rec.y, rec.z);
            BlockState state = block.getState();
            if (!(state instanceof Chest chest)) {
                removeLabel(rec, entry.getKey());
                it.remove();
                dirty = true;
                getLogger().info("Pruned missing Auto-Sell Chest at " + entry.getKey() + " (owner " + rec.ownerName + ").");
                continue;
            }

            OfflinePlayer owner = Bukkit.getOfflinePlayer(rec.owner);
            Inventory inv = chest.getBlockInventory();

            double chestEarned = 0.0;
            int chestItems = 0;
            Map<String, Integer> chestItemQtys = new LinkedHashMap<>();
            Map<String, Double> chestItemPayouts = new LinkedHashMap<>();

            for (int slot = 0; slot < inv.getSize(); slot++) {
                ItemStack stack = inv.getItem(slot);
                if (stack == null || stack.getType() == Material.AIR || stack.getAmount() <= 0) {
                    continue;
                }

                SlotSale sale = evaluateAndSellSlot(owner, stack);
                if (sale != null && sale.payout > 0.0) {
                    String itemLabel = prettyMaterialName(stack.getType());
                    inv.setItem(slot, null);
                    chestEarned += sale.payout;
                    chestItems += sale.amount;
                    chestItemQtys.merge(itemLabel, sale.amount, Integer::sum);
                    chestItemPayouts.merge(itemLabel, sale.payout, Double::sum);
                }
            }

            if (chestItems > 0 && chestEarned > 0.0) {
                double rounded = round2(chestEarned);
                rec.totalEarned = round2(rec.totalEarned + rounded);
                rec.totalItems += chestItems;
                dirty = true;

                OwnerSweepResult ownerRes = perOwner.computeIfAbsent(rec.owner, k -> new OwnerSweepResult(rec.ownerName));
                ownerRes.earned = round2(ownerRes.earned + rounded);
                ownerRes.items += chestItems;
                ownerRes.chests++;
                for (Map.Entry<String, Integer> ie : chestItemQtys.entrySet()) {
                    ownerRes.itemQtys.merge(ie.getKey(), ie.getValue(), Integer::sum);
                }
                for (Map.Entry<String, Double> pe : chestItemPayouts.entrySet()) {
                    ownerRes.itemPayouts.merge(pe.getKey(), pe.getValue(), (a, b) -> round2(a + b));
                }

                chestsProcessed++;
                totalItemsSold += chestItems;
                totalPaid = round2(totalPaid + rounded);
            }
        }

        // Deposit per owner & notify
        for (Map.Entry<UUID, OwnerSweepResult> e : perOwner.entrySet()) {
            UUID uuid = e.getKey();
            OwnerSweepResult res = e.getValue();
            if (res.earned <= 0.0) continue;

            OfflinePlayer owner = Bukkit.getOfflinePlayer(uuid);
            EconomyResponse resp = economy.depositPlayer(owner, res.earned);
            if (!resp.transactionSuccess()) {
                getLogger().warning("Failed to deposit " + res.earned + " to " + res.ownerName + ": " + resp.errorMessage);
                continue;
            }

            boolean reported = false;
            for (Map.Entry<String, Integer> ie : res.itemQtys.entrySet()) {
                String iName = ie.getKey();
                int iQty = ie.getValue();
                double iNet = round2(res.itemPayouts.getOrDefault(iName, 0.0));
                double iGross = convenienceFee < 0.99 ? round2(iNet / (1.0 - convenienceFee)) : iNet;
                double iFee = Math.max(0.0, round2(iGross - iNet));
                if (recordActivityReport(
                    uuid, res.ownerName, "sellchest", "sweep", "Auto-Sell Chest",
                    iName, iQty, iNet, iGross, iFee,
                    res.chests + " chest(s) · " + Math.round(convenienceFee * 100) + "% fee"
                )) {
                    reported = true;
                }
            }

            Player online = Bukkit.getPlayer(uuid);
            if (online != null && online.isOnline()) {
                online.sendMessage(color("&8[&6Auto-Sell Chest&8] &aSold &e" + res.items
                    + " &aitem(s) from &e" + res.chests + " &achest(s) for &e"
                    + formatMoney(res.earned) + " &7(after " + Math.round(convenienceFee * 100) + "% fee)."));
            } else if (!reported) {
                PendingNotice notice = pendingNotices.computeIfAbsent(uuid, k -> new PendingNotice());
                notice.earned = round2(notice.earned + res.earned);
                notice.items += res.items;
                notice.chests = Math.max(notice.chests, res.chests);
                dirty = true;
            }
        }

        if (dirty) {
            saveData();
        }

        getLogger().info((manual ? "[Manual] " : "[Daily] ")
            + "Auto-Sell Chest sweep complete: " + chestsProcessed + " chest(s), "
            + totalItemsSold + " item(s), " + formatMoney(totalPaid) + " paid across "
            + perOwner.size() + " player(s).");

        return new SweepSummary(chestsProcessed, perOwner.size(), totalItemsSold, totalPaid);
    }

    @SuppressWarnings("unchecked")
    private SlotSale evaluateAndSellSlot(OfflinePlayer owner, ItemStack stack) {
        try {
            Optional<?> opt = (Optional<?>) esguiGetSellPrice.invoke(null, owner, stack);
            if (opt == null || opt.isEmpty()) {
                return null;
            }
            Object sellPrice = opt.get();
            Map<?, Double> prices = (Map<?, Double>) sellPriceGetPrices.invoke(sellPrice);
            if (prices == null || prices.isEmpty()) {
                return null;
            }

            double rawTotal = 0.0;
            for (Double val : prices.values()) {
                if (val != null && val > 0.0) {
                    rawTotal += val;
                }
            }
            if (rawTotal <= 0.0) {
                return null;
            }

            Object shopItem = sellPriceGetShopItem.invoke(sellPrice);
            if (shopItem == null) {
                return null;
            }

            // Update Global Dynamic Pricing stock/price in EconomyShopGUI
            esguiSellItem.invoke(null, shopItem, stack.getAmount());

            double netPayout = rawTotal * (1.0 - convenienceFee);
            return new SlotSale(stack.getAmount(), netPayout);
        } catch (Exception e) {
            getLogger().warning("Error evaluating Auto-Sell slot (" + stack.getType() + "): " + e.getMessage());
            return null;
        }
    }

    // -------------------- Events --------------------

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        PendingNotice notice = pendingNotices.remove(player.getUniqueId());
        if (notice != null && notice.earned > 0.0) {
            saveData();
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (player.isOnline()) {
                    player.sendMessage(color("&8[&6Auto-Sell Chest&8] &aWhile you were away, your Auto-Sell Chests sold &e"
                        + notice.items + " &aitem(s) for &e" + formatMoney(notice.earned)
                        + " &7(after " + Math.round(convenienceFee * 100) + "% fee)!"));
                }
            }, 40L);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        ItemStack hand = event.getItemInHand();
        Block placed = event.getBlockPlaced();

        boolean isSellChestItem = isSellChestItem(hand);

        // Prevent a normal chest from merging into a double chest with an Auto-Sell Chest
        if (!isSellChestItem && placed.getType() == Material.CHEST) {
            if (hasAdjacentSellChest(placed)) {
                event.setCancelled(true);
                player.sendMessage(color("&cYou cannot place a regular chest directly next to an Auto-Sell Chest."));
            }
            return;
        }

        if (!isSellChestItem) {
            return;
        }

        if (!player.hasPermission("grandlandsellchest.use") && !player.hasPermission("grandlandsellchest.admin")) {
            event.setCancelled(true);
            player.sendMessage(color("&cYou need &3Industrialist &crank or higher to place Auto-Sell Chests."));
            return;
        }

        // Prevent merging into a double chest
        for (BlockFace face : HORIZONTAL_FACES) {
            Block rel = placed.getRelative(face);
            if (rel.getType() == Material.CHEST || rel.getType() == Material.TRAPPED_CHEST) {
                event.setCancelled(true);
                player.sendMessage(color("&cAuto-Sell Chests must be single chests (cannot be placed adjacent to another chest)."));
                return;
            }
        }

        int current = countOwnedChests(player.getUniqueId());
        int limit = getLimit(player);
        if (current >= limit && !player.hasPermission("grandlandsellchest.admin")) {
            event.setCancelled(true);
            player.sendMessage(color("&cYou have reached your Auto-Sell Chest limit (&e" + current + "/" + limit + "&c)."));
            return;
        }

        String key = locKey(placed.getLocation());
        ChestRecord rec = new ChestRecord(
            placed.getWorld().getName(),
            placed.getX(), placed.getY(), placed.getZ(),
            player.getUniqueId(), player.getName(),
            System.currentTimeMillis(), 0.0, 0L, null
        );
        if (placed.getState() instanceof Chest chestState) {
            chestState.setCustomName(color("&6&lAuto-Sell Chest"));
            chestState.update(true, false);
        }
        rec.labelUuid = spawnLabel(placed.getLocation(), rec, key);
        chests.put(key, rec);
        saveData();

        player.sendMessage(color("&8[&6Auto-Sell Chest&8] &aPlaced! (&e" + (current + 1) + "/" + limit
            + "&a) — sells daily at &e" + dailySellTime.format(DateTimeFormatter.ofPattern("HH:mm"))
            + " &7(pays " + Math.round((1.0 - convenienceFee) * 100) + "% of shop value)."));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        String key = locKey(block.getLocation());
        ChestRecord rec = chests.get(key);
        if (rec == null) {
            return;
        }

        Player player = event.getPlayer();
        boolean isOwner = rec.owner.equals(player.getUniqueId());
        boolean isAdmin = player.hasPermission("grandlandsellchest.admin");
        if (!isOwner && !isAdmin) {
            event.setCancelled(true);
            player.sendMessage(color("&cOnly &e" + rec.ownerName + " &cor an Admin can break this Auto-Sell Chest."));
            return;
        }

        // Drop chest contents safely, suppress vanilla chest drop, and drop our tagged Auto-Sell Chest item
        BlockState state = block.getState();
        if (state instanceof Chest chest) {
            Inventory inv = chest.getBlockInventory();
            Location dropLoc = block.getLocation().add(0.5, 0.5, 0.5);
            for (ItemStack item : inv.getContents()) {
                if (item != null && item.getType() != Material.AIR) {
                    block.getWorld().dropItemNaturally(dropLoc, item);
                }
            }
            inv.clear();
        }

        event.setDropItems(false);
        removeLabel(rec, key);
        chests.remove(key);
        saveData();

        block.getWorld().dropItemNaturally(block.getLocation().add(0.5, 0.5, 0.5), createSellChestItem(1));
        int remaining = countOwnedChests(rec.owner);
        player.sendMessage(color("&8[&6Auto-Sell Chest&8] &ePicked up Auto-Sell Chest! &7(" + remaining + " placed)"));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        event.blockList().removeIf(b -> chests.containsKey(locKey(b.getLocation())));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        event.blockList().removeIf(b -> chests.containsKey(locKey(b.getLocation())));
    }

    // -------------------- Commands & Tab Complete --------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("grandlandsellchest.use") && !sender.hasPermission("grandlandsellchest.admin")) {
            sender.sendMessage(color("&cAuto-Sell Chests unlock at &3Industrialist &crank!"));
            return true;
        }

        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "buy" -> handleBuy(sender);
            case "status" -> handleStatus(sender);
            case "list" -> handleList(sender);
            case "run" -> handleRun(sender);
            case "give" -> handleGive(sender, args);
            case "reload" -> handleReload(sender);
            default -> handleHelp(sender);
        }
        return true;
    }

    private void handleHelp(CommandSender sender) {
        String timeStr = dailySellTime.format(DateTimeFormatter.ofPattern("HH:mm"));
        sender.sendMessage(color("&8&m-----------------------------------------------------"));
        sender.sendMessage(color("&6&lGrand Land Auto-Sell Chests &7(Industrialist+)"));
        sender.sendMessage(color("&7• &e/sellchest buy &7— Purchase an Auto-Sell Chest (&e" + formatMoney(chestPrice) + "&7)"));
        sender.sendMessage(color("&7• &e/sellchest status &7— View your chest count, limit & earnings"));
        sender.sendMessage(color("&7• &e/sellchest list &7— List coordinates of your placed chests"));
        if (sender.hasPermission("grandlandsellchest.admin")) {
            sender.sendMessage(color("&7• &c/sellchest run &7— Manually trigger a sweep now"));
            sender.sendMessage(color("&7• &c/sellchest give <player> [amt] &7— Give chest item(s)"));
            sender.sendMessage(color("&7• &c/sellchest reload &7— Reload config"));
        }
        sender.sendMessage(color("&7Sells automatically once per day at &e" + timeStr
            + " &7(pays &a" + Math.round((1.0 - convenienceFee) * 100) + "% &7of shop value; unsellable items stay safe)."));
        sender.sendMessage(color("&8&m-----------------------------------------------------"));
    }

    private void handleBuy(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only players can buy Auto-Sell Chests.");
            return;
        }
        if (player.getInventory().firstEmpty() == -1) {
            player.sendMessage(color("&cYour inventory is full! Free up 1 slot before buying an Auto-Sell Chest."));
            return;
        }
        if (!economy.has(player, chestPrice)) {
            player.sendMessage(color("&cYou need &e" + formatMoney(chestPrice) + " &cto purchase an Auto-Sell Chest."));
            return;
        }

        EconomyResponse resp = economy.withdrawPlayer(player, chestPrice);
        if (!resp.transactionSuccess()) {
            player.sendMessage(color("&cPayment failed: " + resp.errorMessage));
            return;
        }

        player.getInventory().addItem(createSellChestItem(1));
        player.sendMessage(color("&8[&6Auto-Sell Chest&8] &aPurchased 1 Auto-Sell Chest for &e"
            + formatMoney(chestPrice) + "&a! Place it inside your claim (single chest, hopper-friendly)."));
    }

    private void handleStatus(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Total registered chests: " + chests.size() + " | Last run: " + (lastRunDate.isEmpty() ? "never" : lastRunDate));
            return;
        }
        int owned = 0;
        double earned = 0.0;
        long items = 0L;
        for (ChestRecord rec : chests.values()) {
            if (rec.owner.equals(player.getUniqueId())) {
                owned++;
                earned += rec.totalEarned;
                items += rec.totalItems;
            }
        }
        int limit = getLimit(player);
        sender.sendMessage(color("&8&m-----------------------------------------------------"));
        sender.sendMessage(color("&6&lAuto-Sell Chest Status"));
        sender.sendMessage(color("&7• Placed Chests: &e" + owned + " &7/ &e" + limit));
        sender.sendMessage(color("&7• Daily Sell Time: &e" + dailySellTime.format(DateTimeFormatter.ofPattern("HH:mm")) + " &7(server time)"));
        sender.sendMessage(color("&7• Payout Rate: &a" + Math.round((1.0 - convenienceFee) * 100) + "% &7(" + Math.round(convenienceFee * 100) + "% convenience fee)"));
        sender.sendMessage(color("&7• Active Chest Lifetime Earnings: &e" + formatMoney(earned) + " &7(" + items + " items)"));
        sender.sendMessage(color("&8&m-----------------------------------------------------"));
    }

    private void handleList(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Registered chests (" + chests.size() + "):");
            for (ChestRecord rec : chests.values()) {
                sender.sendMessage(" - " + rec.ownerName + ": " + rec.world + " (" + rec.x + ", " + rec.y + ", " + rec.z + ")");
            }
            return;
        }
        List<ChestRecord> mine = new ArrayList<>();
        for (ChestRecord rec : chests.values()) {
            if (rec.owner.equals(player.getUniqueId())) {
                mine.add(rec);
            }
        }
        if (mine.isEmpty()) {
            player.sendMessage(color("&7You have no Auto-Sell Chests placed. Use &e/sellchest buy &7to purchase one (&e" + formatMoney(chestPrice) + "&7)."));
            return;
        }
        player.sendMessage(color("&6&lYour Auto-Sell Chests &7(" + mine.size() + "/" + getLimit(player) + "):"));
        int i = 1;
        for (ChestRecord rec : mine) {
            player.sendMessage(color("&7" + (i++) + ". &e" + rec.world + " &7(" + rec.x + ", " + rec.y + ", " + rec.z
                + ") — &a" + formatMoney(rec.totalEarned) + " &7earned"));
        }
    }

    private void handleRun(CommandSender sender) {
        if (!sender.hasPermission("grandlandsellchest.admin")) {
            sender.sendMessage(color("&cNo permission."));
            return;
        }
        SweepSummary s = runDailySweep(true);
        sender.sendMessage(color("&8[&6Auto-Sell Chest&8] &aManual sweep complete: &e"
            + s.chests + " &achest(s), &e" + s.items + " &aitem(s), &e"
            + formatMoney(s.paid) + " &apaid to &e" + s.players + " &aplayer(s)."));
    }

    private void handleGive(CommandSender sender, String[] args) {
        if (!sender.hasPermission("grandlandsellchest.admin")) {
            sender.sendMessage(color("&cNo permission."));
            return;
        }
        if (args.length < 2) {
            sender.sendMessage(color("&cUsage: /sellchest give <player> [amount]"));
            return;
        }
        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            sender.sendMessage(color("&cPlayer not found or offline: " + args[1]));
            return;
        }
        int amt = 1;
        if (args.length >= 3) {
            try {
                amt = Math.max(1, Math.min(16, Integer.parseInt(args[2])));
            } catch (NumberFormatException ignored) {
                sender.sendMessage(color("&cInvalid amount."));
                return;
            }
        }
        Map<Integer, ItemStack> overflow = target.getInventory().addItem(createSellChestItem(amt));
        for (ItemStack left : overflow.values()) {
            target.getWorld().dropItemNaturally(target.getLocation(), left);
        }
        sender.sendMessage(color("&aGave &e" + amt + "x Auto-Sell Chest &ato &e" + target.getName() + "&a."));
        target.sendMessage(color("&8[&6Auto-Sell Chest&8] &aYou received &e" + amt + "x Auto-Sell Chest&a!"));
    }

    private void handleReload(CommandSender sender) {
        if (!sender.hasPermission("grandlandsellchest.admin")) {
            sender.sendMessage(color("&cNo permission."));
            return;
        }
        loadSettings();
        setupEconomyShopGUI();
        sender.sendMessage(color("&8[&6Auto-Sell Chest&8] &aReloaded config (price=" + formatMoney(chestPrice)
            + ", fee=" + Math.round(convenienceFee * 100) + "%, daily="
            + dailySellTime.format(DateTimeFormatter.ofPattern("HH:mm")) + ")."));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("grandlandsellchest.use") && !sender.hasPermission("grandlandsellchest.admin")) {
            return Collections.emptyList();
        }
        if (args.length == 1) {
            List<String> opts = new ArrayList<>(Arrays.asList("buy", "status", "list", "help"));
            if (sender.hasPermission("grandlandsellchest.admin")) {
                opts.addAll(Arrays.asList("run", "give", "reload"));
            }
            String prefix = args[0].toLowerCase(Locale.ROOT);
            opts.removeIf(s -> !s.startsWith(prefix));
            return opts;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("give") && sender.hasPermission("grandlandsellchest.admin")) {
            List<String> names = new ArrayList<>();
            String prefix = args[1].toLowerCase(Locale.ROOT);
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    names.add(p.getName());
                }
            }
            return names;
        }
        return Collections.emptyList();
    }

    // -------------------- Helpers & Data --------------------

    private ItemStack createSellChestItem(int amount) {
        ItemStack item = new ItemStack(Material.CHEST, amount);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(color("&6&lAuto-Sell Chest"));
            meta.setLore(Arrays.asList(
                color("&7Automatically sells deposited/hopper-fed"),
                color("&7items to the Server Shop once per day"),
                color("&7at &e" + dailySellTime.format(DateTimeFormatter.ofPattern("HH:mm")) + " &7server time."),
                "",
                color("&7• Payout: &a" + Math.round((1.0 - convenienceFee) * 100) + "% &7of current shop price"),
                color("&7• Unsellable items stay safely inside"),
                color("&7• Must be placed as a single chest")
            ));
            try {
                Method glintMethod = meta.getClass().getMethod("setEnchantmentGlintOverride", Boolean.class);
                glintMethod.invoke(meta, Boolean.TRUE);
            } catch (Exception ignored) {
                meta.addEnchant(org.bukkit.enchantments.Enchantment.LURE, 1, true);
                meta.addItemFlags(org.bukkit.inventory.ItemFlag.HIDE_ENCHANTS);
            }
            meta.getPersistentDataContainer().set(sellChestKey, PersistentDataType.BYTE, (byte) 1);
            item.setItemMeta(meta);
        }
        return item;
    }

    private boolean isSellChestItem(ItemStack item) {
        if (item == null || item.getType() != Material.CHEST || !item.hasItemMeta()) {
            return false;
        }
        ItemMeta meta = item.getItemMeta();
        return meta != null && meta.getPersistentDataContainer().has(sellChestKey, PersistentDataType.BYTE);
    }

    private boolean hasAdjacentSellChest(Block block) {
        for (BlockFace face : HORIZONTAL_FACES) {
            if (chests.containsKey(locKey(block.getRelative(face).getLocation()))) {
                return true;
            }
        }
        return false;
    }

    private int countOwnedChests(UUID owner) {
        int count = 0;
        for (ChestRecord rec : chests.values()) {
            if (rec.owner.equals(owner)) {
                count++;
            }
        }
        return count;
    }

    private int getLimit(Player player) {
        int best = defaultLimit;
        for (PermissionAttachmentInfo info : player.getEffectivePermissions()) {
            if (!info.getValue()) continue;
            String perm = info.getPermission().toLowerCase(Locale.ROOT);
            if (perm.startsWith("grandlandsellchest.limit.")) {
                try {
                    int n = Integer.parseInt(perm.substring("grandlandsellchest.limit.".length()));
                    if (n > best) {
                        best = n;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return best;
    }

    private void loadData() {
        chests.clear();
        pendingNotices.clear();
        if (!dataFile.exists()) {
            return;
        }
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(dataFile);
        this.lastRunDate = yml.getString("last-run-date", "");

        ConfigurationSection chestSec = yml.getConfigurationSection("chests");
        if (chestSec != null) {
            for (String key : chestSec.getKeys(false)) {
                ConfigurationSection c = chestSec.getConfigurationSection(key);
                if (c == null) continue;
                try {
                    String labelStr = c.getString("label-uuid", "");
                    UUID labelUuid = (labelStr != null && !labelStr.isEmpty()) ? UUID.fromString(labelStr) : null;
                    ChestRecord rec = new ChestRecord(
                        c.getString("world", "world"),
                        c.getInt("x"), c.getInt("y"), c.getInt("z"),
                        UUID.fromString(c.getString("owner", "")),
                        c.getString("owner-name", "Unknown"),
                        c.getLong("placed-at", 0L),
                        c.getDouble("total-earned", 0.0),
                        c.getLong("total-items", 0L),
                        labelUuid
                    );
                    chests.put(key, rec);
                } catch (Exception e) {
                    getLogger().warning("Skipping malformed chest record '" + key + "': " + e.getMessage());
                }
            }
        }

        ConfigurationSection noticeSec = yml.getConfigurationSection("pending-notices");
        if (noticeSec != null) {
            for (String uuidStr : noticeSec.getKeys(false)) {
                ConfigurationSection n = noticeSec.getConfigurationSection(uuidStr);
                if (n == null) continue;
                try {
                    PendingNotice pn = new PendingNotice();
                    pn.earned = n.getDouble("earned", 0.0);
                    pn.items = n.getInt("items", 0);
                    pn.chests = n.getInt("chests", 0);
                    pendingNotices.put(UUID.fromString(uuidStr), pn);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void saveData() {
        YamlConfiguration yml = new YamlConfiguration();
        yml.set("last-run-date", lastRunDate);

        for (Map.Entry<String, ChestRecord> entry : chests.entrySet()) {
            String base = "chests." + entry.getKey() + ".";
            ChestRecord rec = entry.getValue();
            yml.set(base + "world", rec.world);
            yml.set(base + "x", rec.x);
            yml.set(base + "y", rec.y);
            yml.set(base + "z", rec.z);
            yml.set(base + "owner", rec.owner.toString());
            yml.set(base + "owner-name", rec.ownerName);
            yml.set(base + "placed-at", rec.placedAt);
            yml.set(base + "total-earned", rec.totalEarned);
            yml.set(base + "total-items", rec.totalItems);
            if (rec.labelUuid != null) {
                yml.set(base + "label-uuid", rec.labelUuid.toString());
            }
        }

        for (Map.Entry<UUID, PendingNotice> entry : pendingNotices.entrySet()) {
            String base = "pending-notices." + entry.getKey() + ".";
            PendingNotice pn = entry.getValue();
            yml.set(base + "earned", pn.earned);
            yml.set(base + "items", pn.items);
            yml.set(base + "chests", pn.chests);
        }

        try {
            if (!getDataFolder().exists()) {
                getDataFolder().mkdirs();
            }
            yml.save(dataFile);
        } catch (IOException e) {
            getLogger().severe("Failed to save data.yml: " + e.getMessage());
        }
    }

    private UUID spawnLabel(Location blockLoc, ChestRecord rec, String key) {
        World world = blockLoc.getWorld();
        if (world == null) return null;
        Location labelLoc = blockLoc.clone().add(0.5, 1.35, 0.5);
        TextDisplay display = world.spawn(labelLoc, TextDisplay.class, td -> {
            td.setText(color("&6&lAuto-Sell Chest\n&7Owner: &e" + rec.ownerName
                + " &8| &a" + Math.round((1.0 - convenienceFee) * 100) + "% &7at &e"
                + dailySellTime.format(DateTimeFormatter.ofPattern("HH:mm"))));
            td.setBillboard(Display.Billboard.CENTER);
            td.setShadowed(true);
            td.setSeeThrough(false);
            td.setViewRange(0.25f);
            td.setPersistent(true);
            td.getPersistentDataContainer().set(labelKey, PersistentDataType.STRING, key);
        });
        return display.getUniqueId();
    }

    private void removeLabel(ChestRecord rec, String key) {
        if (rec.labelUuid != null) {
            Entity entity = Bukkit.getEntity(rec.labelUuid);
            if (entity != null && !entity.isDead()) {
                entity.remove();
            }
            rec.labelUuid = null;
        }
        World world = Bukkit.getWorld(rec.world);
        if (world != null && world.isChunkLoaded(rec.x >> 4, rec.z >> 4)) {
            Location center = new Location(world, rec.x + 0.5, rec.y + 1.35, rec.z + 0.5);
            for (Entity nearby : world.getNearbyEntities(center, 1.5, 2.0, 1.5)) {
                if (nearby instanceof TextDisplay td) {
                    String tag = td.getPersistentDataContainer().get(labelKey, PersistentDataType.STRING);
                    if (key.equals(tag)) {
                        td.remove();
                    }
                }
            }
        }
    }

    private static String locKey(Location loc) {
        return loc.getWorld().getName() + "_" + loc.getBlockX() + "_" + loc.getBlockY() + "_" + loc.getBlockZ();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private String formatMoney(double amount) {
        return currencySymbol + String.format(Locale.US, "%,.2f", amount);
    }

    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
    }

    private static final class ChestRecord {
        final String world;
        final int x, y, z;
        final UUID owner;
        final String ownerName;
        final long placedAt;
        double totalEarned;
        long totalItems;
        UUID labelUuid;

        ChestRecord(String world, int x, int y, int z, UUID owner, String ownerName, long placedAt, double totalEarned, long totalItems, UUID labelUuid) {
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
            this.owner = owner;
            this.ownerName = ownerName;
            this.placedAt = placedAt;
            this.totalEarned = totalEarned;
            this.totalItems = totalItems;
            this.labelUuid = labelUuid;
        }
    }

    private static final class PendingNotice {
        double earned;
        int items;
        int chests;
    }

    private static String prettyMaterialName(Material mat) {
        String[] parts = mat.name().toLowerCase(Locale.ROOT).split("_");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
        }
        return sb.toString();
    }

    private boolean recordActivityReport(
        UUID playerUuid, String playerName, String source, String action,
        String actorName, String itemName, int quantity, double amountDelta,
        double grossAmount, double taxAmount, String details
    ) {
        try {
            org.bukkit.plugin.Plugin p = Bukkit.getPluginManager().getPlugin("GrandLandReports");
            if (p == null || !p.isEnabled()) return false;
            java.lang.reflect.Method m = p.getClass().getMethod(
                "record",
                UUID.class, String.class, String.class, String.class,
                String.class, String.class, int.class, double.class,
                double.class, double.class, String.class
            );
            Object res = m.invoke(null, playerUuid, playerName, source, action,
                actorName, itemName, quantity, amountDelta, grossAmount, taxAmount, details);
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static final class OwnerSweepResult {
        final String ownerName;
        double earned;
        int items;
        int chests;
        final Map<String, Integer> itemQtys = new LinkedHashMap<>();
        final Map<String, Double> itemPayouts = new LinkedHashMap<>();

        OwnerSweepResult(String ownerName) {
            this.ownerName = ownerName;
        }
    }

    private static final class SlotSale {
        final int amount;
        final double payout;

        SlotSale(int amount, double payout) {
            this.amount = amount;
            this.payout = payout;
        }
    }

    private static final class SweepSummary {
        final int chests;
        final int players;
        final int items;
        final double paid;

        SweepSummary(int chests, int players, int items, double paid) {
            this.chests = chests;
            this.players = players;
            this.items = items;
            this.paid = paid;
        }
    }
}
