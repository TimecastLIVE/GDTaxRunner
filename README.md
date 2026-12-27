# GDTaxRunner Documentation (v1.1.5)

`GDTaxRunner` is a lightweight Paper companion plugin for **GriefDefender + Vault/CMI + LuckPerms** that reliably runs daily property taxes, pulls payments directly from players' personal balances (including offline players and staff), and freezes/deletes claims that go unpaid.

- **Minecraft / Paper compatibility:** Paper `1.21+` (including `26.2`, `26.4`, and future versions — **zero NMS**, pure Paper/Bukkit, Vault, and GriefDefender public APIs).
- **Required plugins:** `GriefDefender`, `LuckPerms` (required by GriefDefender and used for per-rank tax rates), and `Vault` (with an economy provider such as `CMI` + `CMIEInjector`).

---

## How It Works

1. **Daily Schedule:** Checks every 60 seconds against the server's local clock. Once the current date passes `last-run-date` and the hour reaches `tax-hour` (default `0` = midnight `00:00`), it runs a tax cycle automatically.
2. **Offline Server Catch-Up:** Tracks `last-run-date` in `plugins/GDTaxRunner/data.yml`. If the server reboots or is offline across midnight, it catches up automatically on startup (capped by `max-catchup-days`).
3. **Who Gets Taxed:**
   - Taxes all **basic claims** (and **town claims** if enabled).
   - **Never** taxes admin claims, wilderness, or subdivisions/plots inside a parent claim (no double-taxing).
   - Taxes **online and offline players** alike, including **on-duty and off-duty admins/moderators**.
   - Claims are processed smallest-first per owner so if a player is low on funds, smaller claims are paid before larger ones go past due.
4. **Tax Calculation:**
   - Formula: `claimBlocks × taxRate` (rounded to 2 decimal places).
   - When `use-gd-options: true` (default), `GDTaxRunner` reads each claim's live `tax-rate`, `tax-expiration` (freeze days), and `tax-expiration-days-keep` (delete days) directly from **GriefDefender / LuckPerms** — so global defaults, per-rank LuckPerms rates, and per-claim overrides all stay 100% in sync with `/gd player info`.
5. **Payment, Freezing, and Deletion:**
   - **Enough money in balance:** Withdraws `(existing unpaid debt + today's tax)` directly from the player's personal CMI balance via Vault, clears `tax-balance` and `taxPastDueDate`, logs a `SUCCESS` entry in GriefDefender's `taxTransactionLog`, and unfreezes the claim if it was frozen.
   - **Insufficient funds:** Adds today's tax to GriefDefender's `tax-balance`, sets `taxPastDueDate` (if not already set), and logs a `FAIL` entry in `taxTransactionLog`.
   - **Freezing:** Once a claim stays unpaid for `freeze-after-days` (default `7` days), the claim is frozen (`isExpired = true`), blocking building and interaction until paid.
   - **Deletion:** Once a claim stays frozen for `delete-after-frozen-days` (default `7` more days), it is permanently deleted via GriefDefender's `ClaimManager`.
   - **Unfreezing:** If a player pays off their debt manually with `/gd claim tax pay <amount>`, or earns enough money before the next tax cycle, the claim automatically unfreezes.
6. **Player Notifications:**
   - Online players receive a chat message when taxes are collected or when funds are insufficient.
   - Players joining the server with past-due or frozen claims receive a login warning 3 seconds after joining.
7. **Property Ownership Incentives (v1.1.0+):**
   - **Cumulative Property Taxes Paid:** Tracks each player's lifetime taxes paid (including both automatic midnight runs and manual `/gd claim tax pay` payments) in `data.yml` and exposes it via **PlaceholderAPI** (`%gdtax_total_paid%`, `%gdtax_total_paid_formatted%`, `%gdtax_blocks%`, `%gdtax_claims%`, `%gdtax_daily_tax%`, `%gdtax_daily_tax_formatted%`, `%gdtax_on_own_claim%`).
   - **On-Claim Jobs Work Bonus:** Grants claim **owners** a configurable **+10% Jobs cash & +10% Jobs XP** bonus while working inside their own active, paid-up claim (pauses immediately if past due or frozen).
   - **Landowners Leaderboard (`/landtop`):** Cached leaderboard showing top landowners by active claim blocks (`blocks`), cumulative lifetime taxes paid (`paid`), or current daily property tax (`tax`).
   - **Inline `/rankinfo` Tax-Goal ETA (`v1.1.5`):** Appends a live ETA (`(~Nd at ⛃X/day)`, or a Feather-claim prompt when daily tax is `0`) directly to CMI `/rankinfo` rank-up progress lines.

