package dev.saseq.services;

/**
 * When a held DM batch should go out. A DM starts a short hold so a thought typed as several
 * messages arrives as one wake. With the typing hold on, the hold also waits while the person is
 * still typing, a little after each further message, and a little longer after a picture sent
 * with no words (the caption usually follows), all within a cap counted from the first message.
 * Pure rules, no Discord or clock access, so they can be tested directly.
 */
public final class DmHold {

    /** Discord repeats "is typing" about every 10 seconds; this long without one means they stopped. */
    public static final long TYPING_QUIET_MILLIS = 15_000;
    /** A further message restarts a short wait, so the next part is not cut off by the first timer. */
    public static final long AFTER_MESSAGE_MILLIS = 15_000;
    /** Picking photos shows no typing, so a picture with no words gets its own grace for the caption. */
    public static final long IMAGE_GRACE_MILLIS = 40_000;

    public static final int DEFAULT_CAP_SECONDS = 120;
    public static final int MAX_CAP_SECONDS = 300;

    private DmHold() {
    }

    /**
     * The moment the batch should be sent.
     *
     * @param firstAt       when the first held message arrived
     * @param lastMessageAt when the latest held message arrived
     * @param lastTypingAt  when the sender was last seen typing since the hold began, 0 if never
     * @param lastImageOnly true when the latest held message is files with no words
     * @param coalesceMillis the plain hold from the first message (the behaviour without typing hold)
     * @param capMillis     the longest the hold may last; 0 or less turns the typing hold off
     */
    public static long fireAt(long firstAt, long lastMessageAt, long lastTypingAt, boolean lastImageOnly,
                              long coalesceMillis, long capMillis) {
        long plain = firstAt + Math.max(0, coalesceMillis);
        if (capMillis <= 0) {
            return plain;
        }
        long fire = plain;
        if (lastMessageAt > firstAt) {
            fire = Math.max(fire, lastMessageAt + AFTER_MESSAGE_MILLIS);
        }
        if (lastImageOnly) {
            fire = Math.max(fire, lastMessageAt + IMAGE_GRACE_MILLIS);
        }
        if (lastTypingAt > 0) {
            fire = Math.max(fire, lastTypingAt + TYPING_QUIET_MILLIS);
        }
        return Math.min(fire, firstAt + Math.max(capMillis, coalesceMillis));
    }
}
