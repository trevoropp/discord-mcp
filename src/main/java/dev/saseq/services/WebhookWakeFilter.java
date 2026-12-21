package dev.saseq.services;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Low-risk rules for skipping agent wakes that cannot need a decision.
 *
 * Safe to skip:
 * <ul>
 * <li>A second Discord delivery of an original message that is already queued, in flight,
 * or was accepted by the agent webhook (HTTP 2xx).</li>
 * <li>A {@code message_edited} update whose text and attachments are exactly the same as the
 * last version this process forwarded, which is what Discord sends for embed unfurls and pins.</li>
 * <li>Directory events {@code member_joined} and {@code member_left}.</li>
 * </ul>
 *
 * Not skipped, because dropping them could hide real work:
 * <ul>
 * <li>{@code reaction_added} on the bot's own messages: those wakes carry an approve/decline
 * decision from an approver.</li>
 * <li>Any edit whose previous text or attachments are unknown, or that actually changed.</li>
 * <li>Short replies, thanks, "ok", and emoji-only channel messages.</li>
 * <li>DMs, watched-channel messages, @mentions, and urgent keywords.</li>
 * </ul>
 */
public final class WebhookWakeFilter {

    static final int MAX_TRACKED = 10_000;
    private static final String HEADER = "# discord-mcp delivered message ids v1";

    /** Last forwarded text and attachment URLs for one message. */
    public record Snapshot(String content, List<String> attachments) {
        public Snapshot {
            content = content == null ? "" : content;
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
        }
    }

    private final Path deliveredFile;
    /** Insertion-ordered so the oldest handled IDs can be dropped first. */
    private final LinkedHashMap<String, Boolean> delivered = new LinkedHashMap<>();
    /** Original messages already accepted for a webhook push in this process. */
    private final Set<String> claimed = ConcurrentHashMap.newKeySet();
    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();

    public WebhookWakeFilter(Path deliveredFile) {
        this.deliveredFile = deliveredFile;
        load();
    }

    /** {@code member_joined} and {@code member_left} never need an agent decision. */
    public static boolean suppressDirectoryEvent(String type) {
        return "member_joined".equals(type) || "member_left".equals(type);
    }

    /**
     * Claims an original message for forwarding. Returns false when this process already
     * queued, sent, or successfully delivered that message ID, so a duplicate Discord
     * delivery does not wake the agent again.
     */
    public boolean claimOriginal(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            return true;
        }
        synchronized (delivered) {
            if (delivered.containsKey(messageId)) {
                return false;
            }
        }
        return claimed.add(messageId);
    }

    public boolean isHandled(String messageId) {
        if (messageId == null) {
            return false;
        }
        synchronized (delivered) {
            return delivered.containsKey(messageId);
        }
    }

    /** Records a 2xx webhook delivery so a later duplicate of the same IDs is ignored. */
    public void markHandled(Collection<String> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return;
        }
        synchronized (delivered) {
            for (String id : messageIds) {
                if (id == null || id.isBlank()) {
                    continue;
                }
                claimed.remove(id);
                delivered.remove(id);
                delivered.put(id, Boolean.TRUE);
            }
            trimDelivered();
        }
        save();
    }

    /**
     * Forgets a claim after the webhook failed for good, so a later Discord redelivery can
     * try again. Also drops the snapshot: without a successful delivery we cannot treat a
     * later edit as a no-op.
     */
    public void releaseFailed(Collection<String> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return;
        }
        for (String id : messageIds) {
            if (id == null || id.isBlank() || isHandled(id)) {
                continue;
            }
            claimed.remove(id);
            snapshots.remove(id);
        }
    }

    public void remember(String messageId, String content, List<String> attachments) {
        if (messageId == null || messageId.isBlank()) {
            return;
        }
        snapshots.put(messageId, new Snapshot(content, attachments));
        if (snapshots.size() > MAX_TRACKED) {
            Iterator<String> it = snapshots.keySet().iterator();
            while (snapshots.size() > MAX_TRACKED && it.hasNext()) {
                String key = it.next();
                if (!messageId.equals(key)) {
                    it.remove();
                }
            }
        }
    }

    public Snapshot snapshot(String messageId) {
        return messageId == null ? null : snapshots.get(messageId);
    }

    /** Drops the remembered version so a later edit cannot be treated as a no-op. */
    public void forgetSnapshot(String messageId) {
        if (messageId != null) {
            snapshots.remove(messageId);
        }
    }

    /**
     * True only when a previous version is known and the new text and attachments are
     * exactly the same. Unknown previous state returns false so the edit is still pushed.
     * A fallback snapshot (for example the DM inbox copy) is used when this process has
     * no forwarded snapshot, such as after a restart.
     */
    public boolean isNoOpEdit(String messageId, String newContent, List<String> newAttachments,
                              Snapshot fallbackPrevious) {
        Snapshot previous = snapshot(messageId);
        if (previous == null) {
            previous = fallbackPrevious;
        }
        if (previous == null) {
            return false;
        }
        Snapshot next = new Snapshot(newContent, newAttachments);
        return previous.content().equals(next.content())
                && previous.attachments().equals(next.attachments());
    }

    private void trimDelivered() {
        while (delivered.size() > MAX_TRACKED) {
            Iterator<String> it = delivered.keySet().iterator();
            if (!it.hasNext()) {
                break;
            }
            it.next();
            it.remove();
        }
    }

    private void load() {
        if (deliveredFile == null || !Files.exists(deliveredFile)) {
            return;
        }
        try {
            synchronized (delivered) {
                for (String line : Files.readAllLines(deliveredFile, StandardCharsets.UTF_8)) {
                    if (line.isBlank() || line.startsWith("#")) {
                        continue;
                    }
                    delivered.put(line.trim(), Boolean.TRUE);
                }
                trimDelivered();
            }
        } catch (Exception ex) {
            System.err.println("Could not load delivered message IDs from " + deliveredFile + ": " + ex.getMessage());
        }
    }

    private void save() {
        if (deliveredFile == null) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>();
            lines.add(HEADER);
            synchronized (delivered) {
                lines.addAll(delivered.keySet());
            }
            Path parent = deliveredFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = deliveredFile.resolveSibling(deliveredFile.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, deliveredFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save delivered message IDs to " + deliveredFile + ": " + ex.getMessage());
        }
    }
}
