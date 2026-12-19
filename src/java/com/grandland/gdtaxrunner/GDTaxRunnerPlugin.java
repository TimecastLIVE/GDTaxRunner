package com.grandland.gdtaxrunner;

import com.griefdefender.api.Core;
import com.griefdefender.api.GriefDefender;
import com.griefdefender.api.Subject;
import com.griefdefender.api.User;
import com.griefdefender.api.claim.Claim;
import com.griefdefender.api.claim.ClaimResult;
import com.griefdefender.api.data.ClaimData;
import com.griefdefender.api.data.EconomyData;
import com.griefdefender.api.economy.PaymentTransaction;
import com.griefdefender.api.economy.TransactionResultType;
import com.griefdefender.api.economy.TransactionType;
import com.griefdefender.api.permission.PermissionManager;
import com.griefdefender.api.permission.option.Options;
import com.griefdefender.lib.geantyref.TypeToken;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class GDTaxRunnerPlugin extends JavaPlugin implements CommandExecutor, TabCompleter, Listener {

    private Economy economy;
    private File dataFile;
    private YamlConfiguration dataConfig;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadDataFile();

        if (getCommand("gdtax") != null) {
            getCommand("gdtax").setExecutor(this);
            getCommand("gdtax").setTabCompleter(this);
        }
        Bukkit.getPluginManager().registerEvents(this, this);

        // Initialize last-run-date on first install so we don't unexpectedly charge mid-day on first boot
        if (!dataConfig.contains("last-run-date")) {
            int taxHour = getConfig().getInt("tax-hour", 0);
            LocalDate initDate = LocalTime.now().getHour() >= taxHour
                    ? LocalDate.now()
                    : LocalDate.now().minusDays(1);
            dataConfig.set("last-run-date", initDate.toString());
            saveDataFile();
            getLogger().info("Initialized last-run-date to " + initDate + " (next automatic run at hour " + taxHour + ":00).");
        }

        // Hook Vault economy after delayed init (1 tick after startup so CMI/CMIEInjector is guaranteed ready)
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (setupEconomy()) {
                getLogger().info("Hooked Vault economy provider: " + economy.getName());
            } else {
                getLogger().warning("Vault economy provider not found yet! Will retry before running taxes.");
            }
        }, 20L);

        // Check schedule every 60 seconds on the main server thread (safe for GriefDefender & CMI)
        Bukkit.getScheduler().runTaskTimer(this, this::checkSchedule, 20L * 45, 20L * 60);

        getLogger().info("GDTaxRunner enabled (tax-hour=" + getConfig().getInt("tax-hour", 0)
                + ", use-gd-options=" + getConfig().getBoolean("use-gd-options", true)
                + ", fallback-tax-rate=" + getConfig().getDouble("tax-rate", 0.1) + ").");
    }

    private boolean setupEconomy() {
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) {
            return false;
        }
        economy = rsp.getProvider();
        return economy != null;
    }

    private boolean ensureEconomy() {
        return economy != null || setupEconomy();
    }

    private void loadDataFile() {
        dataFile = new File(getDataFolder(), "data.yml");
        if (!dataFile.exists()) {
            getDataFolder().mkdirs();
        }
        dataConfig = YamlConfiguration.loadConfiguration(dataFile);
    }

    private void saveDataFile() {
        try {
            dataConfig.save(dataFile);
        } catch (IOException e) {
            getLogger().severe("Failed to save data.yml: " + e.getMessage());
        }
    }

    private void checkSchedule() {
        if (!getConfig().getBoolean("enabled", true)) {
            return;
        }
        int taxHour = Math.max(0, Math.min(23, getConfig().getInt("tax-hour", 0)));
        LocalDate today = LocalDate.now();
        int currentHour = LocalTime.now().getHour();

        String lastStr = dataConfig.getString("last-run-date", "");
        LocalDate lastRun;
        try {
            lastRun = LocalDate.parse(lastStr);
        } catch (Exception e) {
            lastRun = today.minusDays(1);
        }

        if (!today.isAfter(lastRun)) {
            return;
        }
        if (currentHour < taxHour) {
            return;
        }

        long daysMissed = ChronoUnit.DAYS.between(lastRun, today);
        int maxCatchup = Math.max(0, getConfig().getInt("max-catchup-days", 1));
        int cycles = (maxCatchup == 0) ? 1 : (int) Math.min(daysMissed, maxCatchup);

        getLogger().info("Scheduled property tax trigger: today=" + today + ", lastRun=" + lastRun
                + ", daysMissed=" + daysMissed + ", running " + cycles + " cycle(s).");

        // Save date first to avoid double-running if anything slow occurs
        dataConfig.set("last-run-date", today.toString());
        dataConfig.set("last-run-timestamp", Instant.now().toString());
        saveDataFile();

        for (int i = 0; i < cycles; i++) {
            runTaxCycle(Bukkit.getConsoleSender(), false, null);
        }
    }

    private List<Claim> getTaxableClaims() {
        Core core = GriefDefender.getCore();
        if (core == null) {
            return new ArrayList<>();
        }
        boolean taxBasic = getConfig().getBoolean("tax-basic-claims", true);
        boolean taxTown = getConfig().getBoolean("tax-town-claims", true);

        Set<String> exemptWorlds = new HashSet<>();
        for (String w : getConfig().getStringList("exempt-worlds")) {
            exemptWorlds.add(w.toLowerCase(Locale.ROOT));
        }
        Set<String> exemptPlayers = new HashSet<>();
        for (String p : getConfig().getStringList("exempt-players")) {
            exemptPlayers.add(p.toLowerCase(Locale.ROOT));
        }

        List<Claim> result = new ArrayList<>();
        for (Claim claim : core.getAllClaims()) {
            if (claim == null || claim.isWilderness() || claim.isAdminClaim()) {
                continue;
            }
            boolean eligibleType = (taxBasic && claim.isBasicClaim()) || (taxTown && claim.isTown());
            if (!eligibleType) {
                continue;
            }
            UUID ownerUuid = claim.getOwnerUniqueId();
            if (ownerUuid == null) {
                continue;
            }
            if (exemptPlayers.contains(ownerUuid.toString().toLowerCase(Locale.ROOT))) {
                continue;
            }
            String worldName = claim.getWorldName();
            if (worldName != null && exemptWorlds.contains(worldName.toLowerCase(Locale.ROOT))) {
                continue;
            }
            result.add(claim);
        }

        // Deterministic order: group by owner, smallest claims first so partial balances pay smaller claims cleanly
        result.sort(Comparator
                .comparing((Claim c) -> c.getOwnerUniqueId().toString())
                .thenComparingInt(Claim::getClaimBlocks)
                .thenComparing(c -> c.getUniqueId().toString()));
        return result;
    }

    private String resolveOwnerName(Claim claim, OfflinePlayer offlinePlayer, UUID ownerUuid) {
        String ownerName = claim.getOwnerName();
        if (ownerName == null || ownerName.isEmpty() || ownerName.equalsIgnoreCase("unknown")) {
            ownerName = offlinePlayer.getName() != null
                    ? offlinePlayer.getName()
                    : ownerUuid.toString().substring(0, 8);
        }
        return ownerName;
    }

    private double resolveTaxRate(Core core, Claim claim, UUID ownerUuid, double fallback) {
        if (!getConfig().getBoolean("use-gd-options", true)) {
            return fallback;
        }
        try {
            PermissionManager pm = GriefDefender.getPermissionManager();
            if (pm != null) {
                User gdUser = core.getUser(ownerUuid);
                Subject subject = gdUser != null ? gdUser : core.getDefaultSubject();
                Double val = pm.getActiveOptionValue(TypeToken.get(Double.class), Options.TAX_RATE, subject, claim);
                if (val != null && val >= 0.0) {
                    return val;
                }
            }
        } catch (Exception e) {
            getLogger().warning("Failed reading GD tax-rate for " + ownerUuid + " claim " + claim.getUniqueId() + ": " + e.getMessage());
        }
        return fallback;
    }

    private int resolveIntOption(Core core, Claim claim, UUID ownerUuid,
                                 com.griefdefender.api.permission.option.Option<Integer> option, int fallback) {
        if (!getConfig().getBoolean("use-gd-options", true)) {
            return fallback;
        }
        try {
            PermissionManager pm = GriefDefender.getPermissionManager();
            if (pm != null) {
                User gdUser = core.getUser(ownerUuid);
                Subject subject = gdUser != null ? gdUser : core.getDefaultSubject();
                Integer val = pm.getActiveOptionValue(TypeToken.get(Integer.class), option, subject, claim);
                if (val != null && val >= 0) {
                    return val;
                }
            }
        } catch (Exception e) {
            getLogger().warning("Failed reading GD option " + option.getName() + " for " + ownerUuid + ": " + e.getMessage());
        }
        return fallback;
    }

    private void runTaxCycle(CommandSender sender, boolean dryRun, String targetPlayerFilter) {
        if (!ensureEconomy()) {
            send(sender, ChatColor.RED + "[GDTaxRunner] Vault economy is not available! Aborting.");
            return;
        }
        Core core = GriefDefender.getCore();
        if (core == null) {
            send(sender, ChatColor.RED + "[GDTaxRunner] GriefDefender core is not available! Aborting.");
            return;
        }

        boolean useGdOptions = getConfig().getBoolean("use-gd-options", true);
        double fallbackTaxRate = getConfig().getDouble("tax-rate", 0.1);
        String sym = getConfig().getString("currency-symbol", "⛃");
        int fallbackFreezeDays = getConfig().getInt("freeze-after-days", 7);
        int fallbackDeleteDays = getConfig().getInt("delete-after-frozen-days", 7);
        boolean notifyOnline = getConfig().getBoolean("notify-online-players", true);
        Instant now = Instant.now();

        List<Claim> allClaims = getTaxableClaims();
        List<Claim> claims;
        boolean singlePlayerMode = targetPlayerFilter != null && !targetPlayerFilter.trim().isEmpty();
        if (singlePlayerMode) {
            String filterLower = targetPlayerFilter.trim().toLowerCase(Locale.ROOT);
            claims = new ArrayList<>();
            for (Claim c : allClaims) {
                UUID u = c.getOwnerUniqueId();
                OfflinePlayer op = Bukkit.getOfflinePlayer(u);
                String name = resolveOwnerName(c, op, u);
                if (name.equalsIgnoreCase(filterLower) || u.toString().equalsIgnoreCase(filterLower)) {
                    claims.add(c);
                }
            }
            if (claims.isEmpty()) {
                send(sender, ChatColor.YELLOW + "[GDTaxRunner] No taxable claims found for player '" + targetPlayerFilter + "'.");
                return;
            }
        } else {
            claims = allClaims;
        }

        String headerScope = singlePlayerMode ? " for " + targetPlayerFilter : "";
        String rateMode = useGdOptions ? "GD/LuckPerms per-rank" : ("fixed=" + fallbackTaxRate);
        send(sender, ChatColor.GOLD + "=== GDTaxRunner " + (dryRun ? "DRY RUN" : "TAX CYCLE")
                + headerScope + " (" + claims.size() + " taxable claim(s), rate=" + rateMode + ") ===");

        // Track simulated balances during dryRun so multi-claim owners show accurate remaining funds
        Map<UUID, Double> simBalances = new HashMap<>();
        Map<UUID, OwnerSummary> summaries = new LinkedHashMap<>();

        int paidClaims = 0;
        int unpaidClaims = 0;
        int frozenClaims = 0;
        int deletedClaims = 0;
        double totalCollected = 0.0;

        for (Claim claim : claims) {
            UUID ownerUuid = claim.getOwnerUniqueId();
            OfflinePlayer offlinePlayer = Bukkit.getOfflinePlayer(ownerUuid);
            final String resolvedName = resolveOwnerName(claim, offlinePlayer, ownerUuid);

            OwnerSummary summary = summaries.computeIfAbsent(ownerUuid, u -> new OwnerSummary(resolvedName));
            summary.claimCount++;

            int blocks = claim.getClaimBlocks();
            if (blocks <= 0) {
                blocks = claim.getArea();
            }
            summary.totalBlocks += blocks;

            double taxRate = resolveTaxRate(core, claim, ownerUuid, fallbackTaxRate);
            int freezeDays = resolveIntOption(core, claim, ownerUuid, Options.TAX_EXPIRATION, fallbackFreezeDays);
            int deleteDays = resolveIntOption(core, claim, ownerUuid, Options.TAX_EXPIRATION_DAYS_KEEP, fallbackDeleteDays);
            summary.ratesSeen.add(taxRate);

            double todayTax = round2(blocks * taxRate);
            summary.dailyTax = round2(summary.dailyTax + todayTax);
            ClaimData claimData = claim.getData();
            EconomyData econData = claim.getEconomyData();
            double existingDebt = econData != null ? Math.max(0.0, round2(econData.getTaxBalance())) : 0.0;
            summary.existingDebt = round2(summary.existingDebt + existingDebt);

            // If player manually paid off their debt via /gd claim tax pay, unfreeze cleanly
            if (!dryRun && existingDebt <= 0.0 && claimData.isExpired() && econData != null && econData.getTaxPastDueDate() == null) {
                claimData.setExpired(false);
                dataConfig.set("frozen-since." + claim.getUniqueId(), null);
                claimData.save();
            }

            double totalDue = round2(existingDebt + todayTax);
            if (totalDue <= 0.0) {
                if (dryRun && singlePlayerMode) {
                    String claimLoc = claim.getWorldName() + " (" + claim.getLesserBoundaryCorner().getX()
                            + "," + claim.getLesserBoundaryCorner().getZ() + ")";
                    summary.claimDetails.add(ChatColor.GRAY + "   - [" + shortId(claim.getUniqueId()) + "] "
                            + claimLoc + " | " + blocks + " blk @ " + taxRate + " | " + sym + "0.00"
                            + ChatColor.GREEN + " [EXEMPT/0]");
                }
                continue;
            }

            double currentBal = dryRun
                    ? simBalances.computeIfAbsent(ownerUuid, u -> round2(economy.getBalance(offlinePlayer)))
                    : round2(economy.getBalance(offlinePlayer));

            if (summary.startingBalance < 0) {
                summary.startingBalance = currentBal;
            }

            String claimLoc = claim.getWorldName() + " (" + claim.getLesserBoundaryCorner().getX()
                    + "," + claim.getLesserBoundaryCorner().getZ() + ")";

            if (currentBal >= totalDue) {
                if (dryRun) {
                    simBalances.put(ownerUuid, round2(currentBal - totalDue));
                    summary.totalPaid = round2(summary.totalPaid + totalDue);
                    paidClaims++;
                    totalCollected = round2(totalCollected + totalDue);
                    if (singlePlayerMode) {
                        summary.claimDetails.add(ChatColor.GRAY + "   - [" + shortId(claim.getUniqueId()) + "] "
                                + claimLoc + " | " + blocks + " blk @ " + taxRate + " | " + sym + fmt(totalDue)
                                + (existingDebt > 0 ? " (incl. " + sym + fmt(existingDebt) + " debt)" : "")
                                + ChatColor.GREEN + " [OK]");
                    }
                } else {
                    EconomyResponse resp = economy.withdrawPlayer(offlinePlayer, totalDue);
                    if (resp.transactionSuccess()) {
                        if (econData != null) {
                            econData.setTaxBalance(0.0);
                            econData.setTaxPastDueDate(null);
                            econData.addPaymentTransaction(PaymentTransaction.builder()
                                    .type(TransactionType.TAX)
                                    .result(TransactionResultType.SUCCESS)
                                    .source(ownerUuid)
                                    .amount(totalDue)
                                    .build());
                        }
                        if (claimData.isExpired()) {
                            claimData.setExpired(false);
                            dataConfig.set("frozen-since." + claim.getUniqueId(), null);
                        }
                        claimData.save();
                        summary.totalPaid = round2(summary.totalPaid + totalDue);
                        paidClaims++;
                        totalCollected = round2(totalCollected + totalDue);
                    } else {
                        getLogger().warning("Withdraw failed for " + resolvedName + " claim " + claim.getUniqueId()
                                + ": " + resp.errorMessage);
                        unpaidClaims++;
                        summary.totalUnpaid = round2(summary.totalUnpaid + totalDue);
                    }
                }
            } else {
                // Insufficient funds -> accumulate tax debt, freeze after freezeDays, delete after deleteDays frozen
                unpaidClaims++;
                summary.totalUnpaid = round2(summary.totalUnpaid + totalDue);

                Instant pastDueDate = (econData != null && econData.getTaxPastDueDate() != null)
                        ? econData.getTaxPastDueDate()
                        : now;
                long daysPastDue = Math.max(0, Duration.between(pastDueDate, now).toDays());
                boolean alreadyFrozen = claimData.isExpired();

                if (dryRun) {
                    String action = "PAST DUE (day " + daysPastDue + "/" + freezeDays + ")";
                    if (alreadyFrozen) {
                        long daysFrozen = getDaysFrozen(claim.getUniqueId(), pastDueDate, freezeDays, now);
                        action = (daysFrozen >= deleteDays)
                                ? "WOULD DELETE (frozen " + daysFrozen + "/" + deleteDays + "d)"
                                : "FROZEN (day " + daysFrozen + "/" + deleteDays + ")";
                    } else if (daysPastDue >= freezeDays) {
                        action = "WOULD FREEZE (past due " + daysPastDue + "/" + freezeDays + "d)";
                    }
                    if (singlePlayerMode) {
                        summary.claimDetails.add(ChatColor.GRAY + "   - [" + shortId(claim.getUniqueId()) + "] "
                                + claimLoc + " | " + blocks + " blk @ " + taxRate + " | " + sym + fmt(totalDue)
                                + ChatColor.RED + " [" + action + "]");
                    } else {
                        summary.notes.add("claim " + shortId(claim.getUniqueId()) + " (" + blocks + " blk @ " + taxRate + "): " + action);
                    }
                } else {
                    if (econData != null) {
                        econData.setTaxBalance(totalDue);
                        if (econData.getTaxPastDueDate() == null) {
                            econData.setTaxPastDueDate(now);
                        }
                        econData.addPaymentTransaction(PaymentTransaction.builder()
                                .type(TransactionType.TAX)
                                .result(TransactionResultType.FAIL)
                                .source(ownerUuid)
                                .amount(todayTax)
                                .build());
                    }

                    if (alreadyFrozen) {
                        long daysFrozen = getDaysFrozen(claim.getUniqueId(), pastDueDate, freezeDays, now);
                        if (daysFrozen >= deleteDays) {
                            ClaimResult delRes = claim.getClaimManager().deleteClaim(claim, true);
                            if (delRes.successful()) {
                                deletedClaims++;
                                dataConfig.set("frozen-since." + claim.getUniqueId(), null);
                                getLogger().info("Deleted claim " + claim.getUniqueId() + " owned by " + resolvedName
                                        + " after " + daysFrozen + " frozen days (unpaid tax: " + sym + fmt(totalDue) + ").");
                                summary.notes.add("DELETED claim " + shortId(claim.getUniqueId()));
                            } else {
                                getLogger().warning("Failed to delete expired claim " + claim.getUniqueId()
                                        + ": " + delRes.getResultType());
                                claimData.save();
                            }
                        } else {
                            claimData.save();
                            summary.notes.add("FROZEN claim " + shortId(claim.getUniqueId())
                                    + " (" + (deleteDays - daysFrozen) + "d until deletion)");
                        }
                    } else if (daysPastDue >= freezeDays) {
                        claimData.setExpired(true);
                        dataConfig.set("frozen-since." + claim.getUniqueId(), now.toString());
                        claimData.save();
                        frozenClaims++;
                        getLogger().info("Frozen claim " + claim.getUniqueId() + " owned by " + resolvedName
                                + " after " + daysPastDue + " unpaid days (owed: " + sym + fmt(totalDue) + ").");
                        summary.notes.add("FROZEN claim " + shortId(claim.getUniqueId()));
                    } else {
                        claimData.save();
                        summary.notes.add("PAST DUE claim " + shortId(claim.getUniqueId())
                                + " (owed " + sym + fmt(totalDue) + ", " + (freezeDays - daysPastDue) + "d until freeze)");
                    }
                }
            }
        }

        if (!dryRun) {
            saveDataFile();
        }

        // Report per-owner breakdown
        for (Map.Entry<UUID, OwnerSummary> entry : summaries.entrySet()) {
            UUID ownerUuid = entry.getKey();
            OwnerSummary s = entry.getValue();
            double startBal = s.startingBalance >= 0
                    ? s.startingBalance
                    : round2(economy.getBalance(Bukkit.getOfflinePlayer(ownerUuid)));
            double endBal = dryRun
                    ? simBalances.getOrDefault(ownerUuid, startBal)
                    : round2(economy.getBalance(Bukkit.getOfflinePlayer(ownerUuid)));

            String rateStr = formatRates(s.ratesSeen);
            String runwayStr = formatRunway(
                    dryRun ? startBal : endBal,
                    s.dailyTax,
                    dryRun ? s.existingDebt : s.totalUnpaid);
            String line = String.format(Locale.US,
                    "%s: %d claim(s), %d blocks @ %s | %s %s%s | unpaid %s%s | bal %s%s -> %s%s | %s",
                    s.name, s.claimCount, s.totalBlocks, rateStr,
                    dryRun ? "would pay" : "paid",
                    sym, fmt(s.totalPaid),
                    sym, fmt(s.totalUnpaid),
                    sym, fmt(startBal),
                    sym, fmt(endBal),
                    runwayStr);
            send(sender, ChatColor.YELLOW + " - " + line);
            for (String detail : s.claimDetails) {
                send(sender, detail);
            }
            for (String note : s.notes) {
                send(sender, ChatColor.RED + "     * " + note);
            }

            if (!dryRun && notifyOnline) {
                Player online = Bukkit.getPlayer(ownerUuid);
                if (online != null && online.isOnline()) {
                    if (s.totalPaid > 0) {
                        online.sendMessage(ChatColor.GOLD + "[Property Tax] " + ChatColor.GREEN
                                + "Collected " + sym + fmt(s.totalPaid) + " in daily property taxes ("
                                + s.totalBlocks + " blocks).");
                    }
                    if (s.totalUnpaid > 0) {
                        online.sendMessage(ChatColor.GOLD + "[Property Tax] " + ChatColor.RED
                                + "Insufficient funds! You owe " + sym + fmt(s.totalUnpaid)
                                + " in unpaid claim taxes. Earn money or run /gd claim tax pay <amount> before your claim freezes/deletes!");
                    }
                }
            }
        }

        send(sender, ChatColor.GREEN + "Summary: paid=" + paidClaims + " claims (" + sym + fmt(totalCollected)
                + "), unpaid=" + unpaidClaims + ", newlyFrozen=" + frozenClaims + ", deleted=" + deletedClaims);
    }

    private long getDaysFrozen(UUID claimId, Instant pastDueDate, int freezeDays, Instant now) {
        String frozenStr = dataConfig.getString("frozen-since." + claimId);
        if (frozenStr != null) {
            try {
                return Math.max(0, Duration.between(Instant.parse(frozenStr), now).toDays());
            } catch (Exception ignored) {
            }
        }
        long daysPastDue = Math.max(0, Duration.between(pastDueDate, now).toDays());
        return Math.max(0, daysPastDue - freezeDays);
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        if (!getConfig().getBoolean("notify-online-players", true)) {
            return;
        }
        Player player = event.getPlayer();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!player.isOnline()) {
                return;
            }
            Core core = GriefDefender.getCore();
            if (core == null) {
                return;
            }
            String sym = getConfig().getString("currency-symbol", "⛃");
            double owed = 0.0;
            int frozenCount = 0;
            int pastDueCount = 0;
            for (Claim claim : core.getAllPlayerClaims(player.getUniqueId())) {
                if (claim == null || claim.isWilderness() || claim.isAdminClaim()) {
                    continue;
                }
                EconomyData ed = claim.getEconomyData();
                double tb = ed != null ? ed.getTaxBalance() : 0.0;
                if (tb > 0.0) {
                    owed += tb;
                    pastDueCount++;
                }
                if (claim.getData().isExpired()) {
                    frozenCount++;
                }
            }
            if (owed > 0.0 || frozenCount > 0) {
                player.sendMessage(ChatColor.GOLD + "[Property Tax] " + ChatColor.RED
                        + "You have " + pastDueCount + " past-due claim(s) (" + frozenCount + " frozen) owing "
                        + sym + fmt(owed) + ". Use /gd claim tax pay <amount> inside your claim or deposit funds into your balance.");
            }
        }, 60L);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("gdtaxrunner.admin")) {
            sender.sendMessage(ChatColor.RED + "You don't have permission to use this command.");
            return true;
        }
        if (args.length == 0) {
            send(sender, ChatColor.GOLD + "Usage: /gdtax <dryrun [player]|run|status|reload>");
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "dryrun":
                runTaxCycle(sender, true, args.length >= 2 ? args[1] : null);
                return true;
            case "run":
                runTaxCycle(sender, false, null);
                return true;
            case "reload":
                reloadConfig();
                loadDataFile();
                send(sender, ChatColor.GREEN + "[GDTaxRunner] Configuration reloaded.");
                return true;
            case "status":
                showStatus(sender);
                return true;
            default:
                send(sender, ChatColor.GOLD + "Usage: /gdtax <dryrun [player]|run|status|reload>");
                return true;
        }
    }

    private void showStatus(CommandSender sender) {
        boolean enabled = getConfig().getBoolean("enabled", true);
        boolean useGd = getConfig().getBoolean("use-gd-options", true);
        int taxHour = getConfig().getInt("tax-hour", 0);
        double taxRate = getConfig().getDouble("tax-rate", 0.1);
        int freezeDays = getConfig().getInt("freeze-after-days", 7);
        int deleteDays = getConfig().getInt("delete-after-frozen-days", 7);
        String sym = getConfig().getString("currency-symbol", "⛃");
        String lastDate = dataConfig.getString("last-run-date", "never");
        String lastTs = dataConfig.getString("last-run-timestamp", "never");

        LocalDate today = LocalDate.now();
        LocalDate nextDate = (LocalTime.now().getHour() < taxHour && !today.toString().equals(lastDate))
                ? today
                : today.plusDays(1);
        LocalDateTime nextRun = LocalDateTime.of(nextDate, LocalTime.of(taxHour, 0));

        List<Claim> claims = getTaxableClaims();
        int pastDue = 0;
        int frozen = 0;
        double totalOwed = 0.0;
        for (Claim c : claims) {
            double tb = c.getEconomyData() != null ? c.getEconomyData().getTaxBalance() : 0.0;
            if (tb > 0) {
                pastDue++;
                totalOwed += tb;
            }
            if (c.getData().isExpired()) {
                frozen++;
            }
        }

        send(sender, ChatColor.GOLD + "=== GDTaxRunner Status ===");
        send(sender, ChatColor.YELLOW + "Enabled: " + enabled + " | Economy: "
                + (ensureEconomy() ? economy.getName() : "NOT HOOKED"));
        send(sender, ChatColor.YELLOW + "Rate source: " + (useGd ? "GriefDefender/LuckPerms (fallback " + taxRate + ")" : ("Fixed " + taxRate))
                + " | Hour: " + taxHour + ":00 | Freeze: " + freezeDays + "d | Delete: +" + deleteDays + "d");
        send(sender, ChatColor.YELLOW + "Last run date: " + lastDate + " (" + lastTs + ")");
        send(sender, ChatColor.YELLOW + "Next scheduled run: " + nextRun);
        send(sender, ChatColor.YELLOW + "Taxable claims: " + claims.size()
                + " | Past-due: " + pastDue + " (" + sym + fmt(totalOwed) + ") | Frozen: " + frozen);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> opts = Arrays.asList("dryrun", "run", "status", "reload");
            List<String> matches = new ArrayList<>();
            for (String o : opts) {
                if (o.startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    matches.add(o);
                }
            }
            return matches;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("dryrun")) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            Set<String> names = new HashSet<>();
            for (Claim c : getTaxableClaims()) {
                UUID u = c.getOwnerUniqueId();
                names.add(resolveOwnerName(c, Bukkit.getOfflinePlayer(u), u));
            }
            for (Player p : Bukkit.getOnlinePlayers()) {
                names.add(p.getName());
            }
            List<String> matches = new ArrayList<>();
            for (String n : names) {
                if (n.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    matches.add(n);
                }
            }
            matches.sort(String.CASE_INSENSITIVE_ORDER);
            return matches;
        }
        return new ArrayList<>();
    }

    private void send(CommandSender sender, String msg) {
        sender.sendMessage(msg);
        if (sender instanceof Player) {
            getLogger().info(ChatColor.stripColor(msg));
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String fmt(double v) {
        return String.format(Locale.US, "%.2f", v);
    }

    private static String shortId(UUID id) {
        return id.toString().substring(0, 8);
    }

    private static String formatRates(Set<Double> rates) {
        if (rates.isEmpty()) return "0";
        if (rates.size() == 1) return String.valueOf(rates.iterator().next());
        List<Double> sorted = new ArrayList<>(rates);
        sorted.sort(Double::compareTo);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) sb.append('/');
            sb.append(sorted.get(i));
        }
        return sb.toString();
    }

    private static String formatRunway(double startBal, double dailyTax, double existingDebt) {
        if (dailyTax <= 0.0) {
            return existingDebt <= 0.0
                    ? ChatColor.GREEN + "∞ left (tax-free)"
                    : ChatColor.RED + "debt only";
        }
        double netAfterDebt = round2(startBal - existingDebt);
        if (netAfterDebt < dailyTax) {
            return ChatColor.RED + "0d left (insufficient)";
        }
        long days = (long) Math.floor(netAfterDebt / dailyTax);
        String human;
        if (days >= 365) {
            double years = days / 365.0;
            human = String.format(Locale.US, "%dd (~%.1fy) left", days, years);
        } else if (days >= 60) {
            double months = days / 30.0;
            human = String.format(Locale.US, "%dd (~%.1fmo) left", days, months);
        } else {
            human = days + "d left";
        }
        ChatColor color = days < 7 ? ChatColor.RED : (days < 14 ? ChatColor.GOLD : ChatColor.GREEN);
        return color + human;
    }

    private static final class OwnerSummary {
        final String name;
        int claimCount = 0;
        int totalBlocks = 0;
        double startingBalance = -1.0;
        double dailyTax = 0.0;
        double existingDebt = 0.0;
        double totalPaid = 0.0;
        double totalUnpaid = 0.0;
        final Set<Double> ratesSeen = new HashSet<>();
        final List<String> claimDetails = new ArrayList<>();
        final List<String> notes = new ArrayList<>();

        OwnerSummary(String name) {
            this.name = name;
        }
    }
}
