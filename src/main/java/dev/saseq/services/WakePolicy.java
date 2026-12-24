package dev.saseq.services;

/**
 * Which Discord events wake an agent immediately, which are held, and which are skipped.
 * Pure decisions so the rules can be tested without a Discord connection.
 */
public final class WakePolicy {

    private WakePolicy() {}

    /** DMs, @mentions, replies to the bot, and urgent keywords wake without the channel quiet hold. */
    public static boolean immediateChannelWake(boolean mention, boolean replyToBot, boolean urgent) {
        return mention || replyToBot || urgent;
    }

    /**
     * Ordinary watched-channel messages are held with the existing batched quiet/max timers.
     * Unwatched channels still ignore messages that are not an immediate wake.
     */
    public static boolean holdOrdinaryWatchedMessage(boolean watched, boolean mention,
                                                     boolean replyToBot, boolean urgent) {
        return watched && !immediateChannelWake(mention, replyToBot, urgent);
    }

    /** Unwatched channels still push mentions, replies to the bot, and urgent keywords. */
    public static boolean shouldForwardChannelMessage(boolean watched, boolean mention,
                                                      boolean replyToBot, boolean urgent) {
        return watched || immediateChannelWake(mention, replyToBot, urgent);
    }

    /**
     * True when a watched-channel message waits for the server's digest instead of waking the
     * agent: during the server's quiet hours, or in a digest channel unless it looks addressed to
     * the bot. A mention, a reply to the bot or an urgent keyword ({@code direct}) is never held.
     */
    public static boolean holdForDigest(boolean digestChannel, boolean quietHours, boolean direct, boolean looksAddressed) {
        return !direct && (quietHours || (digestChannel && !looksAddressed));
    }

    /** Member join and leave are kept, but they do not wake an agent by themselves. */
    public static boolean holdMemberEvent(String type) {
        return "member_joined".equals(type) || "member_left".equals(type);
    }

    /** Approve/decline reactions on the bot's own messages still wake at once. */
    public static boolean immediateDirectoryEvent(String type) {
        return "reaction_added".equals(type)
                || "channel_created".equals(type)
                || "channel_renamed".equals(type)
                || "channel_deleted".equals(type)
                || "server_renamed".equals(type);
    }

    /** Wording such as thanks, ok, or an emoji is never a reason to drop a message. */
    public static boolean dropForWording(String content) {
        return false;
    }
}
