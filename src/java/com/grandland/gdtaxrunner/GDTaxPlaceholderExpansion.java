package com.grandland.gdtaxrunner;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;

public final class GDTaxPlaceholderExpansion extends PlaceholderExpansion {

    private static final DecimalFormat COMMA_FMT = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.US));

    private final GDTaxRunnerPlugin plugin;

    public GDTaxPlaceholderExpansion(GDTaxRunnerPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public String getIdentifier() {
        return "gdtax";
    }

    @Override
    public String getAuthor() {
        return "GrandLand";
    }

    @Override
    public String getVersion() {
        return plugin.getDescription().getVersion();
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer player, String params) {
        if (player == null || params == null) {
            return "";
        }
        String key = params.toLowerCase(Locale.ROOT);
        String sym = plugin.getCurrencySymbol();

        switch (key) {
            case "total_paid":
                return String.format(Locale.US, "%.2f", plugin.getCumulativeTaxPaid(player.getUniqueId()));
            case "total_paid_formatted":
                return sym + COMMA_FMT.format(plugin.getCumulativeTaxPaid(player.getUniqueId()));
            case "blocks":
                return String.valueOf(plugin.getPlayerActiveClaimBlocks(player.getUniqueId()));
            case "claims":
                return String.valueOf(plugin.getPlayerActiveClaimCount(player.getUniqueId()));
            case "daily_tax":
                return String.format(Locale.US, "%.2f", plugin.getPlayerDailyTax(player.getUniqueId()));
            case "daily_tax_formatted":
                return sym + COMMA_FMT.format(plugin.getPlayerDailyTax(player.getUniqueId()));
            case "on_own_claim": {
                Player online = player.getPlayer();
                if (online == null || !online.isOnline()) {
                    return "false";
                }
                return String.valueOf(plugin.isPlayerInOwnEligibleClaim(online, plugin.isJobsBonusRequirePaidUp()));
            }
            default:
                return null;
        }
    }
}
