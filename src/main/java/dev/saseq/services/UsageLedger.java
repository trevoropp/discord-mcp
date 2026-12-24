package dev.saseq.services;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Tool usage per day and per tool, kept on disk so the figures survive a restart of the bot.
 * Each entry is {calls, bytes returned, milliseconds, errors, largest single response}.
 */
public final class UsageLedger {

    public static final int DAYS_KEPT = 35;

    private final Path file;
    /** day (yyyy-MM-dd) -> tool -> {calls, bytes, millis, errors, maxBytes}. */
    private final TreeMap<String, Map<String, long[]>> days = new TreeMap<>();
    private boolean dirty;

    public UsageLedger(Path file) {
        this.file = file;
        load();
    }

    public synchronized void add(String day, String tool, long bytes, long millis, boolean error) {
        long[] c = days.computeIfAbsent(day, k -> new LinkedHashMap<>()).computeIfAbsent(tool, k -> new long[5]);
        c[0]++;
        c[2] += millis;
        if (error) {
            c[3]++;
        } else {
            c[1] += bytes;
            c[4] = Math.max(c[4], bytes);
        }
        dirty = true;
    }

    /** Per tool, summed over every day from {@code fromDay} on. */
    public synchronized Map<String, long[]> totals(String fromDay) {
        Map<String, long[]> out = new LinkedHashMap<>();
        for (Map<String, long[]> tools : days.tailMap(fromDay, true).values()) {
            for (Map.Entry<String, long[]> e : tools.entrySet()) {
                long[] sum = out.computeIfAbsent(e.getKey(), k -> new long[5]);
                long[] c = e.getValue();
                sum[0] += c[0];
                sum[1] += c[1];
                sum[2] += c[2];
                sum[3] += c[3];
                sum[4] = Math.max(sum[4], c[4]);
            }
        }
        return out;
    }

    /** Per day from {@code fromDay} on: {calls, bytes}. */
    public synchronized Map<String, long[]> byDay(String fromDay) {
        Map<String, long[]> out = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, long[]>> d : days.tailMap(fromDay, true).entrySet()) {
            long[] sum = new long[2];
            for (long[] c : d.getValue().values()) {
                sum[0] += c[0];
                sum[1] += c[1];
            }
            out.put(d.getKey(), sum);
        }
        return out;
    }

    /** The first day with anything on record, or null. */
    public synchronized String firstDay() {
        return days.isEmpty() ? null : days.firstKey();
    }

    public synchronized void clear() {
        days.clear();
        dirty = true;
        save();
    }

    /** Drops days older than the oldest one to keep, then writes the file if anything changed. */
    public synchronized void save(String oldestDayToKeep) {
        if (oldestDayToKeep != null && !days.headMap(oldestDayToKeep, false).isEmpty()) {
            days.headMap(oldestDayToKeep, false).clear();
            dirty = true;
        }
        save();
    }

    private void save() {
        if (file == null || !dirty) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>();
            for (Map.Entry<String, Map<String, long[]>> d : days.entrySet()) {
                for (Map.Entry<String, long[]> t : d.getValue().entrySet()) {
                    long[] c = t.getValue();
                    lines.add(d.getKey() + "\t" + t.getKey() + "\t" + c[0] + "\t" + c[1] + "\t" + c[2] + "\t" + c[3] + "\t" + c[4]);
                }
            }
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            dirty = false;
        } catch (Exception ex) {
            System.err.println("Could not save tool usage to " + file + ": " + ex.getMessage());
        }
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] f = line.split("\t");
                if (f.length != 7) {
                    continue;
                }
                long[] c = new long[5];
                for (int i = 0; i < 5; i++) {
                    c[i] = Long.parseLong(f[i + 2]);
                }
                days.computeIfAbsent(f[0], k -> new LinkedHashMap<>()).put(f[1], c);
            }
        } catch (Exception ex) {
            System.err.println("Could not load tool usage from " + file + ": " + ex.getMessage());
        }
    }
}
