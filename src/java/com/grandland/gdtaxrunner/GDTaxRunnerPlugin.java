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
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandSendEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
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

    private static final DecimalFormat COMMA_MONEY_FMT = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.US));
    private static final DecimalFormat COMMA_INT_FMT = new DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(Locale.US));
    private static final int LEADERBOARD_PAGE_SIZE = 10;

    private Economy economy;
    private File dataFile;
    private YamlConfiguration dataConfig;
    private GDTaxPlaceholderExpansion papiExpansion;
    private GDTaxJobsEarningsLogger jobsEarningsLogger;
    private ProgressiveClaimCostListener progressiveClaimCostListener;

    private final Map<String, CachedLeaderboard> leaderboardCache = new HashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadDataFile();

        if (getCommand("gdtax") != null) {
            getCommand("gdtax").setExecutor(this);
            getCommand("gdtax").setTabCompleter(this);
        }
        if (getCommand("landtop") != null) {
            getCommand("landtop").setExecutor(this);
            getCommand("landtop").setTabCompleter(this);
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getPluginManager().registerEvents(new RankInfoDisplay(this), this);

        // Hook GriefDefender events for exponential progressive land-purchase pricing
        try {
            progressiveClaimCostListener = new ProgressiveClaimCostListener(this);
            progressiveClaimCostListener.register();
        } catch (Throwable t) {
            getLogger().warning("Failed to register ProgressiveClaimCostListener: " + t.getMessage());
        }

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

        // Optional PlaceholderAPI hook
        if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            try {
                papiExpansion = new GDTaxPlaceholderExpansion(this);
                if (papiExpansion.register()) {
                    getLogger().info("Registered PlaceholderAPI expansion (%gdtax_*%).");
                }
            } catch (Throwable t) {
                getLogger().warning("Failed to register PlaceholderAPI expansion: " + t.getMessage());
            }
        }

        // Optional Jobs on-claim bonus hook + live earnings delta logger
        if (Bukkit.getPluginManager().isPluginEnabled("Jobs")) {
            try {
                Bukkit.getPluginManager().registerEvents(new GDTaxJobsBonusListener(this), this);
                getLogger().info("Hooked Jobs for on-claim work bonus (enabled=" + isJobsBonusEnabled()
                        + ", money=+" + getJobsMoneyBonusPercent() + "%, exp=+" + getJobsExpBonusPercent()
                        + "%, requirePaidUp=" + isJobsBonusRequirePaidUp() + ").");
            } catch (Throwable t) {
                getLogger().warning("Failed to hook Jobs for on-claim bonus: " + t.getMessage());
            }
            try {
                jobsEarningsLogger = new GDTaxJobsEarningsLogger(this);
                Bukkit.getPluginManager().registerEvents(jobsEarningsLogger, this);
                Bukkit.getScheduler().runTaskTimer(this, () -> jobsEarningsLogger.flushAllOnline(), 20L * 30, 20L * 30);
                getLogger().info("Started Jobs earnings delta logger -> plugins/GDTaxRunner/jobs-earnings.jsonl (every 30s + on quit).");
            } catch (Throwable t) {
                getLogger().warning("Failed to start Jobs earnings delta logger: " + t.getMessage());
            }
        }

        // Check schedule every 60 seconds on the main server thread (safe for GriefDefender & CMI)
        Bukkit.getScheduler().runTaskTimer(this, this::checkSchedule, 20L * 45, 20L * 60);

        getLogger().info("GDTaxRunner v" + getDescription().getVersion() + " enabled (tax-hour="
                + getConfig().getInt("tax-hour", 0)
                + ", use-gd-options=" + getConfig().getBoolean("use-gd-options", true)
                + ", fallback-tax-rate=" + getConfig().getDouble("tax-rate", 0.1) + ").");
    }

    @Override
    public void onDisable() {
        if (jobsEarningsLogger != null) {
            try {
                jobsEarningsLogger.flushAllOnline();
            } catch (Throwable ignored) {
            }
            jobsEarningsLogger = null;
        }
        if (papiExpansion != null) {
            try {
                papiExpansion.unregister();
            } catch (Throwable ignored) {
            }
            papiExpansion = null;
        }
        if (progressiveClaimCostListener != null) {
            try {
                progressiveClaimCostListener.unregister();
            } catch (Throwable ignored) {
            }
            progressiveClaimCostListener = null;
        }
    }

    public Economy getEconomyOrSetup() {
        if (economy == null) {
            setupEconomy();
        }
        return economy;
    }

    // ---- Config accessors ----

    public String getCurrencySymbol() {
        return getConfig().getString("currency-symbol", "⛃");
    }

    public boolean isJobsBonusEnabled() {
        return getConfig().getBoolean("on-claim-jobs-bonus.enabled", true);
    }

    public double getJobsMoneyBonusPercent() {
        return Math.max(0.0, getConfig().getDouble("on-claim-jobs-bonus.money-bonus-percent", 10.0));
    }

    public double getJobsExpBonusPercent() {
        return Math.max(0.0, getConfig().getDouble("on-claim-jobs-bonus.exp-bonus-percent", 10.0));
    }

    public boolean isJobsBonusRequirePaidUp() {
        return getConfig().getBoolean("on-claim-jobs-bonus.require-paid-up", true);
    }

    private long getLeaderboardCacheMs() {
        return Math.max(5, getConfig().getInt("leaderboard-cache-seconds", 60)) * 1000L;
    }

    // ---- Cumulative tax & claim queries ----

    public double getCumulativeTaxPaid(UUID playerUuid) {
        if (playerUuid == null || dataConfig == null) {
            return 0.0;
        }
        return round2(Math.max(0.0, dataConfig.getDouble("stats." + playerUuid + ".total-paid", 0.0)));
    }

    private void recordTaxPayment(UUID ownerUuid, String ownerName, double amount) {
        if (ownerUuid == null || amount <= 0.0) {
            return;
        }
        String base = "stats." + ownerUuid;
        double current = dataConfig.getDouble(base + ".total-paid", 0.0);
        dataConfig.set(base + ".total-paid", round2(current + amount));
        if (ownerName != null && !ownerName.isBlank()) {
            dataConfig.set(base + ".last-name", ownerName);
        }
        invalidateLeaderboardCache();
    }

    private void setCumulativeTaxPaid(UUID ownerUuid, String ownerName, double amount) {
        if (ownerUuid == null) {
            return;
        }
        String base = "stats." + ownerUuid;
        dataConfig.set(base + ".total-paid", round2(Math.max(0.0, amount)));
        if (ownerName != null && !ownerName.isBlank()) {
            dataConfig.set(base + ".last-name", ownerName);
        }
        saveDataFile();
        invalidateLeaderboardCache();
    }

    /**
     * Reconciles tracked claim debt against live GriefDefender tax balances so players who manually
     * pay off debt via /gd claim tax pay receive cumulative tax credit.
     */
    private boolean reconcileManualDebtPayments(List<Claim> claims) {
        boolean dirty = false;
        for (Claim claim : claims) {
            UUID claimId = claim.getUniqueId();
            UUID ownerUuid = claim.getOwnerUniqueId();
            if (claimId == null || ownerUuid == null) {
                continue;
            }
            String debtKey = "claim-debt." + claimId;
            double prevDebt = round2(Math.max(0.0, dataConfig.getDouble(debtKey, 0.0)));
            EconomyData econData = claim.getEconomyData();
            double currentDebt = econData != null ? round2(Math.max(0.0, econData.getTaxBalance())) : 0.0;

            if (prevDebt > 0.0 && currentDebt < prevDebt) {
                double manualPaid = round2(prevDebt - currentDebt);
                if (manualPaid > 0.0) {
                    OfflinePlayer op = Bukkit.getOfflinePlayer(ownerUuid);
                    String name = resolveOwnerName(claim, op, ownerUuid);
                    recordTaxPayment(ownerUuid, name, manualPaid);
                    getLogger().info("Credited manual property tax payment of " + getCurrencySymbol()
                            + fmt(manualPaid) + " for " + name + " (claim " + shortId(claimId) + ").");
                    dirty = true;
                }
                dataConfig.set(debtKey, currentDebt > 0.0 ? currentDebt : null);
                dirty = true;
            } else if (currentDebt > 0.0 && Math.abs(currentDebt - prevDebt) > 0.009) {
                dataConfig.set(debtKey, currentDebt);
                dirty = true;
            } else if (currentDebt <= 0.0 && dataConfig.contains(debtKey)) {
                dataConfig.set(debtKey, null);
                dirty = true;
            }
        }
        return dirty;
    }

    public int getPlayerActiveClaimBlocks(UUID playerUuid) {
        if (playerUuid == null) return 0;
        int total = 0;
        for (Claim c : getTaxableClaims()) {
            if (playerUuid.equals(c.getOwnerUniqueId()) && !c.getData().isExpired()) {
                int blocks = c.getClaimBlocks();
                total += (blocks > 0 ? blocks : c.getArea());
            }
        }
        return total;
    }

    public int getPlayerActiveClaimCount(UUID playerUuid) {
        if (playerUuid == null) return 0;
        int count = 0;
        for (Claim c : getTaxableClaims()) {
            if (playerUuid.equals(c.getOwnerUniqueId()) && !c.getData().isExpired()) {
                count++;
            }
        }
        return count;
    }

    public double getPlayerDailyTax(UUID playerUuid) {
        if (playerUuid == null) return 0.0;
        Core core = GriefDefender.getCore();
        if (core == null) return 0.0;
        double fallback = getConfig().getDouble("tax-rate", 0.1);
        double total = 0.0;
        for (Claim c : getTaxableClaims()) {
            if (playerUuid.equals(c.getOwnerUniqueId())) {
                int blocks = c.getClaimBlocks();
                if (blocks <= 0) blocks = c.getArea();
                double rate = resolveTaxRate(core, c, playerUuid, fallback);
                total = round2(total + round2(blocks * rate));
            }
        }
        return total;
    }

    /**
     * Checks whether the player is currently standing inside a non-admin, non-wilderness claim
     * that they own, which is not frozen/expired and (when requirePaidUp is true) has no unpaid tax debt.
     */
    public boolean isPlayerInOwnEligibleClaim(Player player, boolean requirePaidUp) {
        if (player == null || !player.isOnline()) {
            return false;
        }
        Core core = GriefDefender.getCore();
        if (core == null) {
            return false;
        }
        Location loc = player.getLocation();
        World world = loc.getWorld();
        if (world == null) {
            return false;
        }
        for (String exempt : getConfig().getStringList("exempt-worlds")) {
            if (world.getName().equalsIgnoreCase(exempt)) {
                return false;
            }
        }

        Claim claim = core.getClaimAt(world.getUID(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
        if (claim == null || claim.isWilderness() || claim.isAdminClaim()) {
            return false;
        }

        // Walk up to top-level claim for subdivisions
        Claim root = claim;
        while (root.getParent() != null && !root.getParent().isWilderness()) {
            root = root.getParent();
        }
        if (root.isAdminClaim()) {
            return false;
        }

        UUID ownerUuid = root.getOwnerUniqueId();
        if (ownerUuid == null || !ownerUuid.equals(player.getUniqueId())) {
            return false;
        }

        if (claim.getData().isExpired() || root.getData().isExpired()) {
            return false;
        }

        if (requirePaidUp) {
            EconomyData claimEcon = claim.getEconomyData();
            if (claimEcon != null && claimEcon.getTaxBalance() > 0.0) {
                return false;
            }
            if (root != claim) {
                EconomyData rootEcon = root.getEconomyData();
                if (rootEcon != null && rootEcon.getTaxBalance() > 0.0) {
                    return false;
                }
            }
        }
        return true;
    }

    private void invalidateLeaderboardCache() {
        leaderboardCache.clear();
    }

    private boolean setupEconomy() {
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) {
            return false;
        }
        economy = rsp.getProvider();
        return economy != null;
    }

    public Economy getVaultEconomy() {
        return ensureEconomy() ? economy : null;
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
        String ownerName = claim != null ? claim.getOwnerName() : null;
        if (ownerName == null || ownerName.isEmpty() || ownerName.equalsIgnoreCase("unknown")) {
            ownerName = (offlinePlayer != null && offlinePlayer.getName() != null)
                    ? offlinePlayer.getName()
                    : dataConfig.getString("stats." + ownerUuid + ".last-name", ownerUuid.toString().substring(0, 8));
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
        String sym = getCurrencySymbol();
        int fallbackFreezeDays = getConfig().getInt("freeze-after-days", 7);
        int fallbackDeleteDays = getConfig().getInt("delete-after-frozen-days", 7);
        boolean notifyOnline = getConfig().getBoolean("notify-online-players", true);
        Instant now = Instant.now();

        List<Claim> allClaims = getTaxableClaims();
        if (!dryRun) {
            reconcileManualDebtPayments(allClaims);
        }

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
        Map<UUID, Double> simSavings = new HashMap<>();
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

            boolean usedOverdraft = false;
            if (currentBal < totalDue) {
                double savingsAvail = dryRun
                        ? simSavings.computeIfAbsent(ownerUuid, this::queryBankSavings)
                        : queryBankSavings(ownerUuid);
                if (round2(currentBal + savingsAvail) >= totalDue) {
                    double shortfall = round2(totalDue - currentBal);
                    if (dryRun) {
                        simSavings.put(ownerUuid, round2(Math.max(0.0, savingsAvail - shortfall)));
                        simBalances.put(ownerUuid, round2(currentBal + shortfall));
                        currentBal = round2(currentBal + shortfall);
                        usedOverdraft = true;
                    } else {
                        double pulled = pullBankOverdraft(ownerUuid, shortfall, claimLoc);
                        if (pulled > 0.0) {
                            currentBal = round2(economy.getBalance(offlinePlayer));
                            usedOverdraft = true;
                        }
                    }
                }
            }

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
                                + ChatColor.GREEN + (usedOverdraft ? " [OK via Savings Overdraft]" : " [OK]"));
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
                        dataConfig.set("claim-debt." + claim.getUniqueId(), null);
                        claimData.save();
                        recordTaxPayment(ownerUuid, resolvedName, totalDue);
                        summary.totalPaid = round2(summary.totalPaid + totalDue);
                        paidClaims++;
                        totalCollected = round2(totalCollected + totalDue);
                        if (usedOverdraft) {
                            summary.notes.add("paid via Savings overdraft");
                        }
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
                    dataConfig.set("claim-debt." + claim.getUniqueId(), totalDue);

                    if (alreadyFrozen) {
                        long daysFrozen = getDaysFrozen(claim.getUniqueId(), pastDueDate, freezeDays, now);
                        if (daysFrozen >= deleteDays) {
                            ClaimResult delRes = claim.getClaimManager().deleteClaim(claim, true);
                            if (delRes.successful()) {
                                deletedClaims++;
                                dataConfig.set("frozen-since." + claim.getUniqueId(), null);
                                dataConfig.set("claim-debt." + claim.getUniqueId(), null);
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
            invalidateLeaderboardCache();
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
            double savBal = dryRun
                    ? simSavings.getOrDefault(ownerUuid, queryBankSavings(ownerUuid))
                    : queryBankSavings(ownerUuid);

            String rateStr = formatRates(s.ratesSeen);
            String runwayStr = formatRunway(
                    round2((dryRun ? startBal : endBal) + savBal),
                    s.dailyTax,
                    dryRun ? s.existingDebt : s.totalUnpaid);
            String line = String.format(Locale.US,
                    "%s: %d claim(s), %d blocks @ %s | %s %s%s | unpaid %s%s | bal %s%s -> %s%s%s | %s",
                    s.name, s.claimCount, s.totalBlocks, rateStr,
                    dryRun ? "would pay" : "paid",
                    sym, fmt(s.totalPaid),
                    sym, fmt(s.totalUnpaid),
                    sym, fmt(startBal),
                    sym, fmt(endBal),
                    savBal > 0.0 ? (" (+sav " + sym + fmt(savBal) + ")") : "",
                    runwayStr);
            send(sender, ChatColor.YELLOW + " - " + line);
            for (String detail : s.claimDetails) {
                send(sender, detail);
            }
            for (String note : s.notes) {
                send(sender, ChatColor.RED + "     * " + note);
            }

            if (!dryRun) {
                if (s.totalPaid > 0) {
                    recordActivityReport(
                        ownerUuid, s.name, "tax", "tax_paid", "Property Tax",
                        s.claimCount + " claim(s), " + s.totalBlocks + " blocks",
                        0, -s.totalPaid, s.totalPaid, s.totalPaid,
                        "Balance: " + sym + fmt(startBal) + " -> " + sym + fmt(endBal)
                    );
                }
                if (s.totalUnpaid > 0) {
                    boolean anyFrozen = s.notes.stream().anyMatch(n -> n.startsWith("FROZEN"));
                    recordActivityReport(
                        ownerUuid, s.name, "tax", anyFrozen ? "tax_frozen" : "tax_unpaid", "Property Tax",
                        "Owed " + sym + fmt(s.totalUnpaid) + " (" + s.claimCount + " claim(s))",
                        0, 0.0, s.totalUnpaid, 0.0,
                        String.join("; ", s.notes)
                    );
                }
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

    private double queryBankSavings(UUID ownerUuid) {
        try {
            org.bukkit.plugin.Plugin p = Bukkit.getPluginManager().getPlugin("GrandLandBank");
            if (p == null || !p.isEnabled()) return 0.0;
            java.lang.reflect.Method m = p.getClass().getMethod("getSavingsBalance", UUID.class);
            Object res = m.invoke(p, ownerUuid);
            return res instanceof Number n ? Math.max(0.0, round2(n.doubleValue())) : 0.0;
        } catch (Throwable ignored) {
            return 0.0;
        }
    }

    private double pullBankOverdraft(UUID ownerUuid, double shortfall, String reason) {
        if (shortfall <= 0.0) return 0.0;
        try {
            org.bukkit.plugin.Plugin p = Bukkit.getPluginManager().getPlugin("GrandLandBank");
            if (p == null || !p.isEnabled()) return 0.0;
            java.lang.reflect.Method m = p.getClass().getMethod("withdrawForOverdraft", UUID.class, double.class, String.class);
            Object res = m.invoke(p, ownerUuid, shortfall, reason);
            return res instanceof Number n ? Math.max(0.0, round2(n.doubleValue())) : 0.0;
        } catch (Throwable ignored) {
            return 0.0;
        }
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
        Player player = event.getPlayer();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!player.isOnline()) {
                return;
            }
            Core core = GriefDefender.getCore();
            if (core == null) {
                return;
            }
            List<Claim> playerClaims = new ArrayList<>();
            for (Claim claim : core.getAllPlayerClaims(player.getUniqueId())) {
                if (claim != null && !claim.isWilderness() && !claim.isAdminClaim()) {
                    playerClaims.add(claim);
                }
            }
            if (!playerClaims.isEmpty() && reconcileManualDebtPayments(playerClaims)) {
                saveDataFile();
            }

            if (!getConfig().getBoolean("notify-online-players", true)) {
                return;
            }
            String sym = getCurrencySymbol();
            double owed = 0.0;
            int frozenCount = 0;
            int pastDueCount = 0;
            for (Claim claim : playerClaims) {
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

    @EventHandler
    public void onCommandSend(PlayerCommandSendEvent event) {
        event.getCommands().removeIf(cmd -> cmd.toLowerCase(Locale.ROOT).startsWith("gdtaxrunner:"));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equalsIgnoreCase("landtop")) {
            return handleLandTop(sender, args);
        }

        if (!sender.hasPermission("gdtaxrunner.admin")) {
            sender.sendMessage(ChatColor.RED + "You don't have permission to use this command.");
            return true;
        }
        if (args.length == 0) {
            send(sender, ChatColor.GOLD + "Usage: /gdtax <dryrun [player]|run|status|stats <player>|setpaid <player> <amount>|reload>");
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
                invalidateLeaderboardCache();
                send(sender, ChatColor.GREEN + "[GDTaxRunner] Configuration reloaded.");
                return true;
            case "status":
                showStatus(sender);
                return true;
            case "stats":
                if (args.length < 2) {
                    send(sender, ChatColor.GOLD + "Usage: /gdtax stats <player>");
                    return true;
                }
                showPlayerStats(sender, args[1]);
                return true;
            case "setpaid":
                if (args.length < 3) {
                    send(sender, ChatColor.GOLD + "Usage: /gdtax setpaid <player> <amount>");
                    return true;
                }
                handleSetPaid(sender, args[1], args[2]);
                return true;
            default:
                send(sender, ChatColor.GOLD + "Usage: /gdtax <dryrun [player]|run|status|stats <player>|setpaid <player> <amount>|reload>");
                return true;
        }
    }

    // ---- /landtop ----

    private boolean handleLandTop(CommandSender sender, String[] args) {
        if (!sender.hasPermission("gdtaxrunner.landtop")
                && !sender.hasPermission("gdtaxrunner.admin")
                && !sender.isOp()) {
            sender.sendMessage(ChatColor.RED + "You don't have permission to use /landtop.");
            return true;
        }

        String metric = "blocks";
        int page = 1;

        if (args.length >= 1) {
            String first = args[0].toLowerCase(Locale.ROOT);
            if (first.equals("blocks") || first.equals("paid") || first.equals("tax")) {
                metric = first;
                if (args.length >= 2) {
                    page = parsePositiveInt(args[1], 1);
                }
            } else {
                int parsed = parsePositiveInt(first, -1);
                if (parsed > 0) {
                    page = parsed;
                } else {
                    sender.sendMessage(ChatColor.GOLD + "Usage: /landtop [blocks|paid|tax] [page]");
                    return true;
                }
            }
        }

        List<LeaderboardEntry> entries = getLeaderboard(metric);
        String sym = getCurrencySymbol();

        String title;
        switch (metric) {
            case "paid":
                title = "Top Taxpayers (Lifetime Paid)";
                break;
            case "tax":
                title = "Top Daily Property Tax";
                break;
            default:
                title = "Top Landowners (Claim Blocks)";
                break;
        }

        if (entries.isEmpty()) {
            sender.sendMessage(ChatColor.GOLD + "=== " + title + " ===");
            sender.sendMessage(ChatColor.GRAY + "No landowner data recorded yet.");
            return true;
        }

        int totalPages = Math.max(1, (int) Math.ceil(entries.size() / (double) LEADERBOARD_PAGE_SIZE));
        if (page > totalPages) {
            page = totalPages;
        }
        int start = (page - 1) * LEADERBOARD_PAGE_SIZE;
        int end = Math.min(entries.size(), start + LEADERBOARD_PAGE_SIZE);

        sender.sendMessage(ChatColor.GOLD + "=== " + title + " (Page " + page + "/" + totalPages + ") ===");
        for (int i = start; i < end; i++) {
            LeaderboardEntry e = entries.get(i);
            sender.sendMessage(formatLeaderboardRow(i + 1, e, metric, sym));
        }

        if (sender instanceof Player player) {
            UUID selfId = player.getUniqueId();
            int selfRank = -1;
            LeaderboardEntry selfEntry = null;
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i).uuid.equals(selfId)) {
                    selfRank = i + 1;
                    selfEntry = entries.get(i);
                    break;
                }
            }
            if (selfEntry != null) {
                sender.sendMessage(ChatColor.DARK_GRAY + "--------------------------------");
                sender.sendMessage(ChatColor.AQUA + "Your standing: "
                        + ChatColor.WHITE + "#" + selfRank + ChatColor.GRAY + " — "
                        + formatLeaderboardValue(selfEntry, metric, sym));
            }
        }

        if (totalPages > 1) {
            sender.sendMessage(ChatColor.GRAY + "Use " + ChatColor.YELLOW + "/landtop " + metric + " <page>"
                    + ChatColor.GRAY + " or switch views: " + ChatColor.YELLOW + "blocks"
                    + ChatColor.GRAY + " | " + ChatColor.YELLOW + "paid"
                    + ChatColor.GRAY + " | " + ChatColor.YELLOW + "tax");
        } else {
            sender.sendMessage(ChatColor.GRAY + "Views: " + ChatColor.YELLOW + "/landtop blocks"
                    + ChatColor.GRAY + " | " + ChatColor.YELLOW + "/landtop paid"
                    + ChatColor.GRAY + " | " + ChatColor.YELLOW + "/landtop tax");
        }
        return true;
    }

    private String formatLeaderboardRow(int rank, LeaderboardEntry e, String metric, String sym) {
        ChatColor rankColor = (rank == 1) ? ChatColor.GOLD : (rank == 2 ? ChatColor.YELLOW : (rank == 3 ? ChatColor.AQUA : ChatColor.GRAY));
        return rankColor + " #" + rank + " " + ChatColor.WHITE + e.name
                + ChatColor.GRAY + " — " + formatLeaderboardValue(e, metric, sym);
    }

    private String formatLeaderboardValue(LeaderboardEntry e, String metric, String sym) {
        switch (metric) {
            case "paid":
                return ChatColor.GREEN + sym + COMMA_MONEY_FMT.format(e.totalPaid) + ChatColor.GRAY + " paid";
            case "tax":
                return ChatColor.YELLOW + sym + COMMA_MONEY_FMT.format(e.dailyTax) + ChatColor.GRAY + "/day ("
                        + COMMA_INT_FMT.format(e.blocks) + " blk)";
            default:
                return ChatColor.YELLOW + COMMA_INT_FMT.format(e.blocks) + " blocks"
                        + ChatColor.GRAY + " (" + e.claimCount + (e.claimCount == 1 ? " claim)" : " claims)");
        }
    }

    private List<LeaderboardEntry> getLeaderboard(String metric) {
        long now = System.currentTimeMillis();
        CachedLeaderboard cached = leaderboardCache.get(metric);
        if (cached != null && now < cached.expiresAtMs) {
            return cached.entries;
        }

        List<Claim> allClaims = getTaxableClaims();
        if (reconcileManualDebtPayments(allClaims)) {
            saveDataFile();
        }

        Core core = GriefDefender.getCore();
        double fallbackTaxRate = getConfig().getDouble("tax-rate", 0.1);
        Map<UUID, LeaderboardEntry> byOwner = new HashMap<>();

        for (Claim c : allClaims) {
            UUID u = c.getOwnerUniqueId();
            if (u == null) continue;
            OfflinePlayer op = Bukkit.getOfflinePlayer(u);
            String name = resolveOwnerName(c, op, u);
            LeaderboardEntry entry = byOwner.computeIfAbsent(u, id -> new LeaderboardEntry(id, name));
            if (!c.getData().isExpired()) {
                int blocks = c.getClaimBlocks();
                if (blocks <= 0) blocks = c.getArea();
                entry.blocks += blocks;
                entry.claimCount++;
                if (core != null) {
                    double rate = resolveTaxRate(core, c, u, fallbackTaxRate);
                    entry.dailyTax = round2(entry.dailyTax + round2(blocks * rate));
                }
            }
        }

        ConfigurationSection statsSec = dataConfig.getConfigurationSection("stats");
        if (statsSec != null) {
            for (String uuidStr : statsSec.getKeys(false)) {
                try {
                    UUID u = UUID.fromString(uuidStr);
                    double paid = round2(Math.max(0.0, statsSec.getDouble(uuidStr + ".total-paid", 0.0)));
                    String savedName = statsSec.getString(uuidStr + ".last-name");
                    LeaderboardEntry entry = byOwner.computeIfAbsent(u, id -> {
                        OfflinePlayer op = Bukkit.getOfflinePlayer(id);
                        String resolved = (op.getName() != null && !op.getName().isBlank())
                                ? op.getName()
                                : (savedName != null && !savedName.isBlank() ? savedName : id.toString().substring(0, 8));
                        return new LeaderboardEntry(id, resolved);
                    });
                    entry.totalPaid = paid;
                } catch (IllegalArgumentException ignored) {
                }
            }
        }

        List<LeaderboardEntry> list = new ArrayList<>();
        for (LeaderboardEntry e : byOwner.values()) {
            boolean include;
            switch (metric) {
                case "paid":
                    include = e.totalPaid > 0.0;
                    break;
                case "tax":
                    include = e.dailyTax > 0.0;
                    break;
                default:
                    include = e.blocks > 0;
                    break;
            }
            if (include) {
                list.add(e);
            }
        }

        switch (metric) {
            case "paid":
                list.sort(Comparator.comparingDouble((LeaderboardEntry e) -> e.totalPaid).reversed()
                        .thenComparing(e -> e.name, String.CASE_INSENSITIVE_ORDER));
                break;
            case "tax":
                list.sort(Comparator.comparingDouble((LeaderboardEntry e) -> e.dailyTax).reversed()
                        .thenComparing(Comparator.comparingInt((LeaderboardEntry e) -> e.blocks).reversed())
                        .thenComparing(e -> e.name, String.CASE_INSENSITIVE_ORDER));
                break;
            default:
                list.sort(Comparator.comparingInt((LeaderboardEntry e) -> e.blocks).reversed()
                        .thenComparing(Comparator.comparingDouble((LeaderboardEntry e) -> e.totalPaid).reversed())
                        .thenComparing(e -> e.name, String.CASE_INSENSITIVE_ORDER));
                break;
        }

        leaderboardCache.put(metric, new CachedLeaderboard(list, now + getLeaderboardCacheMs()));
        return list;
    }

    // ---- /gdtax stats & setpaid ----

    private UUID resolvePlayerUuid(String input) {
        try {
            return UUID.fromString(input);
        } catch (IllegalArgumentException ignored) {
        }
        Player online = Bukkit.getPlayerExact(input);
        if (online != null) {
            return online.getUniqueId();
        }
        for (Claim c : getTaxableClaims()) {
            UUID u = c.getOwnerUniqueId();
            String name = resolveOwnerName(c, Bukkit.getOfflinePlayer(u), u);
            if (name.equalsIgnoreCase(input)) {
                return u;
            }
        }
        ConfigurationSection statsSec = dataConfig.getConfigurationSection("stats");
        if (statsSec != null) {
            for (String uuidStr : statsSec.getKeys(false)) {
                String saved = statsSec.getString(uuidStr + ".last-name", "");
                if (saved.equalsIgnoreCase(input)) {
                    try {
                        return UUID.fromString(uuidStr);
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        }
        OfflinePlayer op = Bukkit.getOfflinePlayer(input);
        if (op.hasPlayedBefore() || op.isOnline()) {
            return op.getUniqueId();
        }
        return null;
    }

    private void showPlayerStats(CommandSender sender, String target) {
        UUID uuid = resolvePlayerUuid(target);
        if (uuid == null) {
            send(sender, ChatColor.RED + "[GDTaxRunner] Player '" + target + "' not found.");
            return;
        }
        OfflinePlayer op = Bukkit.getOfflinePlayer(uuid);
        String name = op.getName() != null ? op.getName() : dataConfig.getString("stats." + uuid + ".last-name", target);
        String sym = getCurrencySymbol();

        List<Claim> allClaims = getTaxableClaims();
        if (reconcileManualDebtPayments(allClaims)) {
            saveDataFile();
        }

        double totalPaid = getCumulativeTaxPaid(uuid);
        int activeClaims = 0;
        int activeBlocks = 0;
        double dailyTax = 0.0;
        double unpaidDebt = 0.0;
        int frozenClaims = 0;

        Core core = GriefDefender.getCore();
        double fallback = getConfig().getDouble("tax-rate", 0.1);
        for (Claim c : allClaims) {
            if (!uuid.equals(c.getOwnerUniqueId())) continue;
            if (c.getData().isExpired()) {
                frozenClaims++;
            } else {
                activeClaims++;
                int blocks = c.getClaimBlocks();
                if (blocks <= 0) blocks = c.getArea();
                activeBlocks += blocks;
                if (core != null) {
                    dailyTax = round2(dailyTax + round2(blocks * resolveTaxRate(core, c, uuid, fallback)));
                }
            }
            EconomyData ed = c.getEconomyData();
            if (ed != null && ed.getTaxBalance() > 0.0) {
                unpaidDebt = round2(unpaidDebt + ed.getTaxBalance());
            }
        }

        send(sender, ChatColor.GOLD + "=== Property Tax Stats: " + name + " ===");
        send(sender, ChatColor.YELLOW + "Cumulative Taxes Paid: " + ChatColor.GREEN + sym + COMMA_MONEY_FMT.format(totalPaid));
        send(sender, ChatColor.YELLOW + "Active Claims: " + ChatColor.WHITE + activeClaims
                + ChatColor.GRAY + " (" + COMMA_INT_FMT.format(activeBlocks) + " blocks)"
                + (frozenClaims > 0 ? ChatColor.RED + " | Frozen: " + frozenClaims : ""));
        send(sender, ChatColor.YELLOW + "Daily Tax: " + ChatColor.WHITE + sym + COMMA_MONEY_FMT.format(dailyTax)
                + ChatColor.YELLOW + " | Unpaid Debt: " + (unpaidDebt > 0 ? ChatColor.RED : ChatColor.GREEN)
                + sym + COMMA_MONEY_FMT.format(unpaidDebt));
    }

    private void handleSetPaid(CommandSender sender, String target, String amountStr) {
        UUID uuid = resolvePlayerUuid(target);
        if (uuid == null) {
            send(sender, ChatColor.RED + "[GDTaxRunner] Player '" + target + "' not found.");
            return;
        }
        double amount;
        try {
            amount = Double.parseDouble(amountStr);
            if (Double.isNaN(amount) || Double.isInfinite(amount) || amount < 0.0) {
                throw new NumberFormatException();
            }
        } catch (NumberFormatException e) {
            send(sender, ChatColor.RED + "[GDTaxRunner] Invalid amount: " + amountStr);
            return;
        }
        OfflinePlayer op = Bukkit.getOfflinePlayer(uuid);
        String name = op.getName() != null ? op.getName() : target;
        setCumulativeTaxPaid(uuid, name, amount);
        send(sender, ChatColor.GREEN + "[GDTaxRunner] Set cumulative property taxes paid for "
                + name + " to " + getCurrencySymbol() + COMMA_MONEY_FMT.format(round2(amount)) + ".");
    }

    private void showStatus(CommandSender sender) {
        boolean enabled = getConfig().getBoolean("enabled", true);
        boolean useGd = getConfig().getBoolean("use-gd-options", true);
        int taxHour = getConfig().getInt("tax-hour", 0);
        double taxRate = getConfig().getDouble("tax-rate", 0.1);
        int freezeDays = getConfig().getInt("freeze-after-days", 7);
        int deleteDays = getConfig().getInt("delete-after-frozen-days", 7);
        String sym = getCurrencySymbol();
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

        send(sender, ChatColor.GOLD + "=== GDTaxRunner Status (v" + getDescription().getVersion() + ") ===");
        send(sender, ChatColor.YELLOW + "Enabled: " + enabled + " | Economy: "
                + (ensureEconomy() ? economy.getName() : "NOT HOOKED"));
        send(sender, ChatColor.YELLOW + "Rate source: " + (useGd ? "GriefDefender/LuckPerms (fallback " + taxRate + ")" : ("Fixed " + taxRate))
                + " | Hour: " + taxHour + ":00 | Freeze: " + freezeDays + "d | Delete: +" + deleteDays + "d");
        send(sender, ChatColor.YELLOW + "On-claim Jobs bonus: "
                + (isJobsBonusEnabled() ? ("+" + getJobsMoneyBonusPercent() + "% cash, +" + getJobsExpBonusPercent() + "% XP (owner-only, paid-up=" + isJobsBonusRequirePaidUp() + ")") : "disabled"));
        send(sender, ChatColor.YELLOW + "PlaceholderAPI: " + (papiExpansion != null ? "hooked (%gdtax_*%)" : "not hooked"));
        send(sender, ChatColor.YELLOW + "Last run date: " + lastDate + " (" + lastTs + ")");
        send(sender, ChatColor.YELLOW + "Next scheduled run: " + nextRun);
        send(sender, ChatColor.YELLOW + "Taxable claims: " + claims.size()
                + " | Past-due: " + pastDue + " (" + sym + fmt(totalOwed) + ") | Frozen: " + frozen);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (command.getName().equalsIgnoreCase("landtop")) {
            if (args.length == 1) {
                List<String> opts = Arrays.asList("blocks", "paid", "tax");
                List<String> matches = new ArrayList<>();
                String prefix = args[0].toLowerCase(Locale.ROOT);
                for (String o : opts) {
                    if (o.startsWith(prefix)) matches.add(o);
                }
                return matches;
            }
            return new ArrayList<>();
        }

        if (!sender.hasPermission("gdtaxrunner.admin")) {
            return new ArrayList<>();
        }
        if (args.length == 1) {
            List<String> opts = Arrays.asList("dryrun", "run", "status", "stats", "setpaid", "reload");
            List<String> matches = new ArrayList<>();
            for (String o : opts) {
                if (o.startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    matches.add(o);
                }
            }
            return matches;
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("dryrun")
                || args[0].equalsIgnoreCase("stats")
                || args[0].equalsIgnoreCase("setpaid"))) {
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

    private static int parsePositiveInt(String s, int fallback) {
        try {
            int v = Integer.parseInt(s);
            return v > 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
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

    private static final class LeaderboardEntry {
        final UUID uuid;
        final String name;
        int blocks = 0;
        int claimCount = 0;
        double dailyTax = 0.0;
        double totalPaid = 0.0;

        LeaderboardEntry(UUID uuid, String name) {
            this.uuid = uuid;
            this.name = name;
        }
    }

    private static final class CachedLeaderboard {
        final List<LeaderboardEntry> entries;
        final long expiresAtMs;

        CachedLeaderboard(List<LeaderboardEntry> entries, long expiresAtMs) {
            this.entries = entries;
            this.expiresAtMs = expiresAtMs;
        }
    }
}
