package com.grandland.gdtaxrunner;

import com.griefdefender.api.Core;
import com.griefdefender.api.GriefDefender;
import com.griefdefender.api.User;
import com.griefdefender.api.claim.Claim;
import com.griefdefender.api.claim.ClaimType;
import com.griefdefender.api.data.PlayerData;
import com.griefdefender.api.event.ChangeClaimEvent;
import com.griefdefender.api.event.CreateClaimEvent;
import com.griefdefender.api.event.EventManager;
import com.griefdefender.api.event.RemoveClaimEvent;
import com.griefdefender.lib.flowpowered.math.vector.Vector3i;
import com.griefdefender.lib.kyori.adventure.text.Component;
import com.griefdefender.lib.kyori.event.EventSubscription;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Applies exponential progressive land-purchase pricing on top of GriefDefender's
 * flat economy-block-cost using exact integral pricing (100% path-independent):
 *
 *   price(B) = basePrice * 2^(B / doublingBlocks)
 *   integral(a -> b) = basePrice * (doublingBlocks / ln(2)) * (2^(b/D) - 2^(a/D))
 *
 * GriefDefender continues handling its own flat base cost/refund and confirmation prompt.
 * This listener charges only the progressive surcharge (above base) on create/expand,
 * and optionally refunds the scaled delta (above base) on abandon/shrink when refund-mode=scaled.
 */
public final class ProgressiveClaimCostListener {