---

## Commands & Permissions

All admin commands require **`gdtaxrunner.admin`** (default: OP / console).

| Command | Description |
| --- | --- |
| `/gdtax status` | Shows enabled state, hooked economy, rate source, last run date, next scheduled run, and counts of taxable/past-due/frozen claims. |
| `/gdtax dryrun` | Simulates a tax cycle for **all** claim owners without touching any money or claims, including each player's **balance runway** (days/months/years left before running out of money at their current daily tax rate). |
| `/gdtax dryrun <player>` | Simulates a tax cycle for a **single player** (supports tab-completion and player name or UUID) with their **balance runway** and a **claim-by-claim breakdown** (claim ID, world, `(x, z)` coordinates, block count, rate, tax amount, and status). |
| `/gdtax run` | Immediately executes a real tax cycle (withdraws money, updates debt, freezes/deletes expired claims). |
| `/gdtax stats <player>` | View a player's cumulative lifetime taxes paid, active claim count/blocks, daily tax, and unpaid debt. |
| `/gdtax setpaid <player> <amount>` | Set a player's cumulative lifetime property taxes paid. |
| `/gdtax reload` | Reloads `plugins/GDTaxRunner/config.yml` and `data.yml` without restarting the server. |

### Player Leaderboard Command
Requires **`gdtaxrunner.landtop`** (granted to `default` in LuckPerms).

| Command | Description |
| --- | --- |
| `/landtop [blocks\|paid\|tax] [page]` | View top landowners by active claim blocks (`blocks`), lifetime property taxes paid (`paid`), or daily tax (`tax`), plus your own standing. |

### Useful Player Commands (GriefDefender)
| Command | Description |
| --- | --- |
| `/gd player info` | View your total claims, block count, active tax rate, and daily tax total. |
| `/gd claim tax balance` | Check unpaid tax debt on the claim you are standing in. |
| `/gd claim tax pay <amount>` | Manually pay off unpaid tax debt on the claim you are standing in. |

---

## Configuration Reference (`plugins/GDTaxRunner/config.yml`)

```yaml
# Enable or disable automatic daily tax collection
enabled: true

# Hour of day (0-23, server local time) to collect taxes (0 = midnight)
tax-hour: 0

# Read live tax-rate, tax-expiration, and tax-expiration-days-keep directly from GriefDefender/LuckPerms
# Set to false to ignore GriefDefender options and use only the fixed values below
use-gd-options: true

# Fallback tax rate per claim block per day (used if use-gd-options is false or GD returns no value)
tax-rate: 0.1

# Currency symbol used in messages and logs
currency-symbol: "⛃"

# Claim types to tax (subdivisions/plots inside claims are never double-taxed)
tax-basic-claims: true
tax-town-claims: true

# Fallback days a claim can be past-due before it is frozen
freeze-after-days: 7

# Fallback days a claim stays frozen before it is permanently deleted
delete-after-frozen-days: 7

# If the server was offline across midnight, max missed days to catch up when back online
# 1 = catch up today's missed cycle without slamming players after multi-day maintenance
max-catchup-days: 1

# Worlds to exclude from property taxes (case-insensitive)
exempt-worlds: []

# Player UUIDs exempt from taxes (empty = everyone including admins/off-duty admins is taxed)
exempt-players: []

# Notify online players in chat when taxes are charged or past due, and warn on login if unpaid
notify-online-players: true

# On-claim Jobs work bonus (owner-only while standing inside their own active claim)
on-claim-jobs-bonus:
  enabled: true
  money-bonus-percent: 10.0
  exp-bonus-percent: 10.0
  # Pause the bonus immediately if the claim has any unpaid tax debt (or is frozen)
  require-paid-up: true

# How long to cache /landtop leaderboard results (seconds)
leaderboard-cache-seconds: 60
```

