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
 * What the bot knows about each DM conversation that the message text alone does not say: when
 * the person last wrote, when the bot last wrote, whether the bot's last message was a reply or
 * something it started (or a question), and how many times the bot has reached out to the
 * person unprompted. Several agents share one bot, so this is the one place that sees every
 * contact with a person whoever sent it.
 *
 * <p>A DM from the bot is a <b>reply</b> when the person wrote in the last hour, or when their
 * latest message is still unanswered and under a day old. Anything else is the bot reaching
 * out. Reaching out counts as a <b>contact</b> unless the sender marks it as not counting;
 * messages sent to one person within two minutes of each other are one contact.
 *
 * <p>Kept in memory and saved to a small file. No Discord access, so the rules are tested directly.
 */
public final class ContactLedger {

    public static final long LIVE_MILLIS = 60 * 60_000L;
    public static final long UNANSWERED_MILLIS = 24 * 60 * 60_000L;
    public static final long BURST_MILLIS = 2 * 60_000L;
    /** After the bot asks something or reaches out, a short answer within this long is never held. */
    public static final long PROMPT_MILLIS = 12 * 60 * 60_000L;
    private static final long KEEP_MILLIS = 8 * 24 * 60 * 60_000L;

    /** One counted contact. */
    public record Contact(long at, String owner) {}

    private static final class State {
        long lastInAt;
        long lastOutAt;
        boolean lastOutPrompt;
        long lastPromptAt;
        final List<Contact> contacts = new ArrayList<>();
    }

    private final Path file;
    private final Map<String, State> byUser = new HashMap<>();

    public ContactLedger(Path file) {
        this.file = file;
        load();
    }

    private State state(String userId) {
        return byUser.computeIfAbsent(userId, id -> new State());
    }

    /** The person sent the bot a DM. */
    public synchronized void noteIncoming(String userId, long at) {
        State s = state(userId);
        if (at > s.lastInAt) {
            s.lastInAt = at;
            save();
        }
    }

    /** True when a DM sent to this person now would be answering them, not reaching out. */
    public synchronized boolean isReply(String userId, long now) {
        State s = byUser.get(userId);
        if (s == null || s.lastInAt == 0) {
            return false;
        }
        long since = now - s.lastInAt;
        return since <= LIVE_MILLIS || (s.lastInAt > s.lastOutAt && since <= UNANSWERED_MILLIS);
    }

    /**
     * The bot sent this person a DM. {@code reply} is what {@link #isReply} said just before it
     * went out; {@code asks} is true when the message asks something (a question mark, buttons).
     */
    public synchronized void noteOutgoing(String userId, long at, boolean reply, boolean asks) {
        State s = state(userId);
        boolean prompt = !reply || asks;
        s.lastOutAt = Math.max(s.lastOutAt, at);
        s.lastOutPrompt = prompt;
        if (prompt) {
            s.lastPromptAt = Math.max(s.lastPromptAt, at);
        }
        save();
    }

    /**
     * Counts one unprompted contact with this person, unless one was counted in the last two
     * minutes (a message sent in parts, or text followed by a file, is one contact).
     * Returns true when it was counted as a new contact.
     */
    public synchronized boolean countContact(String userId, long at, String owner) {
        State s = state(userId);
        if (!s.contacts.isEmpty() && at - s.contacts.get(s.contacts.size() - 1).at() < BURST_MILLIS) {
            return false;
        }
        s.contacts.add(new Contact(at, owner == null ? "" : owner.trim()));
        s.contacts.removeIf(c -> at - c.at() > KEEP_MILLIS);
        save();
        return true;
    }

    /** Contacts with this person at or after {@code since}, oldest first. */
    public synchronized List<Contact> contactsSince(String userId, long since) {
        State s = byUser.get(userId);
        List<Contact> out = new ArrayList<>();
        if (s != null) {
            for (Contact c : s.contacts) {
                if (c.at() >= since) {
                    out.add(c);
                }
            }
        }
        return out;
    }

    public synchronized int countSince(String userId, long since) {
        return contactsSince(userId, since).size();
    }

    /**
     * True when a closing "thanks" or "ok" from this person can wait for the next wake: the bot's
     * last message to them was a plain reply, and the bot has not asked them anything or reached
     * out to them in the last twelve hours, so the short message cannot be an answer.
     */
    public synchronized boolean thanksMayHold(String userId, long now) {
        State s = byUser.get(userId);
        if (s == null || s.lastOutAt == 0 || s.lastOutPrompt) {
            return false;
        }
        return s.lastPromptAt == 0 || now - s.lastPromptAt > PROMPT_MILLIS;
    }

    /** {last DM from the person, last DM from the bot}, 0 when unknown. */
    public synchronized long[] lastTimes(String userId) {
        State s = byUser.get(userId);
        return s == null ? new long[] {0, 0} : new long[] {s.lastInAt, s.lastOutAt};
    }

    // ---- persistence: "U" userId lastIn lastOut prompt lastPrompt  /  "C" userId at owner(base64) ----

    private void save() {
        if (file == null) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>();
            for (Map.Entry<String, State> e : byUser.entrySet()) {
                State s = e.getValue();
                lines.add(String.join("\t", "U", e.getKey(), String.valueOf(s.lastInAt), String.valueOf(s.lastOutAt),
                        s.lastOutPrompt ? "1" : "0", String.valueOf(s.lastPromptAt)));
                for (Contact c : s.contacts) {
                    lines.add(String.join("\t", "C", e.getKey(), String.valueOf(c.at()),
                            Base64.getEncoder().encodeToString(c.owner().getBytes(StandardCharsets.UTF_8))));
                }
            }
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save DM contacts to " + file + ": " + ex.getMessage());
        }
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] f = line.split("\t", -1);
                if (f.length >= 6 && f[0].equals("U")) {
                    State s = state(f[1]);
                    s.lastInAt = Long.parseLong(f[2]);
                    s.lastOutAt = Long.parseLong(f[3]);
                    s.lastOutPrompt = "1".equals(f[4]);
                    s.lastPromptAt = Long.parseLong(f[5]);
                } else if (f.length >= 4 && f[0].equals("C")) {
                    state(f[1]).contacts.add(new Contact(Long.parseLong(f[2]),
                            new String(Base64.getDecoder().decode(f[3]), StandardCharsets.UTF_8)));
                }
            }
        } catch (Exception ex) {
            System.err.println("Could not load DM contacts from " + file + ": " + ex.getMessage());
        }
    }
}
