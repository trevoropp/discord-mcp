package dev.saseq.services;

import java.util.Set;

/**
 * The plain-language label every wake carries, so the receiver can decide how much effort a wake
 * deserves before reading anything: {@code urgent}, {@code respond} or {@code fyi}.
 *
 * The label comes from why the message was pushed. A safety keyword is urgent. A DM, an @mention,
 * a reply to the bot, a message that looks addressed to the bot, or any message in a fast channel
 * (attendance, shift swaps, delivery issues: channels where every post needs handling) is
 * {@code respond}. Ordinary talk in a batched, slow or digest channel is {@code fyi}. It is a
 * hint, never a filter: nothing is withheld because of it.
 */
public final class WakeLabels {

    private WakeLabels() {}

    public static final String URGENT_KEYWORD = "urgent_keyword";
    public static final String MENTION = "mention";
    public static final String REPLY_TO_BOT = "reply_to_bot";
    public static final String DM = "dm";
    public static final String LOOKS_ADDRESSED = "looks_addressed";
    public static final String FAST_CHANNEL = "fast_channel";
    public static final String EDIT = "edit";
    public static final String WATCHED_CHANNEL = "watched_channel";
    public static final String ACKNOWLEDGEMENT = "acknowledgement";

    private static final Set<String> FYI_EVENTS = Set.of("approval_resolved", "channel_created", "channel_renamed",
            "channel_deleted", "server_renamed", "channel_digest", "test_ping", "member_joined", "member_left");

    static int rank(String reason) {
        if (reason == null) {
            return -1;
        }
        return switch (reason) {
            case URGENT_KEYWORD -> 6;
            case MENTION, REPLY_TO_BOT -> 5;
            case DM -> 4;
            case LOOKS_ADDRESSED -> 3;
            case FAST_CHANNEL -> 2;
            case EDIT -> 1;
            default -> 0;
        };
    }

    /** The reason that matters more, for a batch that collects several messages. */
    public static String stronger(String a, String b) {
        return rank(b) > rank(a) ? b : a;
    }

    /** Why a channel message is being pushed, strongest reason first. */
    public static String channelReason(boolean urgent, boolean mention, boolean replyToBot, boolean looksAddressed,
                                       boolean fastChannel) {
        if (urgent) {
            return URGENT_KEYWORD;
        }
        if (mention) {
            return MENTION;
        }
        if (replyToBot) {
            return REPLY_TO_BOT;
        }
        if (looksAddressed) {
            return LOOKS_ADDRESSED;
        }
        return fastChannel ? FAST_CHANNEL : WATCHED_CHANNEL;
    }

    /** urgent, respond or fyi. {@code onlyAcknowledgements}: every message in the push is an "ok" or "thanks". */
    public static String attention(String reason, boolean onlyAcknowledgements) {
        if (URGENT_KEYWORD.equals(reason)) {
            return "urgent";
        }
        if (onlyAcknowledgements) {
            return "fyi";
        }
        return rank(reason) >= 2 ? "respond" : "fyi";
    }

    public static boolean addressedToBot(String reason) {
        return MENTION.equals(reason) || REPLY_TO_BOT.equals(reason) || DM.equals(reason) || LOOKS_ADDRESSED.equals(reason);
    }

    /** The label for a non-message event. Unknown types are {@code respond}, the safe side. */
    public static String eventAttention(String type) {
        return type != null && FYI_EVENTS.contains(type) ? "fyi" : "respond";
    }

    /**
     * Which of the earlier messages ride along as context. {@code fromBot} and {@code lengths} are
     * the earlier messages oldest first. The window starts at the bot's own latest post (so the
     * agent sees what it last said and everything since), is never shorter than {@code minKeep}
     * when that many exist, and drops its oldest messages while it is over {@code maxChars}.
     * Returns {start index, 1 if the window reaches back to the bot's last post else 0}.
     */
    public static int[] contextWindow(boolean[] fromBot, int[] lengths, int minKeep, int maxChars) {
        int n = fromBot.length;
        int lastBot = -1;
        for (int i = n - 1; i >= 0; i--) {
            if (fromBot[i]) {
                lastBot = i;
                break;
            }
        }
        int start = lastBot < 0 ? 0 : Math.min(lastBot, Math.max(0, n - minKeep));
        int total = 0;
        for (int i = start; i < n; i++) {
            total += lengths[i];
        }
        while (total > maxChars && start < n - 1) {
            total -= lengths[start];
            start++;
        }
        boolean complete = lastBot >= 0 && start <= lastBot;
        return new int[] {start, complete ? 1 : 0};
    }
}