After editing `config.yml`, run `/gdtax reload` to apply changes immediately.

---

## Data File (`plugins/GDTaxRunner/data.yml`)

Managed automatically by the plugin:
- `last-run-date`: Last calendar date (`YYYY-MM-DD`) an automatic cycle ran.
- `last-run-timestamp`: Exact UTC timestamp of the last automatic run.
- `frozen-since.<claim-uuid>`: Exact UTC timestamp when each frozen claim was frozen (used to count `delete-after-frozen-days`).

---

## Setting Global & Per-Rank Tax Rates

Because `use-gd-options: true` is enabled, **GriefDefender + LuckPerms is your single source of truth** for tax rates, freeze days, and delete days.

### 1. Global Default Tax Rate
Edit `plugins/GriefDefender/options.yml`:
```yaml
default-options:
    default-user-options:
        expiration: "0"               # 0 = no inactivity expiration (only tax expiration)
        tax-expiration: "7"           # days unpaid before freezing
        tax-expiration-days-keep: "7" # days frozen before deletion
        tax-rate: "0.1"               # global default rate per block/day
```
Then run `/gdreload`.

### 2. Per-Rank Tax Rates (LuckPerms)
Set `griefdefender.tax-rate` on any rank group using the **`gd_claim_default=basic`** context (and optionally `gd_claim_default=town` for towns):

```text
/lp group <rank> meta set griefdefender.tax-rate <rate> gd_claim_default=basic
```

**Examples:**
```text
/lp group citizen meta set griefdefender.tax-rate 0.08 gd_claim_default=basic
/lp group merchant meta set griefdefender.tax-rate 0.10 gd_claim_default=basic
/lp group enchanter meta set griefdefender.tax-rate 0.12 gd_claim_default=basic
/lp group industrialist meta set griefdefender.tax-rate 0.15 gd_claim_default=basic
/lp group tycoon meta set griefdefender.tax-rate 0.20 gd_claim_default=basic
```

**To remove a rank override (fall back to global default):**
```text
/lp group <rank> meta unset griefdefender.tax-rate gd_claim_default=basic
```

**Per-rank freeze / delete grace periods (optional):**
```text
/lp group <rank> meta set griefdefender.tax-expiration <days> gd_claim_default=basic
/lp group <rank> meta set griefdefender.tax-expiration-days-keep <days> gd_claim_default=basic
```

### Important Notes for Per-Rank Rates
- **Rank weights:** If a player belongs to multiple groups that both define `griefdefender.tax-rate`, LuckPerms uses the **highest-weight** group.
- **Staff duty switching (`/admin on|off`, `/mod on|off`):** Do **not** set `griefdefender.tax-rate` on `admin`, `offduty-admin`, `moderator`, or `offduty-mod`. That way staff automatically inherit their player progression rank's tax rate regardless of whether they are on-duty or off-duty.
- **Applying & verifying changes:** After changing LuckPerms meta for offline players, run `/gdreload` (and `/lp sync` if needed), then run `/gdtax dryrun` or `/gdtax dryrun <player>` to verify the exact resolved rate and amount before midnight.

---

## Source Code & Rebuilding

Source files in workspace (`e:\Minecraft Antigravity\GDTaxRunner\`):
- `src/java/com/grandland/gdtaxrunner/GDTaxRunnerPlugin.java` — Main plugin source
- `src/resources/plugin.yml` — Plugin manifest & command definitions
- `src/resources/config.yml` — Default configuration template
- `build.mjs` — Compiles Java 17 bytecode and packages `dist/GDTaxRunner-1.1.5.jar`

To rebuild after code changes:
```powershell
node GDTaxRunner/build.mjs
```
