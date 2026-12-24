package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/**
 * The switches for how the bot wakes each server's agent: quiet hours, digest times, the
 * server's timezone and how much earlier conversation each wake carries; plus a test ping.
 * Nothing here changes behavior until an option is set.
 */
@Service
public class WakeToolsService {

    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("EEE M/d h:mm a z");

    private final JDA jda;
    private final DmInboxService inbox;

    public WakeToolsService(JDA jda, DmInboxService inbox) {
        this.jda = jda;
        this.inbox = inbox;
    }

    private String guild(String guildId) {
        if (guildId == null || guildId.isBlank()) {
            throw new IllegalArgumentException("guildId cannot be empty");
        }
        String id = guildId.trim();
        if (jda.getGuildById(id) == null) {
            throw new IllegalArgumentException("Server not found by guildId");
        }
        if (!inbox.isRouted(id)) {
            throw new IllegalArgumentException("That server has no agent webhook, so there is nothing to configure");
        }
        return id;
    }

    private static Integer number(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(name + " must be a number");
        }
    }

    private String describe(String guildId) {
        WakeSettings.Options o = inbox.settings().of(guildId);
        Map<String, String> watched = inbox.watchedSnapshot();
        int fast = 0;
        int batched = 0;
        int slow = 0;
        int digest = 0;
        for (Map.Entry<String, String> e : watched.entrySet()) {
            var channel = jda.getGuildChannelById(e.getKey());
            if (channel == null || !channel.getGuild().getId().equals(guildId)) {
                continue;
            }
            switch (e.getValue()) {
                case DmInboxService.MODE_BATCHED -> batched++;
                case DmInboxService.MODE_SLOW -> slow++;
                case DmInboxService.MODE_DIGEST -> digest++;
                default -> fast++;
            }
        }
        long now = System.currentTimeMillis();
        boolean quietNow = inbox.settings().inQuietHours(guildId, now);
        StringBuilder out = new StringBuilder();
        out.append("## ").append(jda.getGuildById(guildId).getName()).append(" (").append(guildId).append(")\n");
        out.append("- timezone: ").append(inbox.settings().zone(guildId).getId()).append(o.timezone.isBlank() ? " (the bot's default)" : "").append("\n");
        out.append("- quiet hours: ").append(o.quietHours.isBlank() ? "off" : o.quietHours + (quietNow ? " (on right now)" : "")).append("\n");
        out.append("- digest times: ").append(o.digestTimes).append(digest == 0 && o.quietHours.isBlank() ? " (not in use: no digest channel and no quiet hours)" : "").append("\n");
        out.append("- context per wake: up to ").append(o.contextMessages).append(" earlier message(s), ").append(o.contextChars).append(" characters\n");
        boolean dmQuietNow = inbox.settings().inDmQuietHours(guildId, now);
        out.append("- DM quiet hours (unprompted DMs from the bot wait until they end): ")
           .append(o.dmQuietHours.isBlank() ? "off" : o.dmQuietHours + (dmQuietNow ? " (on right now)" : "")).append("\n");
        out.append("- DM typing hold: ").append(o.typingHoldSeconds == 0 ? "off" : "a DM wake waits while the person is still typing, up to " + o.typingHoldSeconds + "s").append("\n");
        out.append("- closing thanks in a DM: ").append(o.holdDmThanks ? "held for the next wake" : "wakes like any DM").append("\n");
        out.append("- watched channels: ").append(fast).append(" fast, ").append(batched).append(" batched, ").append(slow).append(" slow, ").append(digest).append(" digest\n");
        int held = inbox.digestHeld(guildId);
        Long due = inbox.digestDueAt(guildId);
        if (held > 0 && due != null) {
            out.append("- waiting for the next digest: ").append(held).append(" message(s), due ")
               .append(ZonedDateTime.ofInstant(Instant.ofEpochMilli(due), inbox.settings().zone(guildId)).format(SHOW)).append("\n");
        }
        int queued = inbox.queuedWakes(guildId);
        if (queued > 0) {
            out.append("- undelivered wakes waiting in the retry queue: ").append(queued).append("\n");
        }
        return out.toString();
    }

    @Tool(name = "get_wake_options", description = "Show how the bot wakes each server's agent: timezone, quiet hours, digest times, how much earlier conversation each wake carries, how many channels are in each watch mode, how many messages are waiting for the next digest, and whether any wakes are waiting in the retry queue. Pass guildId for one server, or nothing for all of them.", resultConverter = RawTextResult.class)
    public String getWakeOptions(@ToolParam(description = "Only this server", required = false) String guildId) {
        StringBuilder out = new StringBuilder();
        if (guildId != null && !guildId.isBlank()) {
            out.append(describe(guild(guildId)));
        } else {
            for (String[] server : inbox.routedServers()) {
                out.append(describe(server[0]));
            }
        }
        out.append("Every wake carries attention (urgent, respond or fyi), a wake number that only goes up (a gap means one was missed), "
                + "and contextComplete (true = recentMessages reaches back to the bot's own last post there).");
        return out.toString();
    }

    @Tool(name = "set_wake_options", description = "Change how the bot wakes one server's agent. Every option is optional; give only what should change. quietHours (for example 22:00-05:00, or off): during these hours ordinary watched-channel messages do not wake the agent; they are held and delivered as one channel_digest wake when quiet hours end. DMs, @mentions, replies to the bot and safety keywords still wake at once. digestTimes (for example 08:00,12:00,16:00,20:00): when the digest goes out for channels set to digest mode with set_channel_watch. timezone (for example Pacific/Honolulu or America/Chicago): the clock quiet hours and digest times are read in. contextMessages (0 to 50, default 20) and contextChars (default 3000): how much earlier conversation rides along in each wake as recentMessages; the bot includes everything since its own last post there, at least 6 messages, within these limits. Set contextMessages=6 for the short context used before, or 0 for none. Three options are about DMs. dmQuietHours (for example 21:00-07:00, or off; off by default): during these hours a DM the bot sends unprompted is held and goes out when they end; replies to someone who just wrote are never held, and urgent=true on the send tools sends at once. typingHoldSeconds (default 120, 45 to 300, or 0 for off): a DM wake waits while the person is still typing so a message sent in parts arrives as one wake; safety keywords are never held. holdDmThanks (true by default): a closing thanks or ok in a DM, when the bot has not asked that person anything or reached out to them in the last 12 hours and no await_reply is open, rides along on the next wake instead of starting one. Returns the server's options after the change.", resultConverter = RawTextResult.class)
    public String setWakeOptions(@ToolParam(description = "Server to change") String guildId,
                                 @ToolParam(description = "Quiet hours as HH:mm-HH:mm in the server's timezone, or off", required = false) String quietHours,
                                 @ToolParam(description = "Digest times, comma-separated HH:mm", required = false) String digestTimes,
                                 @ToolParam(description = "Timezone name, e.g. Pacific/Honolulu", required = false) String timezone,
                                 @ToolParam(description = "Earlier messages per wake, 0-50", required = false) String contextMessages,
                                 @ToolParam(description = "Character limit for that context, 200-20000", required = false) String contextChars,
                                 @ToolParam(description = "Hours unprompted DMs are held, HH:mm-HH:mm in the server's timezone, or off", required = false) String dmQuietHours,
                                 @ToolParam(description = "Longest a DM wake waits for someone still typing, 45-300 seconds, or 0 for off", required = false) String typingHoldSeconds,
                                 @ToolParam(description = "true or false: hold a closing thanks in a DM for the next wake", required = false) String holdDmThanks) {
        String id = guild(guildId);
        if (isBlank(quietHours) && isBlank(digestTimes) && isBlank(timezone) && isBlank(contextMessages) && isBlank(contextChars)
                && isBlank(dmQuietHours) && isBlank(typingHoldSeconds) && isBlank(holdDmThanks)) {
            throw new IllegalArgumentException("Give at least one option to change");
        }
        Boolean thanks = null;
        if (!isBlank(holdDmThanks)) {
            String t = holdDmThanks.trim().toLowerCase();
            if (!t.equals("true") && !t.equals("false")) {
                throw new IllegalArgumentException("holdDmThanks must be true or false");
            }
            thanks = t.equals("true");
        }
        inbox.settings().update(id, isBlank(timezone) ? null : timezone, isBlank(quietHours) ? null : quietHours,
                isBlank(digestTimes) ? null : digestTimes, number(contextMessages, "contextMessages"), number(contextChars, "contextChars"));
        if (!isBlank(dmQuietHours) || !isBlank(typingHoldSeconds) || thanks != null) {
            inbox.settings().updateDm(id, isBlank(dmQuietHours) ? null : dmQuietHours, number(typingHoldSeconds, "typingHoldSeconds"), thanks);
        }
        return "Saved.\n" + describe(id);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    @Tool(name = "test_webhook", description = "Send a test wake to one server's agent and report whether its endpoint accepted it and how long it took. Use it to confirm the connection after a change or when a server has gone quiet. It is a real wake: the agent runs once, sees type test_ping with your note, and has nothing to do.", resultConverter = RawTextResult.class)
    public String testWebhook(@ToolParam(description = "Server whose agent to ping") String guildId,
                              @ToolParam(description = "A line the agent sees with the test", required = false) String note) {
        return inbox.testWebhook(guild(guildId), note);
    }
}
