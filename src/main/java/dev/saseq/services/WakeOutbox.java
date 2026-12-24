package dev.saseq.services;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Wakes that could not be delivered, kept until the agent's endpoint answers again.
 *
 * A push that still fails after its quick retry is put here instead of being dropped. It is tried
 * again after 30 seconds, then 2, 5, 10 and 15 minutes, and every 15 minutes after that, until it
 * is an hour old; then it is given up. The queue is saved to disk, so a restart of the bot does
 * not lose it. No Discord or network code lives here, so the rules can be tested alone.
 */
public final class WakeOutbox {

    public static final long MAX_AGE_MILLIS = 60L * 60 * 1000;
    public static final int MAX_ITEMS = 500;
    public static final int MAX_BODY_CHARS = 400_000;
    private static final long[] DELAYS = {30_000, 120_000, 300_000, 600_000, 900_000};

    public static final class Item {
        public final String id;
        public final String guildId;
        public final String type;
        public final String label;
        public final String body;
        public final long createdAt;
        public final List<String> inboxIds;
        public final List<String> messageIds;
        int attempts;
        long nextAt;
        boolean inFlight;

        Item(String id, String guildId, String type, String label, String body, long createdAt,
             List<String> inboxIds, List<String> messageIds, int attempts, long nextAt) {
            this.id = id;
            this.guildId = guildId;
            this.type = type;
            this.label = label;
            this.body = body;
            this.createdAt = createdAt;
            this.inboxIds = List.copyOf(inboxIds);
            this.messageIds = List.copyOf(messageIds);
            this.attempts = attempts;
            this.nextAt = nextAt;
        }

        public int attempts() {
            return attempts;
        }

        public long nextAt() {
            return nextAt;
        }
    }

    private final Path file;
    private final Map<String, Item> items = new LinkedHashMap<>();
    private long counter = 1;

    public WakeOutbox(Path file) {
        this.file = file;
        load();
    }

    /** How long to wait before the next try, after this many failed tries from the queue. */
    public static long delayAfter(int attempts) {
        return DELAYS[Math.max(0, Math.min(attempts, DELAYS.length - 1))];
    }

    /** Queues a push for later. Returns false when it cannot be kept (queue full or body too large). */
    public synchronized boolean add(String guildId, String type, String label, String body,
                                    List<String> inboxIds, List<String> messageIds, long now) {
        if (body == null || body.length() > MAX_BODY_CHARS || items.size() >= MAX_ITEMS) {
            return false;
        }
        String id = Long.toString(now, 36) + "-" + (counter++);
        items.put(id, new Item(id, guildId, type, label, body, now, inboxIds, messageIds, 0, now + delayAfter(0)));
        save();
        return true;
    }

    /** Items whose next try is due and that are not being sent right now, oldest first, marked as in flight. */
    public synchronized List<Item> takeDue(long now, int perGuild) {
        List<Item> due = new ArrayList<>();
        Map<String, Integer> taken = new LinkedHashMap<>();
        for (Item i : items.values()) {
            if (i.inFlight || i.nextAt > now) {
                continue;
            }
            int n = taken.merge(i.guildId, 1, Integer::sum);
            if (n > perGuild) {
                continue;
            }
            i.inFlight = true;
            due.add(i);
        }
        return due;
    }

    /** True when this item has waited longer than it may; it should be given up, not sent. */
    public static boolean expired(Item item, long now) {
        return now - item.createdAt > MAX_AGE_MILLIS;
    }

    public synchronized void delivered(Item item) {
        items.remove(item.id);
        save();
    }

    public synchronized void dropped(Item item) {
        items.remove(item.id);
        save();
    }

    /** A try from the queue failed: wait longer before the next one. */
    public synchronized void failed(Item item, long now) {
        item.inFlight = false;
        item.attempts++;
        item.nextAt = now + delayAfter(item.attempts);
        save();
    }

    public synchronized int size() {
        return items.size();
    }

    /** True when a queued push already carries this message, so it must not be pushed a second time. */
    public synchronized boolean carries(String messageId) {
        for (Item i : items.values()) {
            if (i.messageIds.contains(messageId) || i.inboxIds.contains(messageId)) {
                return true;
            }
        }
        return false;
    }

    public synchronized int size(String guildId) {
        int n = 0;
        for (Item i : items.values()) {
            if (i.guildId.equals(guildId)) {
                n++;
            }
        }
        return n;
    }

    /** The body with how late it is, for a delivery from the queue. */
    public static String lateBody(String body, long delayedSeconds) {
        String b = body.stripTrailing();
        if (!b.endsWith("}")) {
            return body;
        }
        return b.substring(0, b.length() - 1) + ",\"delayedSeconds\":" + delayedSeconds + "}";
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String unb64(String s) {
        return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }

    private void save() {
        if (file == null) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>();
            for (Item i : items.values()) {
                lines.add(String.join("\t", i.id, i.guildId, i.type, b64(i.label), b64(i.body), String.valueOf(i.createdAt),
                        String.valueOf(i.attempts), String.valueOf(i.nextAt),
                        String.join(",", i.inboxIds), String.join(",", i.messageIds)));
            }
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save the wake queue to " + file + ": " + ex.getMessage());
        }
    }

    private static List<String> ids(String csv) {
        List<String> out = new ArrayList<>();
        for (String s : csv.split(",")) {
            if (!s.isBlank()) {
                out.add(s.trim());
            }
        }
        return out;
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] f = line.split("\t", -1);
                if (f.length < 10) {
                    continue;
                }
                // After a restart everything is due at once: the endpoint may well be back.
                Item item = new Item(f[0], f[1], f[2], unb64(f[3]), unb64(f[4]), Long.parseLong(f[5]),
                        ids(f[8]), ids(f[9]), Integer.parseInt(f[6]), 0);
                items.put(item.id, item);
            }
        } catch (Exception ex) {
            System.err.println("Could not load the wake queue from " + file + ": " + ex.getMessage());
        }
    }
}
