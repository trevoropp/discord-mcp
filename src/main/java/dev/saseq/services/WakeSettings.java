package dev.saseq.services;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-server wake options, changeable while the bot runs and saved to disk: the server's
 * timezone, its quiet hours, the times its digest goes out, and how much earlier conversation
 * each wake carries. Everything has a default that changes nothing: no quiet hours, and digest
 * times that only matter once a channel is put in digest mode.
 */
public final class WakeSettings {

    public static final String DEFAULT_DIGEST_TIMES = "08:00,12:00,16:00,20:00";
    public static final int DEFAULT_CONTEXT_MESSAGES = 20;
    public static final int DEFAULT_CONTEXT_CHARS = 3000;
    public static final int MAX_CONTEXT_MESSAGES = 50;

    public static final class Options {
        public String timezone = "";      // empty = the bot's display timezone
        public String quietHours = "";    // "22:00-05:00", empty = none
        public String digestTimes = DEFAULT_DIGEST_TIMES;
        public int contextMessages = DEFAULT_CONTEXT_MESSAGES;
        public int contextChars = DEFAULT_CONTEXT_CHARS;
        /** Hours in which unprompted DMs from the bot wait until morning, e.g. "21:00-07:00"; empty = none. */
        public String dmQuietHours = "";
        /** Longest a DM wake waits while the person is still typing, in seconds; 0 = no typing hold. */
        public int typingHoldSeconds = DmHold.DEFAULT_CAP_SECONDS;
        /** A closing "thanks" in a DM waits for the next wake instead of starting one. */
        public boolean holdDmThanks = true;
    }

    private final Path file;
    private final ZoneId defaultZone;
    private final Map<String, Options> byGuild = new ConcurrentHashMap<>();

    public WakeSettings(Path file, ZoneId defaultZone) {
        this.file = file;
        this.defaultZone = defaultZone;
        load();
    }

    public Options of(String guildId) {
        Options o = guildId == null ? null : byGuild.get(guildId);
        return o == null ? new Options() : o;
    }

    public ZoneId zone(String guildId) {
        String tz = of(guildId).timezone;
        if (tz == null || tz.isBlank()) {
            return defaultZone;
        }
        try {
            return ZoneId.of(tz);
        } catch (Exception ex) {
            return defaultZone;
        }
    }

    /** Changes the given options (null = leave as is) after checking them, and saves. */
    public synchronized Options update(String guildId, String timezone, String quietHours, String digestTimes,
                                       Integer contextMessages, Integer contextChars) {
        Options current = of(guildId);
        Options next = new Options();
        next.timezone = current.timezone;
        next.quietHours = current.quietHours;
        next.digestTimes = current.digestTimes;
        next.contextMessages = current.contextMessages;
        next.contextChars = current.contextChars;
        next.dmQuietHours = current.dmQuietHours;
        next.typingHoldSeconds = current.typingHoldSeconds;
        next.holdDmThanks = current.holdDmThanks;
        if (timezone != null) {
            String tz = timezone.trim();
            if (tz.isEmpty() || tz.equalsIgnoreCase("default")) {
                next.timezone = "";
            } else {
                try {
                    next.timezone = ZoneId.of(tz).getId();
                } catch (Exception ex) {
                    throw new IllegalArgumentException("Unknown timezone '" + tz + "'. Use a name like Pacific/Honolulu or America/Chicago.");
                }
            }
        }
        if (quietHours != null) {
            String q = quietHours.trim();
            if (q.isEmpty() || q.equalsIgnoreCase("off") || q.equalsIgnoreCase("none")) {
                next.quietHours = "";
            } else {
                LocalTime[] range = parseRange(q);
                next.quietHours = range[0] + "-" + range[1];
            }
        }
        if (digestTimes != null) {
            String d = digestTimes.trim();
            if (d.isEmpty() || d.equalsIgnoreCase("default")) {
                next.digestTimes = DEFAULT_DIGEST_TIMES;
            } else {
                List<LocalTime> times = parseTimes(d);
                List<String> shown = new ArrayList<>();
                for (LocalTime t : times) {
                    shown.add(t.toString());
                }
                next.digestTimes = String.join(",", shown);
            }
        }
        if (contextMessages != null) {
            if (contextMessages < 0 || contextMessages > MAX_CONTEXT_MESSAGES) {
                throw new IllegalArgumentException("contextMessages must be between 0 and " + MAX_CONTEXT_MESSAGES);
            }
            next.contextMessages = contextMessages;
        }
        if (contextChars != null) {
            if (contextChars < 200 || contextChars > 20_000) {
                throw new IllegalArgumentException("contextChars must be between 200 and 20000");
            }
            next.contextChars = contextChars;
        }
        byGuild.put(guildId, next);
        save();
        return next;
    }

