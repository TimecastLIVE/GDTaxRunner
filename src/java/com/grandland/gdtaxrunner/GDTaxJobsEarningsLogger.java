package com.grandland.gdtaxrunner;

import com.gamingmesh.jobs.Jobs;
import com.gamingmesh.jobs.PlayerManager;
import com.gamingmesh.jobs.container.CurrencyType;
import com.gamingmesh.jobs.container.JobsPlayer;
import com.gamingmesh.jobs.container.Log;
import com.gamingmesh.jobs.container.LogAmounts;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Workaround for an upstream bug in Jobs Reborn 5.2.6.7 where JobsDAO.saveLog()
 * sets PreparedStatement parameters in a loop without calling addBatch(), causing
 * most log rows to be dropped from jobs.sqlite.db.
 *
 * This logger reads Jobs Reborn's accurate in-memory JobsPlayer.getLog() every
 * 30 seconds (and on PlayerQuitEvent / plugin disable) and appends deduplicated
 * NDJSON delta records to plugins/GDTaxRunner/jobs-earnings.jsonl.
 */
public final class GDTaxJobsEarningsLogger implements Listener {

    private static final double EPS = 0.0001;

    private final GDTaxRunnerPlugin plugin;
    private final File logFile;
    private final Map<String, Snapshot> persistedByKey = new HashMap<>();
    private final Map<String, Snapshot> lastSeenByKey = new HashMap<>();

    public GDTaxJobsEarningsLogger(GDTaxRunnerPlugin plugin) {
        this.plugin = plugin;
        this.logFile = new File(plugin.getDataFolder(), "jobs-earnings.jsonl");
        loadPersistedTotals();
    }

