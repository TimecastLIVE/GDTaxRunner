package com.grandland.gdtaxrunner;

import com.gamingmesh.jobs.api.JobsExpGainEvent;
import com.gamingmesh.jobs.api.JobsPrePaymentEvent;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

public final class GDTaxJobsBonusListener implements Listener {

    private final GDTaxRunnerPlugin plugin;

    public GDTaxJobsBonusListener(GDTaxRunnerPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onJobsPrePayment(JobsPrePaymentEvent event) {
        if (!plugin.isJobsBonusEnabled()) {
            return;
        }
        double pct = plugin.getJobsMoneyBonusPercent();
        if (pct <= 0.0) {
            return;
        }
        double amount = event.getAmount();
        if (amount <= 0.0) {
            return;
        }
        Player player = resolveOnlinePlayer(event.getPlayer());
        if (player == null) {
            return;
        }
        if (plugin.isPlayerInOwnEligibleClaim(player, plugin.isJobsBonusRequirePaidUp())) {
            event.setAmount(amount * (1.0 + pct / 100.0));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onJobsExpGain(JobsExpGainEvent event) {
        if (!plugin.isJobsBonusEnabled()) {
            return;
        }
        double pct = plugin.getJobsExpBonusPercent();
        if (pct <= 0.0) {
            return;
        }
        double exp = event.getExp();
        if (exp <= 0.0) {
            return;
        }
        Player player = resolveOnlinePlayer(event.getPlayer());
        if (player == null) {
            return;
        }
        if (plugin.isPlayerInOwnEligibleClaim(player, plugin.isJobsBonusRequirePaidUp())) {
            event.setExp(exp * (1.0 + pct / 100.0));
        }
    }

    private static Player resolveOnlinePlayer(OfflinePlayer offlinePlayer) {
        if (offlinePlayer == null) {
            return null;
        }
        Player online = offlinePlayer.getPlayer();
        return (online != null && online.isOnline()) ? online : null;
    }
}