    /** Changes the DM options (null = leave as is) after checking them, and saves. */
    public synchronized Options updateDm(String guildId, String dmQuietHours, Integer typingHoldSeconds, Boolean holdDmThanks) {
        Options next = update(guildId, null, null, null, null, null);
        if (dmQuietHours != null) {
            String q = dmQuietHours.trim();
            if (q.isEmpty() || q.equalsIgnoreCase("off") || q.equalsIgnoreCase("none")) {
                next.dmQuietHours = "";
            } else {
                LocalTime[] range = parseRange(q);
                next.dmQuietHours = range[0] + "-" + range[1];
            }
        }
        if (typingHoldSeconds != null) {
            if (typingHoldSeconds != 0 && (typingHoldSeconds < 45 || typingHoldSeconds > DmHold.MAX_CAP_SECONDS)) {
                throw new IllegalArgumentException("typingHoldSeconds must be 0 (off) or between 45 and " + DmHold.MAX_CAP_SECONDS);
            }
            next.typingHoldSeconds = typingHoldSeconds;
        }
        if (holdDmThanks != null) {
            next.holdDmThanks = holdDmThanks;
        }
        byGuild.put(guildId, next);
        save();
        return next;
    }

    public boolean inDmQuietHours(String guildId, long nowMillis) {
        return inQuiet(of(guildId).dmQuietHours, zone(guildId), nowMillis);
    }

    public long dmQuietEnd(String guildId, long nowMillis) {
        return quietEnd(of(guildId).dmQuietHours, zone(guildId), nowMillis);
    }

