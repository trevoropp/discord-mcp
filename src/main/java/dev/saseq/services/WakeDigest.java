package dev.saseq.services;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Messages that wait for a server's next digest instead of waking its agent: everything in a
 * channel set to digest mode, and ordinary watched-channel messages that arrive during the
 * server's quiet hours. One buffer per server, released at one moment as a single wake. The
 * buffer is saved to disk, so a restart of the bot neither loses it nor releases it early.
 */
public final class WakeDigest {

    public static final int MAX_LINES = 400;

    /**
     * {@code respond}: this message would have woken the agent with attention "respond" had it not
     * been held (a post in a fast channel such as attendance, or one that looks addressed to the
     * bot), so it needs handling when the digest arrives, not just reading.
     */
    public record Line(String channelId, String channelName, String messageId, String userId, String from,
                       long at, String text, int files, boolean edited, boolean respond) {}

    private final Map<String, List<Line>> held = new HashMap<>();
    private final Map<String, Long> dueAt = new HashMap<>();
    private final Path file;

    public WakeDigest(Path file) {
        this.file = file;
        load();
    }

    /** Holds a message for this server's digest, due no later than {@code due}. An edit replaces the held copy. */
    public synchronized void add(String guildId, Line line, long due) {
        List<Line> lines = held.computeIfAbsent(guildId, k -> new ArrayList<>());
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).messageId().equals(line.messageId())) {
                lines.set(i, line);
                save();
                return;
            }
        }
        lines.add(line);
        while (lines.size() > MAX_LINES) {
            lines.remove(0);
        }
        dueAt.merge(guildId, due, Math::min);
        save();
    }

    /** True when this message is waiting in a digest, in which case the edit just updates it. */
    public synchronized boolean replaceIfHeld(String guildId, Line line) {
        List<Line> lines = held.get(guildId);
        if (lines == null) {
            return false;
        }
        for (int i = 0; i < lines.size(); i++) {
            Line held = lines.get(i);
            if (held.messageId().equals(line.messageId())) {
                // an edit keeps whether the original needed handling
                lines.set(i, new Line(line.channelId(), line.channelName(), line.messageId(), line.userId(), line.from(),
                        held.at(), line.text(), line.files(), line.edited(), held.respond() || line.respond()));
                save();
                return true;
            }
        }
        return false;
    }

    public synchronized List<String> dueGuilds(long now) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Long> e : dueAt.entrySet()) {
            List<Line> lines = held.get(e.getKey());
            if (e.getValue() <= now && lines != null && !lines.isEmpty()) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    public synchronized List<String> guildsHolding() {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, List<Line>> e : held.entrySet()) {
            if (!e.getValue().isEmpty()) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    /** Removes and returns everything held for this server, oldest first. */
    public synchronized List<Line> take(String guildId) {
        dueAt.remove(guildId);
        List<Line> lines = held.remove(guildId);
        save();
        return lines == null ? List.of() : lines;
    }

    public synchronized int size(String guildId) {
        List<Line> lines = held.get(guildId);
        return lines == null ? 0 : lines.size();
    }

    public synchronized Long dueAt(String guildId) {
        return dueAt.get(guildId);
    }

    // ---- persistence: "due \t guildId \t millis" and "line \t guildId \t fields..." ----

    private static String b64(String v) {
        return Base64.getEncoder().encodeToString((v == null ? "" : v).getBytes(StandardCharsets.UTF_8));
    }

    private static String unb64(String v) {
        return new String(Base64.getDecoder().decode(v), StandardCharsets.UTF_8);
    }

    private void save() {
        if (file == null) {
            return;
        }
        try {
            List<String> out = new ArrayList<>();
            for (Map.Entry<String, Long> e : dueAt.entrySet()) {
                out.add("due\t" + e.getKey() + "\t" + e.getValue());
            }
            for (Map.Entry<String, List<Line>> e : held.entrySet()) {
                for (Line l : e.getValue()) {
                    out.add(String.join("\t", "line", e.getKey(), l.channelId(), b64(l.channelName()), l.messageId(), l.userId(),
                            b64(l.from()), String.valueOf(l.at()), b64(l.text()), String.valueOf(l.files()), l.edited() ? "1" : "0",
                            l.respond() ? "1" : "0"));
                }
            }
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, out, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save the digest buffer to " + file + ": " + ex.getMessage());
        }
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] f = raw.split("\t", -1);
                if (f.length == 3 && f[0].equals("due")) {
                    dueAt.put(f[1], Long.parseLong(f[2]));
                } else if ((f.length == 11 || f.length == 12) && f[0].equals("line")) {
                    held.computeIfAbsent(f[1], k -> new ArrayList<>()).add(new Line(f[2], unb64(f[3]), f[4], f[5], unb64(f[6]),
                            Long.parseLong(f[7]), unb64(f[8]), Integer.parseInt(f[9]), f[10].equals("1"),
                            f.length == 12 && f[11].equals("1")));
                }
            }
        } catch (Exception ex) {
            System.err.println("Could not load the digest buffer from " + file + ": " + ex.getMessage());
        }
    }
}
