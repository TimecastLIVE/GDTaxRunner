package com.grandland.gdtaxrunner;

import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.chat.hover.content.Text;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders /rankinfo for players so the Property Tax requirement displays inline
 * as current/needed (matching CMI's Money: current/needed format) alongside
 * the combined progress bar and clickable Next ranks link.
 */
public final class RankInfoDisplay implements Listener {

    private static final Pattern TAX_REQ_PATTERN = Pattern.compile("%gdtax_total_paid%>=([0-9]+(?:\\.[0-9]+)?)");
    private static final int BAR_SEGMENTS = 100;

    private final GDTaxRunnerPlugin plugin;
    private long cachedRanksModified = -1L;
    private final LinkedHashMap<String, RankDef> ranksByLower = new LinkedHashMap<>();

    public RankInfoDisplay(GDTaxRunnerPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerCommand(PlayerCommandPreprocessEvent event) {
        String raw = event.getMessage().trim();
        if (!raw.startsWith("/")) {
            return;
        }
        String[] parts = raw.substring(1).split("\\s+");
        if (parts.length == 0) {
            return;
        }

        String cmd0 = parts[0].toLowerCase(Locale.ROOT);
        int argStart;
        if (cmd0.equals("rankinfo") || cmd0.equals("cmi:rankinfo")) {
            argStart = 1;
        } else if ((cmd0.equals("cmi") || cmd0.equals("cmi:cmi"))
                && parts.length >= 2 && parts[1].equalsIgnoreCase("rankinfo")) {
            argStart = 2;
        } else {
            return;
        }

        Player player = event.getPlayer();
        if (!player.hasPermission("cmi.command.rankinfo")) {
            return;
        }

        loadRanksIfNeeded();
        if (ranksByLower.isEmpty()) {
            return;
        }

        String currentRankKey = getCmiRankName(player);
        if (currentRankKey == null || !ranksByLower.containsKey(currentRankKey.toLowerCase(Locale.ROOT))) {
            return;
        }
        RankDef currentRank = ranksByLower.get(currentRankKey.toLowerCase(Locale.ROOT));

        // Collect non-flag arguments (ignore CMI flags like -next, -s, etc.)
        List<String> posArgs = new ArrayList<>();
        for (int i = argStart; i < parts.length; i++) {
            if (!parts[i].startsWith("-")) {
                posArgs.add(parts[i]);
            }
        }

        // Parse optional args: /rankinfo, /rankinfo <rankName>, or /rankinfo <selfName> <rankName>
        RankDef inspectRank = null;
        int argc = posArgs.size();
        if (argc == 0) {
            if (!currentRank.nextRanks.isEmpty()) {
                inspectRank = ranksByLower.get(currentRank.nextRanks.get(0).toLowerCase(Locale.ROOT));
            }
        } else if (argc == 1) {
            String a1 = posArgs.get(0);
            RankDef byRank = ranksByLower.get(a1.toLowerCase(Locale.ROOT));
            if (byRank != null) {
                inspectRank = byRank;
            } else if (a1.equalsIgnoreCase(player.getName())) {
                if (!currentRank.nextRanks.isEmpty()) {
                    inspectRank = ranksByLower.get(currentRank.nextRanks.get(0).toLowerCase(Locale.ROOT));
                }
            } else {
                // Looking up another player — let CMI handle it
                return;
            }
        } else if (argc == 2) {
            String a1 = posArgs.get(0);
            String a2 = posArgs.get(1);
            if (a1.equalsIgnoreCase(player.getName()) && ranksByLower.containsKey(a2.toLowerCase(Locale.ROOT))) {
                inspectRank = ranksByLower.get(a2.toLowerCase(Locale.ROOT));
            } else {
                return;
            }
        } else {
            return;
        }

        Economy econ = plugin.getVaultEconomy();
        if (econ == null) {
            return;
        }

        event.setCancelled(true);
        sendRankInfo(player, currentRank, inspectRank, econ);
    }

    private void sendRankInfo(Player player, RankDef currentRank, RankDef targetRank, Economy econ) {
        player.sendMessage(ChatColor.GOLD + " Your current rank: " + color(currentRank.displayName));

        if (targetRank == null) {
            player.sendMessage(ChatColor.GOLD + " This is last rank");
            return;
        }

        double balance = Math.max(0.0, econ.getBalance(player));
        double taxPaid = Math.max(0.0, plugin.getCumulativeTaxPaid(player.getUniqueId()));

        boolean moneyMet = targetRank.moneyCost <= 0.0 || balance >= targetRank.moneyCost;
        boolean taxMet = targetRank.taxRequired <= 0.0 || taxPaid >= targetRank.taxRequired;
        boolean canRankup = moneyMet && taxMet && isDirectNextRank(currentRank, targetRank);

        String header = ChatColor.GOLD + " ------ " + color(targetRank.displayName)
                + (canRankup ? ChatColor.GREEN + " Can rankup!" : "")
                + ChatColor.GOLD + " ------";
        player.sendMessage(header);

        int reqCount = 0;
        double progressSum = 0.0;

        if (targetRank.moneyCost > 0.0) {
            reqCount++;
            double ratio = Math.min(1.0, balance / targetRank.moneyCost);
            progressSum += ratio;
            ChatColor c = moneyMet ? ChatColor.GREEN : ChatColor.RED;
            player.sendMessage(ChatColor.GOLD + " Money: " + c + formatWhole(balance)
                    + ChatColor.GOLD + "/" + ChatColor.YELLOW + formatWhole(targetRank.moneyCost));
        }

        if (targetRank.taxRequired > 0.0) {
            reqCount++;
            double ratio = Math.min(1.0, taxPaid / targetRank.taxRequired);
            progressSum += ratio;
            ChatColor c = taxMet ? ChatColor.GREEN : ChatColor.RED;
            String etaSuffix = "";
            if (!taxMet) {
                double remaining = Math.max(0.0, targetRank.taxRequired - taxPaid);
                double dailyTax = plugin.getPlayerDailyTax(player.getUniqueId());
                String sym = plugin.getCurrencySymbol();
                if (dailyTax > 0.0001) {
                    long days = Math.max(1L, (long) Math.ceil(remaining / dailyTax));
                    etaSuffix = ChatColor.GRAY + " (~" + days + "d at " + sym + formatDaily(dailyTax) + "/day)";
                } else {
                    etaSuffix = ChatColor.GRAY + " (Claim land with a Feather to earn daily tax!)";
                }
            }
            player.sendMessage(ChatColor.GOLD + " Property Tax: " + c + formatWhole(taxPaid)
                    + ChatColor.GOLD + "/" + ChatColor.YELLOW + formatWhole(targetRank.taxRequired) + etaSuffix);
        }

        double overallPct = (reqCount > 0) ? (progressSum / reqCount) * 100.0 : 100.0;
        int filled = (int) Math.round((overallPct / 100.0) * BAR_SEGMENTS);
        filled = Math.max(0, Math.min(BAR_SEGMENTS, filled));

        StringBuilder bar = new StringBuilder(" ");
        bar.append(ChatColor.GREEN);
        for (int i = 0; i < filled; i++) {
            bar.append('▏');
        }
        bar.append(ChatColor.GRAY);
        for (int i = filled; i < BAR_SEGMENTS; i++) {
            bar.append('▏');
        }

        TextComponent barComp = new TextComponent(bar.toString());
        barComp.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                new Text(ChatColor.GOLD + "Progress " + String.format(Locale.US, "%.1f%%", overallPct))));
        player.spigot().sendMessage(barComp);

        if (!targetRank.nextRanks.isEmpty()) {
            TextComponent nextLine = new TextComponent(ChatColor.GOLD + " Next ranks: ");
            for (int i = 0; i < targetRank.nextRanks.size(); i++) {
                String nextName = targetRank.nextRanks.get(i);
                RankDef nextDef = ranksByLower.get(nextName.toLowerCase(Locale.ROOT));
                if (i > 0) {
                    nextLine.addExtra(new TextComponent(ChatColor.GOLD + ", "));
                }
                TextComponent link = new TextComponent(nextDef != null ? color(nextDef.displayName) : (ChatColor.YELLOW + nextName));
                link.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/rankinfo " + nextName));
                link.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                        new Text(ChatColor.GOLD + "Check " + ChatColor.YELLOW + nextName + ChatColor.GOLD + " rank")));
                nextLine.addExtra(link);
            }
            player.spigot().sendMessage(nextLine);
        }

        player.sendMessage(ChatColor.GOLD + "--------------------------------------------------");
    }

    private static boolean isDirectNextRank(RankDef current, RankDef target) {
        for (String next : current.nextRanks) {
            if (next.equalsIgnoreCase(target.name)) {
                return true;
            }
        }
        return false;
    }

    private void loadRanksIfNeeded() {
        File cmiRanks = new File(plugin.getDataFolder().getParentFile(), "CMI/Settings/Ranks.yml");
        if (!cmiRanks.exists()) {
            return;
        }
        long mod = cmiRanks.lastModified();
        if (mod == cachedRanksModified && !ranksByLower.isEmpty()) {
            return;
        }
        cachedRanksModified = mod;
        ranksByLower.clear();

        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(cmiRanks);
        for (String key : cfg.getKeys(false)) {
            ConfigurationSection sec = cfg.getConfigurationSection(key);
            if (sec == null || !sec.getBoolean("Enabled", false)) {
                continue;
            }
            String displayName = sec.getString("DisplayName", key);
            double moneyCost = Math.max(0.0, sec.getDouble("MoneyCost", 0.0));
            List<String> nextRanks = sec.getStringList("NextRanks");
            double taxReq = 0.0;
            for (String req : sec.getStringList("PlaceholderRequirements")) {
                Matcher m = TAX_REQ_PATTERN.matcher(req);
                if (m.find()) {
                    try {
                        taxReq = Double.parseDouble(m.group(1));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            ranksByLower.put(key.toLowerCase(Locale.ROOT), new RankDef(key, displayName, moneyCost, taxReq, nextRanks));
        }
    }

    private String getCmiRankName(Player player) {
        try {
            Class<?> cmiCls = Class.forName("com.Zrips.CMI.CMI");
            Object cmi = cmiCls.getMethod("getInstance").invoke(null);
            if (cmi == null) return null;
            Object pm = cmi.getClass().getMethod("getPlayerManager").invoke(cmi);
            if (pm == null) return null;
            Object cmiUser = pm.getClass().getMethod("getUser", Player.class).invoke(pm, player);
            if (cmiUser == null) return null;
            Method getRank = cmiUser.getClass().getMethod("getRank");
            Object rank = getRank.invoke(cmiUser);
            if (rank == null) return null;
            Object name = rank.getClass().getMethod("getName").invoke(rank);
            return name != null ? name.toString() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String formatWhole(double v) {
        return String.valueOf((long) Math.floor(v + 1e-6));
    }

    private static String formatDaily(double v) {
        String s = String.format(Locale.US, "%.2f", v);
        if (s.endsWith(".00")) {
            return s.substring(0, s.length() - 3);
        }
        if (s.endsWith("0")) {
            return s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s != null ? s : "");
    }

    private static final class RankDef {
        final String name;
        final String displayName;
        final double moneyCost;
        final double taxRequired;
        final List<String> nextRanks;

        RankDef(String name, String displayName, double moneyCost, double taxRequired, List<String> nextRanks) {
            this.name = name;
            this.displayName = displayName;
            this.moneyCost = moneyCost;
            this.taxRequired = taxRequired;
            this.nextRanks = nextRanks != null ? new ArrayList<>(nextRanks) : new ArrayList<>();
        }
    }
}