    public File getLogFile() {
        return logFile;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerQuit(PlayerQuitEvent event) {
        try {
            flushPlayer(event.getPlayer());
        } catch (Throwable t) {
            plugin.getLogger().warning("Failed to flush Jobs earnings on quit for "
                    + event.getPlayer().getName() + ": " + t.getMessage());
        }
    }

    public void flushAllOnline() {
        try {
            List<String> lines = new ArrayList<>();
            long nowMs = System.currentTimeMillis();
            for (Player player : Bukkit.getOnlinePlayers()) {
                collectPlayerDeltas(player, nowMs, lines);
            }
            if (!lines.isEmpty()) {
                appendLines(lines);
            }
        } catch (Throwable t) {
            plugin.getLogger().warning("Failed to flush Jobs earnings: " + t.getMessage());
        }
    }

    public void flushPlayer(Player player) {
        if (player == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        collectPlayerDeltas(player, System.currentTimeMillis(), lines);
        if (!lines.isEmpty()) {
            appendLines(lines);
        }
    }

    private void collectPlayerDeltas(Player player, long nowMs, List<String> outLines) {
        PlayerManager pm = Jobs.getPlayerManager();
        if (pm == null) {
            return;
        }
        JobsPlayer jp = pm.getJobsPlayer(player);
        if (jp == null) {
            return;
        }
        Map<String, Log> logs = jp.getLog();
        if (logs == null || logs.isEmpty()) {
            return;
        }

        String uuid = player.getUniqueId().toString();
        String name = player.getName();

        for (Log log : logs.values()) {
            if (log == null) {
                continue;
            }
            Map<String, LogAmounts> amountMap = log.getAmountList();
            if (amountMap == null || amountMap.isEmpty()) {
                continue;
            }
            int date = log.getDate();
            String action = log.getActionType() != null ? log.getActionType() : "Unknown";

            for (Map.Entry<String, LogAmounts> entry : amountMap.entrySet()) {
                String item = entry.getKey() != null ? entry.getKey() : "Unknown";
                LogAmounts amounts = entry.getValue();
                if (amounts == null) {
                    continue;
                }

                String key = date + "|" + uuid + "|" + action + "|" + item;
                Snapshot cur = new Snapshot(
                        amounts.getCount(),
                        safeDouble(amounts.get(CurrencyType.MONEY)),
                        safeDouble(amounts.get(CurrencyType.EXP)),
                        safeDouble(amounts.get(CurrencyType.POINTS))
                );

                Snapshot prev = lastSeenByKey.get(key);
                if (prev == null) {
                    Snapshot persisted = persistedByKey.get(key);
                    if (persisted != null) {
                        prev = persisted;
                        if (cur.count < prev.count
                                || cur.money + EPS < prev.money
                                || cur.exp + EPS < prev.exp
                                || cur.points + EPS < prev.points) {
                            // After restart Jobs may have loaded partial/stale SQLite data;
                            // track from the current in-memory value without emitting negative deltas.
                            lastSeenByKey.put(key, cur);
                            continue;
                        }
                    } else {
                        prev = Snapshot.ZERO;
                    }
                } else if (cur.count < prev.count) {
                    // Counter reset while online (e.g. reload/reset)
                    lastSeenByKey.put(key, cur);
                    continue;
                }

                int dCount = Math.max(0, cur.count - prev.count);
                double dMoney = Math.max(0.0, cur.money - prev.money);
                double dExp = Math.max(0.0, cur.exp - prev.exp);
                double dPoints = Math.max(0.0, cur.points - prev.points);

                if (dCount > 0 || dMoney > EPS || dExp > EPS || dPoints > EPS) {
                    String line = String.format(
                            Locale.US,
                            "{\"ts\":%d,\"date\":%d,\"uuid\":\"%s\",\"name\":\"%s\",\"action\":\"%s\",\"item\":\"%s\",\"count\":%d,\"money\":%.4f,\"exp\":%.4f,\"points\":%.4f}",
                            nowMs,
                            date,
                            escapeJson(uuid),
                            escapeJson(name),
                            escapeJson(action),
                            escapeJson(item),
                            dCount,
                            dMoney,
                            dExp,
                            dPoints
                    );
                    outLines.add(line);
                    lastSeenByKey.put(key, cur);

                    Snapshot total = persistedByKey.getOrDefault(key, Snapshot.ZERO);
                    persistedByKey.put(key, new Snapshot(
                            total.count + dCount,
                            total.money + dMoney,
                            total.exp + dExp,
                            total.points + dPoints
                    ));
                } else if (!lastSeenByKey.containsKey(key)) {
                    lastSeenByKey.put(key, cur);
                }
            }
        }
    }

    private void appendLines(List<String> lines) {
        try {
            File parent = logFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            try (BufferedWriter writer = Files.newBufferedWriter(
                    logFile.toPath(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            )) {
                for (String line : lines) {
                    writer.write(line);
                    writer.newLine();
                }
            }
        } catch (IOException e) {
            plugin.getLogger().warning("Failed to write Jobs earnings log (" + logFile.getName() + "): " + e.getMessage());
        }
    }

    private void loadPersistedTotals() {
        persistedByKey.clear();
        if (!logFile.exists()) {
            return;
        }
        int loadedLines = 0;
        try (BufferedReader reader = Files.newBufferedReader(logFile.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.charAt(0) != '{') {
                    continue;
                }
                int date = (int) extractJsonLong(line, "date", -1);
                String uuid = extractJsonString(line, "uuid");
                String action = extractJsonString(line, "action");
                String item = extractJsonString(line, "item");
                if (date <= 0 || uuid == null || action == null || item == null) {
                    continue;
                }
                int count = (int) extractJsonLong(line, "count", 0);
                double money = safeDouble(extractJsonDouble(line, "money", 0.0));
                double exp = safeDouble(extractJsonDouble(line, "exp", 0.0));
                double points = safeDouble(extractJsonDouble(line, "points", 0.0));

                String key = date + "|" + uuid + "|" + action + "|" + item;
                Snapshot prev = persistedByKey.getOrDefault(key, Snapshot.ZERO);
                persistedByKey.put(key, new Snapshot(
                        prev.count + Math.max(0, count),
                        prev.money + Math.max(0.0, money),
                        prev.exp + Math.max(0.0, exp),
                        prev.points + Math.max(0.0, points)
                ));
                loadedLines++;
            }
        } catch (IOException e) {
            plugin.getLogger().warning("Failed to read existing Jobs earnings log: " + e.getMessage());
        }
        if (loadedLines > 0) {
            plugin.getLogger().info("Loaded " + loadedLines + " existing Jobs earnings delta record(s) for deduplication.");
        }
    }

    private static double safeDouble(double v) {
        return (Double.isFinite(v) && v > 0.0) ? v : 0.0;
    }

    private static String escapeJson(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    private static String extractJsonString(String json, String field) {
        String token = "\"" + field + "\":\"";
        int idx = json.indexOf(token);
        if (idx < 0) {
            return null;
        }
        int i = idx + token.length();
        StringBuilder sb = new StringBuilder();
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '"') {
                return sb.toString();
            }
            if (c == '\\' && i + 1 < json.length()) {
                char next = json.charAt(++i);
                switch (next) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (i + 4 < json.length()) {
                            String hex = json.substring(i + 1, i + 5);
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                sb.append('?');
                            }
                        }
                    }
                    default -> sb.append(next);
                }
            } else {
                sb.append(c);
            }
            i++;
        }
        return null;
    }

    private static long extractJsonLong(String json, String field, long fallback) {
        String raw = extractJsonNumberToken(json, field);
        if (raw == null) {
            return fallback;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static double extractJsonDouble(String json, String field, double fallback) {
        String raw = extractJsonNumberToken(json, field);
        if (raw == null) {
            return fallback;
        }
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String extractJsonNumberToken(String json, String field) {
        String token = "\"" + field + "\":";
        int idx = json.indexOf(token);
        if (idx < 0) {
            return null;
        }
        int start = idx + token.length();
        while (start < json.length() && Character.isWhitespace(json.charAt(start))) {
            start++;
        }
        int end = start;
        while (end < json.length()) {
            char c = json.charAt(end);
            if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                end++;
            } else {
                break;
            }
        }
        return end > start ? json.substring(start, end) : null;
    }

    private static final class Snapshot {
        static final Snapshot ZERO = new Snapshot(0, 0.0, 0.0, 0.0);

        final int count;
        final double money;
        final double exp;
        final double points;

        Snapshot(int count, double money, double exp, double points) {
            this.count = count;
            this.money = money;
            this.exp = exp;
            this.points = points;
        }
    }
}