    /** The start of today on this server's clock. */
    public long startOfDay(String guildId, long nowMillis) {
        return ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), zone(guildId)).toLocalDate()
                .atStartOfDay(zone(guildId)).toInstant().toEpochMilli();
    }

    // ---- time rules (pure) ----

    static LocalTime parseTime(String raw) {
        String t = raw.trim();
        try {
            if (t.matches("\\d{1,2}")) {
                return LocalTime.of(Integer.parseInt(t), 0);
            }
            if (t.matches("\\d:\\d{2}")) {
                t = "0" + t;
            }
            return LocalTime.parse(t).withSecond(0).withNano(0);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Could not read the time '" + raw + "'. Use 24-hour times such as 05:00 or 22:30.");
        }
    }

    /** "22:00-05:00" as {start, end}. The range may cross midnight; start and end must differ. */
    static LocalTime[] parseRange(String raw) {
        String[] parts = raw.trim().split("\\s*(?:-|to)\\s*");
        if (parts.length != 2) {
            throw new IllegalArgumentException("Quiet hours look like 22:00-05:00 (or off)");
        }
        LocalTime start = parseTime(parts[0]);
        LocalTime end = parseTime(parts[1]);
        if (start.equals(end)) {
            throw new IllegalArgumentException("Quiet hours need a start and an end that differ");
        }
        return new LocalTime[] {start, end};
    }

    static List<LocalTime> parseTimes(String raw) {
        List<LocalTime> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            if (!part.isBlank()) {
                LocalTime t = parseTime(part);
                if (!out.contains(t)) {
                    out.add(t);
                }
            }
        }
        if (out.isEmpty() || out.size() > 24) {
            throw new IllegalArgumentException("Give 1 to 24 digest times, such as 08:00,12:00,16:00");
        }
        out.sort(null);
        return out;
    }

    static boolean inRange(LocalTime t, LocalTime start, LocalTime end) {
        return start.isBefore(end) ? !t.isBefore(start) && t.isBefore(end)
                : !t.isBefore(start) || t.isBefore(end); // crosses midnight
    }

    /** True when the quiet hours ("22:00-05:00", or empty for none) cover this moment in this zone. */
    public static boolean inQuiet(String quietHours, ZoneId zone, long nowMillis) {
        if (quietHours == null || quietHours.isBlank()) {
            return false;
        }
        LocalTime[] r = parseRange(quietHours);
        return inRange(ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), zone).toLocalTime(), r[0], r[1]);
    }

    /** The next moment after {@code afterMillis} at which the local clock shows {@code time}. */
    static long nextAt(LocalTime time, ZoneId zone, long afterMillis) {
        ZonedDateTime candidate = ZonedDateTime.ofInstant(Instant.ofEpochMilli(afterMillis), zone).with(time);
        if (candidate.toInstant().toEpochMilli() <= afterMillis) {
            candidate = candidate.plusDays(1).with(time);
        }
        return candidate.toInstant().toEpochMilli();
    }

    /** When the quiet hours that cover {@code nowMillis} end. */
    public static long quietEnd(String quietHours, ZoneId zone, long nowMillis) {
        return nextAt(parseRange(quietHours)[1], zone, nowMillis);
    }

    /**
     * When held messages should next go out: at the end of quiet hours if they are on now,
     * otherwise at the next digest time; a digest time that falls inside quiet hours waits for
     * their end.
     */
    public static long nextRelease(String quietHours, String digestTimes, ZoneId zone, long nowMillis) {
        if (inQuiet(quietHours, zone, nowMillis)) {
            return quietEnd(quietHours, zone, nowMillis);
        }
        long best = Long.MAX_VALUE;
        for (LocalTime t : parseTimes(digestTimes == null || digestTimes.isBlank() ? DEFAULT_DIGEST_TIMES : digestTimes)) {
            best = Math.min(best, nextAt(t, zone, nowMillis));
        }
        if (inQuiet(quietHours, zone, best)) {
            return quietEnd(quietHours, zone, best);
        }
        return best;
    }

    public boolean inQuietHours(String guildId, long nowMillis) {
        return inQuiet(of(guildId).quietHours, zone(guildId), nowMillis);
    }

    public long nextRelease(String guildId, long nowMillis) {
        Options o = of(guildId);
        return nextRelease(o.quietHours, o.digestTimes, zone(guildId), nowMillis);
    }

    // ---- persistence: guildId \t timezone \t quietHours \t digestTimes \t contextMessages \t contextChars
    //                   \t dmQuietHours \t typingHoldSeconds \t holdDmThanks (the last three added later; absent in older files) ----

    private void save() {
        if (file == null) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>();
            for (Map.Entry<String, Options> e : new TreeMap<>(byGuild).entrySet()) {
                Options o = e.getValue();
                lines.add(String.join("\t", e.getKey(), o.timezone, o.quietHours, o.digestTimes,
                        String.valueOf(o.contextMessages), String.valueOf(o.contextChars),
                        o.dmQuietHours, String.valueOf(o.typingHoldSeconds), o.holdDmThanks ? "1" : "0"));
            }
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save wake options to " + file + ": " + ex.getMessage());
        }
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] f = line.split("\t", -1);
                if (f.length < 6) {
                    continue;
                }
                Options o = new Options();
                o.timezone = f[1];
                o.quietHours = f[2];
                o.digestTimes = f[3].isBlank() ? DEFAULT_DIGEST_TIMES : f[3];
                o.contextMessages = Integer.parseInt(f[4]);
                o.contextChars = Integer.parseInt(f[5]);
                if (f.length >= 9) {
                    o.dmQuietHours = f[6];
                    o.typingHoldSeconds = Integer.parseInt(f[7]);
                    o.holdDmThanks = !"0".equals(f[8]);
                }
                byGuild.put(f[0], o);
            }
        } catch (Exception ex) {
            System.err.println("Could not load wake options from " + file + ": " + ex.getMessage());
        }
    }
}