    private static final double LN2 = Math.log(2.0);
    private static final DecimalFormat MONEY_FMT = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.US));
    private static final DecimalFormat INT_FMT = new DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(Locale.US));

    private final GDTaxRunnerPlugin plugin;
    private final List<EventSubscription> subscriptions = new ArrayList<>();

    public ProgressiveClaimCostListener(GDTaxRunnerPlugin plugin) {
        this.plugin = plugin;
    }

    public void register() {
        unregister();
        EventManager em = GriefDefender.getEventManager();
        if (em == null || em.getBus() == null) {
            plugin.getLogger().warning("GriefDefender EventManager unavailable; ProgressiveClaimCostListener not registered.");
            return;
        }
        subscriptions.add(em.getBus().subscribe(CreateClaimEvent.Pre.class, this::onClaimCreatePre));
        subscriptions.add(em.getBus().subscribe(ChangeClaimEvent.Resize.class, this::onClaimResize));
        subscriptions.add(em.getBus().subscribe(RemoveClaimEvent.Abandon.class, this::onClaimAbandon));
        plugin.getLogger().info("ProgressiveClaimCostListener registered (enabled=" + isEnabled()
                + ", base=" + getBasePrice()
                + ", doublingBlocks=" + getDoublingBlocks()
                + ", refundMode=" + getRefundMode() + ").");
    }

    public void unregister() {
        for (EventSubscription sub : subscriptions) {
            try {
                sub.unsubscribe();
            } catch (Throwable ignored) {
            }
        }
        subscriptions.clear();
    }

    public boolean isEnabled() {
        return plugin.getConfig().getBoolean("progressive-claim-cost.enabled", true);
    }

    public double getBasePrice() {
        return Math.max(0.0, plugin.getConfig().getDouble("progressive-claim-cost.base-price-per-block", 0.75));
    }

    public double getDoublingBlocks() {
        return Math.max(100.0, plugin.getConfig().getDouble("progressive-claim-cost.doubling-blocks", 10000.0));
    }

    public String getRefundMode() {
        String mode = plugin.getConfig().getString("progressive-claim-cost.refund-mode", "scaled");
        return mode != null && mode.equalsIgnoreCase("flat") ? "flat" : "scaled";
    }

    /** Exact integral cost of owning blocks from [fromBlocks, toBlocks]. */
    public double calculateCurveCost(double fromBlocks, double toBlocks) {
        if (toBlocks <= fromBlocks) {
            return 0.0;
        }
        double base = getBasePrice();
        double d = getDoublingBlocks();
        double coeff = base * (d / LN2);
        return round2(coeff * (Math.pow(2.0, toBlocks / d) - Math.pow(2.0, fromBlocks / d)));
    }

    public double getMarginalPrice(double ownedBlocks) {
        return getBasePrice() * Math.pow(2.0, Math.max(0.0, ownedBlocks) / getDoublingBlocks());
    }

    private boolean isBillableClaim(Claim claim) {
        return claim != null
                && !claim.isWilderness()
                && !claim.isAdminClaim()
                && !claim.isSubdivision()
                && claim.getOwnerUniqueId() != null;
    }

    private int getClaimBlocks(Claim claim) {
        int b = claim.getClaimBlocks();
        return b > 0 ? b : Math.max(0, claim.getArea());
    }

    private int getTotalOwnedBlocks(Core core, UUID ownerUuid, UUID excludeClaimId) {
        User user = core.getUser(ownerUuid);
        if (user == null || user.getPlayerData() == null) {
            return 0;
        }
        int total = 0;
        for (Claim c : user.getPlayerData().getClaims()) {
            if (c == null || !isBillableClaim(c)) continue;
            if (!ownerUuid.equals(c.getOwnerUniqueId())) continue;
            if (excludeClaimId != null && excludeClaimId.equals(c.getUniqueId())) continue;
            total += getClaimBlocks(c);
        }
        return total;
    }

    private double resolveAbandonReturnRatio(Core core, UUID ownerUuid, ClaimType claimType) {
        try {
            User user = core.getUser(ownerUuid);
            if (user != null && user.getPlayerData() != null) {
                return Math.max(0.0, Math.min(1.0, user.getPlayerData().getAbandonedReturnRatio(claimType)));
            }
        } catch (Throwable ignored) {
        }
        return 0.9;
    }

    private void onClaimCreatePre(CreateClaimEvent.Pre event) {
        if (!isEnabled()) return;
        Claim claim = event.getClaim();
        if (!isBillableClaim(claim)) return;

        Economy econ = plugin.getEconomyOrSetup();
        Core core = GriefDefender.getCore();
        if (econ == null || core == null) return;

        UUID ownerUuid = claim.getOwnerUniqueId();
        UUID claimId = claim.getUniqueId();
        int deltaBlocks = getClaimBlocks(claim);
        if (deltaBlocks <= 0) return;

        int oldBlocks = getTotalOwnedBlocks(core, ownerUuid, claimId);
        int newBlocks = oldBlocks + deltaBlocks;

        double baseCost = round2(getBasePrice() * deltaBlocks);
        double totalCost = calculateCurveCost(oldBlocks, newBlocks);
        double surcharge = round2(Math.max(0.0, totalCost - baseCost));
        if (surcharge < 0.01) return;

        OfflinePlayer offline = Bukkit.getOfflinePlayer(ownerUuid);
        double balance = econ.getBalance(offline);
        String sym = plugin.getCurrencySymbol();

        if (balance + 0.001 < totalCost) {
            double avgPerBlock = totalCost / deltaBlocks;
            String msg = ChatColor.RED + "This claim costs " + ChatColor.GOLD + sym + MONEY_FMT.format(totalCost)
                    + ChatColor.RED + " (" + sym + MONEY_FMT.format(avgPerBlock) + "/blk avg: "
                    + sym + MONEY_FMT.format(baseCost) + " base + "
                    + sym + MONEY_FMT.format(surcharge) + " scale). Your balance: "
                    + ChatColor.YELLOW + sym + MONEY_FMT.format(balance);
            event.cancelled(true);
            event.setMessage(Component.text(ChatColor.stripColor(msg)));
            Player online = Bukkit.getPlayer(ownerUuid);
            if (online != null) {
                online.sendMessage(msg);
            }
            return;
        }

        // Verify 1 tick later that GriefDefender actually created the claim before withdrawing surcharge
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            Claim created = core.getClaim(claimId);
            if (created == null || !ownerUuid.equals(created.getOwnerUniqueId())) {
                return;
            }
            EconomyResponse resp = econ.withdrawPlayer(offline, surcharge);
            if (resp.transactionSuccess()) {
                double avgPerBlock = totalCost / deltaBlocks;
                plugin.getLogger().info("[ProgressiveClaimCost] Charged " + ownerUuid
                        + " surcharge " + sym + MONEY_FMT.format(surcharge)
                        + " for new claim " + claimId + " (" + oldBlocks + " -> " + newBlocks
                        + " blocks, total " + sym + MONEY_FMT.format(totalCost) + ").");
                plugin.recordActivityReport(ownerUuid, offline.getName() != null ? offline.getName() : "Player",
                        "land", "purchase", "Land Registry", "Claim Land", deltaBlocks,
                        -totalCost, totalCost, totalCost,
                        "New claim " + deltaBlocks + " blk (" + oldBlocks + " -> " + newBlocks + ")");
                Player online = Bukkit.getPlayer(ownerUuid);
                if (online != null) {
                    online.sendMessage(ChatColor.GRAY + "[Land] " + ChatColor.WHITE + "Claimed "
                            + ChatColor.AQUA + INT_FMT.format(deltaBlocks) + ChatColor.WHITE + " blocks ("
                            + INT_FMT.format(oldBlocks) + " -> " + INT_FMT.format(newBlocks) + "): "
                            + ChatColor.GOLD + sym + MONEY_FMT.format(baseCost) + ChatColor.GRAY + " base + "
                            + ChatColor.GOLD + sym + MONEY_FMT.format(surcharge) + ChatColor.GRAY + " scale = "
                            + ChatColor.GREEN + sym + MONEY_FMT.format(totalCost) + ChatColor.GRAY
                            + " (avg " + sym + MONEY_FMT.format(avgPerBlock) + "/blk).");
                }
            } else {
                plugin.getLogger().warning("[ProgressiveClaimCost] Failed to withdraw surcharge "
                        + sym + MONEY_FMT.format(surcharge) + " from " + ownerUuid + ": " + resp.errorMessage);
            }
        }, 1L);
    }

    private void onClaimResize(ChangeClaimEvent.Resize event) {
        if (!isEnabled()) return;
        Claim claim = event.getClaim();
        if (!isBillableClaim(claim)) return;

        Economy econ = plugin.getEconomyOrSetup();
        Core core = GriefDefender.getCore();
        if (econ == null || core == null) return;

        UUID ownerUuid = claim.getOwnerUniqueId();
        UUID claimId = claim.getUniqueId();
        int prevClaimBlocks = getClaimBlocks(claim);
        int estimatedNewClaimBlocks = estimateResizedBlocks(claim, event.getStartCorner(), event.getEndCorner());
        int deltaBlocks = estimatedNewClaimBlocks - prevClaimBlocks;
        if (deltaBlocks == 0) return;

        int oldTotalBlocks = getTotalOwnedBlocks(core, ownerUuid, null);
        int newTotalBlocks = Math.max(0, oldTotalBlocks + deltaBlocks);
        OfflinePlayer offline = Bukkit.getOfflinePlayer(ownerUuid);
        String sym = plugin.getCurrencySymbol();

        if (deltaBlocks > 0) {
            double baseCost = round2(getBasePrice() * deltaBlocks);
            double totalCost = calculateCurveCost(oldTotalBlocks, newTotalBlocks);
            double surcharge = round2(Math.max(0.0, totalCost - baseCost));
            if (surcharge < 0.01) return;

            double balance = econ.getBalance(offline);
            if (balance + 0.001 < totalCost) {
                double avgPerBlock = totalCost / deltaBlocks;
                String msg = ChatColor.RED + "Expanding by " + INT_FMT.format(deltaBlocks) + " blocks costs "
                        + ChatColor.GOLD + sym + MONEY_FMT.format(totalCost)
                        + ChatColor.RED + " (" + sym + MONEY_FMT.format(avgPerBlock) + "/blk avg: "
                        + sym + MONEY_FMT.format(baseCost) + " base + "
                        + sym + MONEY_FMT.format(surcharge) + " scale). Your balance: "
                        + ChatColor.YELLOW + sym + MONEY_FMT.format(balance);
                event.cancelled(true);
                event.setMessage(Component.text(ChatColor.stripColor(msg)));
                Player online = Bukkit.getPlayer(ownerUuid);
                if (online != null) {
                    online.sendMessage(msg);
                }
                return;
            }

            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                Claim updated = core.getClaim(claimId);
                if (updated == null) return;
                int actualDelta = getClaimBlocks(updated) - prevClaimBlocks;
                if (actualDelta <= 0) return;

                double actualBase = round2(getBasePrice() * actualDelta);
                double actualTotal = calculateCurveCost(oldTotalBlocks, oldTotalBlocks + actualDelta);
                double actualSurcharge = round2(Math.max(0.0, actualTotal - actualBase));
                if (actualSurcharge < 0.01) return;

                EconomyResponse resp = econ.withdrawPlayer(offline, actualSurcharge);
                if (resp.transactionSuccess()) {
                    double avgPerBlock = actualTotal / actualDelta;
                    plugin.getLogger().info("[ProgressiveClaimCost] Charged " + ownerUuid
                            + " resize surcharge " + sym + MONEY_FMT.format(actualSurcharge)
                            + " on claim " + claimId + " (" + oldTotalBlocks + " -> "
                            + (oldTotalBlocks + actualDelta) + " blocks).");
                    plugin.recordActivityReport(ownerUuid, offline.getName() != null ? offline.getName() : "Player",
                            "land", "purchase", "Land Registry", "Expand Claim", actualDelta,
                            -actualTotal, actualTotal, actualTotal,
                            "Resize +" + actualDelta + " blk (" + oldTotalBlocks + " -> " + (oldTotalBlocks + actualDelta) + ")");
                    Player online = Bukkit.getPlayer(ownerUuid);
                    if (online != null) {
                        online.sendMessage(ChatColor.GRAY + "[Land] " + ChatColor.WHITE + "Expanded by "
                                + ChatColor.AQUA + INT_FMT.format(actualDelta) + ChatColor.WHITE + " blocks ("
                                + INT_FMT.format(oldTotalBlocks) + " -> " + INT_FMT.format(oldTotalBlocks + actualDelta) + "): "
                                + ChatColor.GOLD + sym + MONEY_FMT.format(actualBase) + ChatColor.GRAY + " base + "
                                + ChatColor.GOLD + sym + MONEY_FMT.format(actualSurcharge) + ChatColor.GRAY + " scale = "
                                + ChatColor.GREEN + sym + MONEY_FMT.format(actualTotal) + ChatColor.GRAY
                                + " (avg " + sym + MONEY_FMT.format(avgPerBlock) + "/blk).");
                    }
                }
            }, 1L);
        } else if ("scaled".equals(getRefundMode())) {
            ClaimType claimType = claim.getType();
            double ratio = resolveAbandonReturnRatio(core, ownerUuid, claimType);

            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                Claim updated = core.getClaim(claimId);
                if (updated == null) return;
                int shrunkBlocks = prevClaimBlocks - getClaimBlocks(updated);
                if (shrunkBlocks <= 0) return;

                int afterTotal = Math.max(0, oldTotalBlocks - shrunkBlocks);
                double curveValue = calculateCurveCost(afterTotal, oldTotalBlocks);
                double baseRefund = round2(ratio * getBasePrice() * shrunkBlocks);
                double totalRefund = round2(ratio * curveValue);
                double abandonFee = round2(Math.max(0.0, curveValue - totalRefund));
                if (abandonFee >= 0.01) {
                    plugin.recordActivityReport(ownerUuid, offline.getName() != null ? offline.getName() : "Player",
                            "land", "abandon_fee", "Land Registry", "Shrink Land Fee", shrunkBlocks,
                            -abandonFee, abandonFee, abandonFee,
                            "Shrink -" + shrunkBlocks + " blk (" + Math.round((1.0 - ratio) * 100.0) + "% fee)");
                }
                double extraRefund = round2(Math.max(0.0, totalRefund - baseRefund));
                if (extraRefund < 0.01) return;

                EconomyResponse resp = econ.depositPlayer(offline, extraRefund);
                if (resp.transactionSuccess()) {
                    Player online = Bukkit.getPlayer(ownerUuid);
                    if (online != null) {
                        online.sendMessage(ChatColor.GRAY + "[Land] " + ChatColor.WHITE + "Scaled shrink refund bonus: "
                                + ChatColor.GREEN + "+" + sym + MONEY_FMT.format(extraRefund)
                                + ChatColor.GRAY + " (total " + sym + MONEY_FMT.format(totalRefund)
                                + " at " + Math.round(ratio * 100.0) + "%).");
                    }
                }
            }, 1L);
        }
    }

    private void onClaimAbandon(RemoveClaimEvent.Abandon event) {
        if (!isEnabled() || !"scaled".equals(getRefundMode())) return;
        Economy econ = plugin.getEconomyOrSetup();
        Core core = GriefDefender.getCore();
        if (econ == null || core == null) return;

        // Snapshot claims being abandoned before GD removes them
        List<Claim> claims = event.getClaims();
        if (claims == null || claims.isEmpty()) return;

        Set<UUID> seen = new HashSet<>();
        class PendingAbandon {
            final UUID claimId;
            final UUID ownerUuid;
            final int claimBlocks;
            final ClaimType type;
            final int oldTotal;
            PendingAbandon(UUID claimId, UUID ownerUuid, int claimBlocks, ClaimType type, int oldTotal) {
                this.claimId = claimId;
                this.ownerUuid = ownerUuid;
                this.claimBlocks = claimBlocks;
                this.type = type;
                this.oldTotal = oldTotal;
            }
        }
        List<PendingAbandon> pending = new ArrayList<>();
        for (Claim c : claims) {
            if (!isBillableClaim(c) || !seen.add(c.getUniqueId())) continue;
            UUID ownerUuid = c.getOwnerUniqueId();
            int blocks = getClaimBlocks(c);
            if (blocks <= 0) continue;
            int oldTotal = getTotalOwnedBlocks(core, ownerUuid, null);
            pending.add(new PendingAbandon(c.getUniqueId(), ownerUuid, blocks, c.getType(), oldTotal));
        }
        if (pending.isEmpty()) return;

        String sym = plugin.getCurrencySymbol();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            // Process per-owner sequentially from highest block count down
            java.util.Map<UUID, Integer> runningTotal = new java.util.HashMap<>();
            for (PendingAbandon pa : pending) {
                // Only refund if claim was actually removed
                if (core.getClaim(pa.claimId) != null) continue;
                int before = runningTotal.getOrDefault(pa.ownerUuid, pa.oldTotal);
                int after = Math.max(0, before - pa.claimBlocks);
                runningTotal.put(pa.ownerUuid, after);

                double ratio = resolveAbandonReturnRatio(core, pa.ownerUuid, pa.type);
                double curveValue = calculateCurveCost(after, before);
                double baseRefund = round2(ratio * getBasePrice() * pa.claimBlocks);
                double totalRefund = round2(ratio * curveValue);
                double abandonFee = round2(Math.max(0.0, curveValue - totalRefund));
                OfflinePlayer offline = Bukkit.getOfflinePlayer(pa.ownerUuid);
                if (abandonFee >= 0.01) {
                    plugin.recordActivityReport(pa.ownerUuid, offline.getName() != null ? offline.getName() : "Player",
                            "land", "abandon_fee", "Land Registry", "Abandon Land Fee", pa.claimBlocks,
                            -abandonFee, abandonFee, abandonFee,
                            "Abandon -" + pa.claimBlocks + " blk (" + Math.round((1.0 - ratio) * 100.0) + "% fee)");
                }
                double extraRefund = round2(Math.max(0.0, totalRefund - baseRefund));
                if (extraRefund < 0.01) continue;

                EconomyResponse resp = econ.depositPlayer(offline, extraRefund);
                if (resp.transactionSuccess()) {
                    plugin.getLogger().info("[ProgressiveClaimCost] Refunded scaled abandon bonus "
                            + sym + MONEY_FMT.format(extraRefund) + " to " + pa.ownerUuid
                            + " for claim " + pa.claimId + " (" + before + " -> " + after
                            + " blocks, ratio=" + ratio + ").");
                    Player online = Bukkit.getPlayer(pa.ownerUuid);
                    if (online != null) {
                        online.sendMessage(ChatColor.GRAY + "[Land] " + ChatColor.WHITE + "Scaled abandon refund bonus: "
                                + ChatColor.GREEN + "+" + sym + MONEY_FMT.format(extraRefund)
                                + ChatColor.GRAY + " (total " + sym + MONEY_FMT.format(totalRefund)
                                + " at " + Math.round(ratio * 100.0) + "%).");
                    }
                }
            }
        }, 1L);
    }

    private int estimateResizedBlocks(Claim claim, Vector3i start, Vector3i end) {
        if (start == null || end == null) {
            return getClaimBlocks(claim);
        }
        long dx = Math.abs((long) end.getX() - (long) start.getX()) + 1L;
        long dz = Math.abs((long) end.getZ() - (long) start.getZ()) + 1L;
        if (!claim.isCuboid()) {
            return (int) Math.min(Integer.MAX_VALUE, dx * dz);
        }
        long dy = Math.abs((long) end.getY() - (long) start.getY()) + 1L;
        long vol = dx * dy * dz;
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1L, vol / 256L));
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
