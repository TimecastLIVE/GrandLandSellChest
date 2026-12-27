# GrandLandSellChest (`v1.0.0`)

Daily Auto-Sell Chest plugin for Paper servers (pure Java 17 / Paper API + Vault, zero NMS) with reflection hooks into **EconomyShopGUI-Premium** (`EconomyShopGUIHook`).

## Features
- **EconomyShopGUI-Premium Integration:** Sells via `EconomyShopGUIHook.getSellPrice` & `sellItem` so every auto-sale updates **Global Dynamic Pricing**, honors **rank sell multipliers**, and respects **damaged-item pricing**.
- **Daily Sweep (`23:55` default):** Sweeps once per day (5 minutes before midnight property taxes) with a brief 1-tick read per chest — **never** acts as a chunk loader. Pays offline owners and shows a login summary when they return.
- **Visual Indicators:** Enchantment glint on the chest item, bold gold `Auto-Sell Chest` GUI title, and a billboarded `TextDisplay` floating label above each placed chest (auto-cleaned on break).
- **Guardrails:** Configurable upfront price (`⛃50,000`), convenience fee (`15%` fee / `85%` payout), permission-scaled chest limits (`grandlandsellchest.limit.<N>`), single-chest enforcement, explosion protection, owner/admin break protection (drops contents + tagged chest item), and unsellable items stay safely untouched.

## Commands & Permissions
| Command | Permission | Description |
| :--- | :--- | :--- |
| `/sellchest buy` | `grandlandsellchest.use` | Buy an Auto-Sell Chest (`⛃50,000`) |
| `/sellchest status` | `grandlandsellchest.use` | View placed count, limit, schedule & earnings |
| `/sellchest list` | `grandlandsellchest.use` | List coordinates of your placed chests |
| `/sellchest run` | `grandlandsellchest.admin` | Manually trigger a sweep |
| `/sellchest give <player> [amt]` | `grandlandsellchest.admin` | Give Auto-Sell Chest item(s) |
| `/sellchest reload` | `grandlandsellchest.admin` | Reload `config.yml` |

- `grandlandsellchest.limit.<N>` — Sets max placed chests (e.g., `grandlandsellchest.limit.2` for Industrialist, `grandlandsellchest.limit.4` for Tycoon).

## Build
```bash
node build.mjs
```
Produces `dist/GrandLandSellChest-1.0.0.jar`.
