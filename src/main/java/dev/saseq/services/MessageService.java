package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.NewsChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.utils.FileUpload;
import net.dv8tion.jda.api.utils.TimeUtil;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

@Service
public class MessageService {

    private final JDA jda;
    private final CompactFormatter compact;
    private final AttachmentFetcher attachments;
    private final DmInboxService dmInbox;

    /** on = read tools default to the slim format (file names, shortened older bot posts). */
    @Value("${READ_SLIM:off}")
    private String readSlimSetting;

    /** Size limit of one read result in characters; 0 turns the limit off. */
    @Value("${READ_MAX_CHARS:60000}")
    private String readMaxCharsSetting;

    private boolean slimWanted(String slim) {
        if (isProvided(slim)) {
            return "true".equalsIgnoreCase(slim.trim());
        }
        return readSlimSetting != null && readSlimSetting.trim().equalsIgnoreCase("on");
    }

    private int charLimit(String maxChars) {
        String raw = isProvided(maxChars) ? maxChars : readMaxCharsSetting;
        try {
            int n = Integer.parseInt(raw.trim());
            return n <= 0 ? 0 : Math.max(2000, Math.min(400_000, n));
        } catch (Exception ex) {
            return 60_000;
        }
    }

    private final ChannelFinder channelFinder;

    public MessageService(JDA jda, CompactFormatter compact, AttachmentFetcher attachments, DmInboxService dmInbox,
                          ChannelFinder channelFinder) {
        this.jda = jda;
        this.compact = compact;
        this.attachments = attachments;
        this.dmInbox = dmInbox;
        this.channelFinder = channelFinder;
    }

    /** Any server channel that holds messages, or null. See {@link ChannelFinder}. */
    private MessageChannel getMessageChannelById(String channelId) {
        return channelFinder.find(channelId);
    }

    /**
     * Sends a message to a specified Discord channel.
     *
     * @param channelId The ID of the channel where the message will be sent.
     * @param message   The content of the message to be sent.
     * @return A confirmation message with a link to the sent message.
     */
    @Tool(name = "send_message", description = "Send a message to a specific channel, optionally with file attachments. Give attachmentUrls as comma-separated http(s) URLs (Discord CDN links, Google Drive share links, any public file); the bot downloads each and attaches it, so images preview inline. Up to 10 files, 8 MB each. A Discord message link (for example one returned by store_file) also works and attaches that message's files; unlike a plain Discord file URL it does not expire. To attach a file from your own workspace, send it to the bot first with: curl -sT ./file.png <bot address>/files/file.png (the bot address is this MCP endpoint without /mcp), then pass the upload:... value it answers with. Give replyToMessageId to answer a specific message the way a person uses Reply, so it is clear what you are answering. To tag someone, write @ and their name as it shows in that server (@Madi Zubatch), a role (@Full Access) or a channel (#shift-swap): the bot turns it into a real tag when exactly one person or role has that name; <@userId> also works. silent=true delivers without a phone notification, for late-night or low-priority posts. If a message only needs acknowledging, use add_reaction instead of sending a reply. A message over Discord's 2,000 character limit is sent as several messages, split at line breaks, so one call is enough for a long list.", resultConverter = RawTextResult.class)
    public String sendMessage(@ToolParam(description = "Discord channel ID") String channelId,
                              @ToolParam(description = "Message content (may be empty when attachments are given)", required = false) String message,
                              @ToolParam(description = "Comma-separated file sources: URLs, Discord message links, or upload:... references", required = false) String attachmentUrls,
                              @ToolParam(description = "ID of a message in this channel to reply to", required = false) String replyToMessageId,
                              @ToolParam(description = "true = no push notification for this message", required = false) String silent) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        List<FileUpload> files = attachments.fetch(attachmentUrls);
        if ((message == null || message.isBlank()) && files.isEmpty()) {
            throw new IllegalArgumentException("message cannot be empty unless attachmentUrls is given");
        }

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw channelFinder.notFound(channelId);
        }
        message = resolveMentions(channel, message);
        // A post over Discord's limit goes out as several messages, split at line breaks; the first carries the files.
        List<String> parts = message == null || message.isBlank() ? List.of() : MessageSplitter.split(message);
        if (parts.size() > MessageSplitter.MAX_PARTS) {
            throw new IllegalArgumentException("The message is " + message.length() + " characters, more than "
                    + MessageSplitter.MAX_PARTS + " Discord messages; shorten it or send it as a file");
        }
        Message sentMessage = null;
        for (int i = 0; i < Math.max(1, parts.size()); i++) {
            String text = parts.isEmpty() ? null : parts.get(i);
            net.dv8tion.jda.api.requests.restaction.MessageCreateAction action;
            if (i > 0 || files.isEmpty()) {
                action = channel.sendMessage(text);
            } else if (text == null) {
                action = channel.sendFiles(files);
            } else {
                action = channel.sendMessage(text).addFiles(files);
            }
            if (i == 0 && isProvided(replyToMessageId)) {
                action = action.setMessageReference(replyToMessageId.trim()).failOnInvalidReply(false);
            }
            if ("true".equalsIgnoreCase(silent)) {
                action = action.setSuppressedNotifications(true);
            }
            Message sent = action.complete();
            if (sentMessage == null) {
                sentMessage = sent;
            }
        }
        return "Message sent successfully" + (parts.size() > 1 ? " as " + parts.size() + " messages (it was over 2,000 characters)" : "")
                + (files.isEmpty() ? "" : " with " + files.size() + " attachment(s)")
                + ". Message link: " + sentMessage.getJumpUrl();
    }

    /**
     * Edits an existing message in a specified Discord channel.
     *
     * @param channelId  The ID of the channel containing the message.
     * @param messageId  The ID of the message to be edited.
     * @param newMessage The new content for the message.
     * @return A confirmation message with a link to the edited message.
     */
    @Tool(name = "edit_message", description = "Edit a message from a specific channel", resultConverter = RawTextResult.class)
    public String editMessage(@ToolParam(description = "Discord channel ID") String channelId,
                              @ToolParam(description = "Specific message ID") String messageId,
                              @ToolParam(description = "New message content") String newMessage) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }
        if (newMessage == null || newMessage.isEmpty()) {
            throw new IllegalArgumentException("newMessage cannot be null");
        }
        MessageSplitter.requireFits(newMessage, "An edited message");

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw channelFinder.notFound(channelId);
        }
        Message messageById = channel.retrieveMessageById(messageId).complete();
        if (messageById == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }
        Message editedMessage = messageById.editMessage(resolveMentions(channel, newMessage)).complete();
        return "Message edited successfully. Message link: " + editedMessage.getJumpUrl();
    }

    /**
     * Deletes a message from a specified Discord channel.
     *
     * @param channelId The ID of the channel containing the message.
     * @param messageId The ID of the message to be deleted.
     * @return A confirmation message indicating the message was deleted successfully.
     */
    @Tool(name = "delete_message", description = "Delete a message from a specific channel", resultConverter = RawTextResult.class)
    public String deleteMessage(@ToolParam(description = "Discord channel ID") String channelId,
                                @ToolParam(description = "Specific message ID") String messageId) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw channelFinder.notFound(channelId);
        }
        Message messageById = channel.retrieveMessageById(messageId).complete();
        if (messageById == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }
        messageById.delete().queue();
        return "Message deleted successfully";
    }

    /**
     * Reads message history from a specified Discord channel.
     *
     * @param channelId The ID of the channel from which to read messages.
     * @param count     Optional number of messages to retrieve (default is 100, max is 100).
     * @param before    Optional message ID to fetch messages before this message.
     * @param after     Optional message ID to fetch messages after this message.
     * @param around    Optional message ID to fetch messages around this message.
     * @return A formatted string containing the retrieved messages.
     */
    @Tool(name = "read_messages", description = "Read message history from a specific channel, oldest first. Default output is compact: one line per message with local time, the sender's name (server nickname when set), the text with mentions resolved, and attachment names; the oldest and newest message IDs are given once at the end for paging. Pass verbose=true to get per-message IDs, user IDs, usernames and mention details. Use count to limit how many messages come back, and before/after/around (message IDs) or since/until (dates) to narrow the range.", resultConverter = RawTextResult.class)
    public String readMessages(@ToolParam(description = "Discord channel ID") String channelId,
                               @ToolParam(description = "Number of messages to retrieve, 1-100 (default 25)", required = false) String count,
                               @ToolParam(description = "Message ID to fetch messages before this message", required = false) String before,
                               @ToolParam(description = "Message ID to fetch messages after this message", required = false) String after,
                               @ToolParam(description = "Message ID to fetch messages around this message", required = false) String around,
                               @ToolParam(description = "Same as count; accepted for convenience", required = false) String limit,
                               @ToolParam(description = "Only messages sent at or after this time. ISO date or date-time, e.g. 2026-10-07 or 2026-10-07T08:00:00-10:00 (a bare date means 00:00 UTC). Returns the oldest matching messages first.", required = false) String since,
                               @ToolParam(description = "Only messages sent before this time. Same format as since.", required = false) String until,
                               @ToolParam(description = "true = full detail per message (IDs, user IDs, usernames, mention legend). Default false = compact one-line format.", required = false) String verbose,
                               @ToolParam(description = "true = slim format: files shown by name with the message ID instead of long links (open one with view_attachment), and the bot's own older posts shortened. false = everything.", required = false) String slim,
                               @ToolParam(description = "Size limit of the reply in characters; older messages are left off past it and the reply says how to get them. 0 = no limit.", required = false) String maxChars) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        int max = parseMessageLimit(isProvided(count) ? count : limit);
        validateCursorParameters(before, after, around);
        Instant sinceTime = parseTime(since, "since");
        Instant untilTime = parseTime(until, "until");
        if ((sinceTime != null || untilTime != null) && (isProvided(before) || isProvided(after) || isProvided(around))) {
            throw new IllegalArgumentException("since/until cannot be combined with before/after/around");
        }
        if (sinceTime != null && untilTime != null && !sinceTime.isBefore(untilTime)) {
            throw new IllegalArgumentException("since must be earlier than until");
        }

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw channelFinder.notFound(channelId);
        }
        List<Message> messages;
        if (isProvided(before)) {
            messages = channel.getHistoryBefore(before, max).complete().getRetrievedHistory();
        } else if (isProvided(after)) {
            messages = channel.getHistoryAfter(after, max).complete().getRetrievedHistory();
        } else if (isProvided(around)) {
            messages = channel.getHistoryAround(around, max).complete().getRetrievedHistory();
        } else if (sinceTime != null) {
            String cursor = Long.toUnsignedString(TimeUtil.getDiscordTimestamp(sinceTime.toEpochMilli()));
            messages = new ArrayList<>(channel.getHistoryAfter(cursor, max).complete().getRetrievedHistory());
            if (untilTime != null) {
                messages.removeIf(m -> !m.getTimeCreated().toInstant().isBefore(untilTime));
            }
        } else if (untilTime != null) {
            String cursor = Long.toUnsignedString(TimeUtil.getDiscordTimestamp(untilTime.toEpochMilli()));
            messages = channel.getHistoryBefore(cursor, max).complete().getRetrievedHistory();
        } else {
            messages = channel.getHistory().retrievePast(max).complete();
        }
        int limitChars = charLimit(maxChars);
        if (!"true".equalsIgnoreCase(verbose)) {
            return compact.page(messages, slimWanted(slim), limitChars, jda.getSelfUser().getIdLong());
        }
        List<String> formatedMessages = formatMessages(messages);
        if (limitChars > 0) {
            // Keep whole messages from the start of the list until the limit, and say what was left off.
            List<String> kept = new ArrayList<>();
            int size = 0;
            for (String line : formatedMessages) {
                if (!kept.isEmpty() && size + line.length() > limitChars) {
                    break;
                }
                kept.add(line);
                size += line.length() + 1;
            }
            if (kept.size() < formatedMessages.size()) {
                return "**Retrieved " + messages.size() + " messages, showing " + kept.size() + ":** \n" + String.join("\n", kept)
                        + "\n(" + (formatedMessages.size() - kept.size()) + " message(s) left off to stay under " + limitChars
                        + " characters: ask for fewer with count, or page with before/after)";
            }
        }
        return "**Retrieved " + messages.size() + " messages:** \n" + String.join("\n", formatedMessages);
    }

    @Tool(name = "create_thread", description = "Start a thread, the way a person does to keep one topic out of the main channel. Give channelId and a short name. With messageId the thread hangs off that message (for example one issue report); without it a standalone thread is created in the channel. Optionally post a first message in it. Returns the thread's ID: use it as the channelId to post or read in the thread. Messages in the thread reach the agent the same way as the channel's do.", resultConverter = RawTextResult.class)
    public String createThread(@ToolParam(description = "Channel ID") String channelId,
                               @ToolParam(description = "Thread name, up to 100 characters") String name,
                               @ToolParam(description = "Message to start the thread from", required = false) String messageId,
                               @ToolParam(description = "First message to post in the thread", required = false) String message) {
        if (!isProvided(channelId)) {
            throw new IllegalArgumentException("channelId cannot be empty");
        }
        if (!isProvided(name)) {
            throw new IllegalArgumentException("name cannot be empty");
        }
        String title = name.trim().length() > 100 ? name.trim().substring(0, 100) : name.trim();
        ThreadChannel thread;
        if (isProvided(messageId)) {
            MessageChannel channel = getMessageChannelById(channelId.trim());
            if (channel == null) {
                throw channelFinder.notFound(channelId);
            }
            thread = channel.retrieveMessageById(messageId.trim()).complete().createThreadChannel(title).complete();
        } else {
            TextChannel text = jda.getTextChannelById(channelId.trim());
            if (text == null) {
                throw new IllegalArgumentException("A standalone thread needs a text channel; give messageId to start one from a message");
            }
            thread = text.createThreadChannel(title).complete();
        }
        if (isProvided(message)) {
            thread.sendMessage(resolveMentions(thread, message)).complete();
        }
        return "Thread \"" + thread.getName() + "\" created. Thread ID (use as channelId): " + thread.getId();
    }

    @Tool(name = "pin_message", description = "Pin a message so it stays at the top of the channel's pinned list, for things people need to find again (a schedule, a procedure, a phone number). Pass unpin=true to remove a pin.", resultConverter = RawTextResult.class)
    public String pinMessage(@ToolParam(description = "Channel ID") String channelId,
                             @ToolParam(description = "Message ID") String messageId,
                             @ToolParam(description = "true = unpin instead", required = false) String unpin) {
        if (!isProvided(channelId) || !isProvided(messageId)) {
            throw new IllegalArgumentException("channelId and messageId are required");
        }
        MessageChannel channel = getMessageChannelById(channelId.trim());
        if (channel == null) {
            throw channelFinder.notFound(channelId);
        }
        if ("true".equalsIgnoreCase(unpin)) {
            channel.unpinMessageById(messageId.trim()).complete();
            return "Message unpinned.";
        }
        channel.pinMessageById(messageId.trim()).complete();
        return "Message pinned.";
    }

    /**
     * One call that returns everything new across many channels, so a periodic sweep is a single
     * request instead of one read_messages call per channel.
     */
    @Tool(name = "get_updates_since", description = "Return all new messages across channels since a point in time, grouped by server and channel, oldest first. Use this for a periodic sweep instead of calling read_messages on each channel. Give either sinceMinutes (e.g. 30) or since (ISO date-time). By default covers every text channel the bot can read in every server, including channels created since the last sweep; pass guildId to cover one whole server (preferred over a remembered channel list, which goes stale), or channelIds to narrow it further. Messages from bots are skipped unless includeBots is true. A channel that hits limitPerChannel is marked truncated; use read_messages with after to page it. The reply ends with nextSince: pass that value as since on the next sweep so consecutive sweeps neither overlap nor leave a gap. Output is compact by default (local time, name, text); verbose=true adds IDs, user IDs and mention details.", resultConverter = RawTextResult.class)
    public String getUpdatesSince(@ToolParam(description = "Look back this many minutes (1-10080). Ignored if since is given.", required = false) String sinceMinutes,
                                  @ToolParam(description = "Only messages sent at or after this time. ISO date-time, e.g. 2026-10-07T08:00:00-10:00", required = false) String since,
                                  @ToolParam(description = "Comma-separated channel IDs to check. Omit to check every readable text channel in every server.", required = false) String channelIds,
                                  @ToolParam(description = "Max messages per channel, 1-100 (default 50)", required = false) String limitPerChannel,
                                  @ToolParam(description = "true = include messages posted by bots (default false)", required = false) String includeBots,
                                  @ToolParam(description = "true = full detail per message (IDs, user IDs, usernames, mention legend). Default false = compact one-line format.", required = false) String verbose,
                                  @ToolParam(description = "Only this server: every text channel the bot can read in it. Ignored if channelIds is given.", required = false) String guildId,
                                  @ToolParam(description = "true = slim format: files by name with the message ID instead of long links, and the bot's own posts shortened. false = everything.", required = false) String slim,
                                  @ToolParam(description = "Size limit of the reply in characters; channels that do not fit are listed so you can ask for them next. 0 = no limit.", required = false) String maxChars) {
        boolean slimLines = slimWanted(slim);
        int limitChars = charLimit(maxChars);
        long selfId = jda.getSelfUser().getIdLong();
        List<MessageChannel> deferred = new ArrayList<>();
        Instant sinceTime = parseTime(since, "since");
        boolean full = "true".equalsIgnoreCase(verbose);
        if (sinceTime == null) {
            int minutes = 30;
            if (isProvided(sinceMinutes)) {
                try {
                    minutes = Integer.parseInt(sinceMinutes.trim());
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("sinceMinutes must be a whole number of minutes");
                }
                if (minutes < 1 || minutes > 10080) {
                    throw new IllegalArgumentException("sinceMinutes must be between 1 and 10080 (7 days)");
                }
            }
            sinceTime = Instant.now().minusSeconds(60L * minutes);
        }
        int perChannel = parseMessageLimit(isProvided(limitPerChannel) ? limitPerChannel : "50");
        boolean bots = "true".equalsIgnoreCase(includeBots);
        String cursor = Long.toUnsignedString(TimeUtil.getDiscordTimestamp(sinceTime.toEpochMilli()));

        List<MessageChannel> channels = new ArrayList<>();
        if (isProvided(channelIds)) {
            for (String id : channelIds.split(",")) {
                if (id.isBlank()) {
                    continue;
                }
                MessageChannel c = getMessageChannelById(id.trim());
                if (c == null) {
                    throw new IllegalArgumentException("Channel not found by channelId: " + id.trim());
                }
                channels.add(c);
            }
        } else {
            List<Guild> guilds = jda.getGuilds();
            if (isProvided(guildId)) {
                Guild only = jda.getGuildById(guildId.trim());
                if (only == null) {
                    throw new IllegalArgumentException("Server not found by guildId");
                }
                guilds = List.of(only);
            }
            for (Guild guild : guilds) {
                for (TextChannel c : guild.getTextChannels()) {
                    if (guild.getSelfMember().hasPermission(c, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY)) {
                        channels.add(c);
                    }
                }
            }
        }

        // Taken before any channel is read, so passing it back as `since` next time leaves no gap.
        Instant sweepStart = Instant.now();
        long cursorLong = Long.parseUnsignedLong(cursor);

        StringBuilder out = new StringBuilder();
        int total = 0;
        int channelsWithNews = 0;
        int skipped = 0;
        for (MessageChannel channel : channels) {
            // JDA tracks each channel's latest message ID from the gateway; if nothing has been posted
            // since the cursor there is no need to hit the API at all. 0 means unknown, so read it.
            long latest = channel.getLatestMessageIdLong();
            if (latest != 0 && Long.compareUnsigned(latest, cursorLong) <= 0) {
                skipped++;
                continue;
            }
            if (!deferred.isEmpty()) {
                deferred.add(channel); // already past the size limit: leave the rest for the next call
                continue;
            }
            List<Message> messages;
            try {
                messages = new ArrayList<>(channel.getHistoryAfter(cursor, perChannel).complete().getRetrievedHistory());
            } catch (Exception ex) {
                out.append("\n### ").append(describeChannel(channel)).append("\n  (could not read: ").append(ex.getMessage()).append(")\n");
                continue;
            }
            boolean truncated = messages.size() >= perChannel;
            if (!bots) {
                messages.removeIf(m -> m.getAuthor().isBot());
            }
            if (messages.isEmpty()) {
                if (truncated) {
                    // The page was full of bot posts; human messages may be hiding behind them.
                    out.append("\n### ").append(describeChannel(channel))
                            .append(" (0 shown, truncated: page was all bot messages; use read_messages with after to page)\n");
                }
                continue;
            }
            messages.sort((a, b) -> a.getTimeCreated().compareTo(b.getTimeCreated()));
            String block = full
                    ? String.join("\n", formatMessages(messages))
                    : messages.stream().map(m -> compact.line(m, slimLines, slimLines && m.getAuthor().getIdLong() == selfId))
                            .collect(java.util.stream.Collectors.joining("\n"));
            if (limitChars > 0 && channelsWithNews > 0 && out.length() + block.length() > limitChars) {
                deferred.add(channel);
                continue;
            }
            channelsWithNews++;
            total += messages.size();
            out.append("\n### ").append(describeChannel(channel))
                    .append(" (").append(messages.size()).append(truncated ? ", truncated" : "")
                    .append(full ? "" : "; newest ID " + messages.get(messages.size() - 1).getId()).append(")\n");
            out.append(block).append("\n");
        }
        if (!deferred.isEmpty()) {
            out.append("\nNot shown, to stay under ").append(limitChars).append(" characters: ")
               .append(deferred.stream().map(this::describeChannel).collect(java.util.stream.Collectors.joining(", ")))
               .append(".\nTo read them, call again with the same since and channelIds=")
               .append(deferred.stream().map(MessageChannel::getId).collect(java.util.stream.Collectors.joining(",")))
               .append("\n");
        }
        String footer = "\nnextSince: " + sweepStart + "  (pass this as `since` on the next sweep for a gap-free follow-on"
                + (full ? ")" : "; times " + compact.zone().getId() + ", verbose=true for IDs and usernames)");
        if (total == 0 && out.isEmpty()) {
            return "No new messages since " + sinceTime + " in " + channels.size() + " channel(s)"
                    + (skipped > 0 ? " (" + skipped + " had no activity and were not read)" : "") + "." + footer;
        }
        return "**" + total + " new message(s) in " + channelsWithNews + " of " + channels.size()
                + " channel(s) since " + sinceTime + ":**\n" + out + footer;
    }

    private String describeChannel(MessageChannel channel) {
        String guildName = "";
        if (channel instanceof TextChannel tc) {
            guildName = tc.getGuild().getName() + " / ";
        } else if (channel instanceof ThreadChannel th) {
            guildName = th.getGuild().getName() + " / ";
        } else if (channel instanceof NewsChannel nc) {
            guildName = nc.getGuild().getName() + " / ";
        }
        return guildName + "#" + channel.getName() + " (ID: " + channel.getId() + ")";
    }

    private Instant parseTime(String value, String name) {
        if (!isProvided(value)) {
            return null;
        }
        String v = value.trim();
        try {
            return OffsetDateTime.parse(v).toInstant();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return Instant.parse(v);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return java.time.LocalDateTime.parse(v).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDate.parse(v).atStartOfDay().toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(name + " must be an ISO date or date-time, e.g. 2026-10-07 or 2026-10-07T08:00:00-10:00");
        }
    }

    private int parseMessageLimit(String count) {
        if (count == null || count.isBlank()) {
            return 25;
        }

        int limit;
        try {
            limit = Integer.parseInt(count.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("count must be an integer between 1 and 100");
        }

        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("count must be between 1 and 100");
        }
        return limit;
    }

    private void validateCursorParameters(String before, String after, String around) {
        if (before != null && before.isBlank()) {
            throw new IllegalArgumentException("before cannot be blank");
        }
        if (after != null && after.isBlank()) {
            throw new IllegalArgumentException("after cannot be blank");
        }
        if (around != null && around.isBlank()) {
            throw new IllegalArgumentException("around cannot be blank");
        }

        int providedCursors = (isProvided(before) ? 1 : 0)
                + (isProvided(after) ? 1 : 0)
                + (isProvided(around) ? 1 : 0);
        if (providedCursors > 1) {
            throw new IllegalArgumentException("before, after, and around are mutually exclusive; provide only one");
        }
    }

    private boolean isProvided(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * Adds a reaction (emoji) to a specific message in a Discord channel.
     *
     * @param channelId The ID of the channel containing the message.
     * @param messageId The ID of the message to which the reaction will be added.
     * @param emoji     The emoji to add as a reaction (can be a Unicode character or a custom emoji string).
     * @return A confirmation message with a link to the message that was reacted to.
     */
    @Tool(name = "add_reaction", description = "React to a message with emoji, the way a person does. Any emoji works: the character itself, a common name (thumbsup, eyes, heart, tada, fire, salute, pray, joy), this server's custom emoji by name, or <:name:id>. Several at once: separate them with spaces. Reacting is the cheap way to answer when no written reply is needed, so pick the emoji that says what a person would mean: \uD83D\uDC40 seen and looking into it, \u2705 done or confirmed, \uD83D\uDC4D ok or agreed, \u2764\uFE0F or \uD83D\uDE4F thanks, \uD83C\uDF89 congratulations, \uD83D\uDD25 or \uD83D\uDCAF great work, \uD83E\uDEE1 on it, \u23F3 in progress, \u2753 need more information, \uD83D\uDCDD logged, \uD83D\uDE02 that was funny, \uD83D\uDE22 sorry to hear it. For a server message give channelId and messageId. For a DM give userId and messageId instead of channelId; that also marks the person's DMs as read.", resultConverter = RawTextResult.class)
    public String addReaction(@ToolParam(description = "Discord channel ID (omit when reacting to a DM)", required = false) String channelId,
                              @ToolParam(description = "Discord message ID") String messageId,
                              @ToolParam(description = "One or more emoji separated by spaces: characters, names like thumbsup, custom emoji names, or <:name:id>") String emoji,
                              @ToolParam(description = "For a DM: the user ID of the person whose DM this is", required = false) String userId) {
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }
        boolean dm = !isProvided(channelId);
        if (dm && !isProvided(userId)) {
            throw new IllegalArgumentException("Give channelId for a server message, or userId for a DM");
        }
        if (dm) {
            List<Emoji> reactions = EmojiResolver.parse(emoji, null, jda);
            User user = jda.retrieveUserById(userId.trim()).complete();
            var channel = user.openPrivateChannel().complete();
            for (Emoji reaction : reactions) {
                channel.addReactionById(messageId.trim(), reaction).complete();
            }
            // Reacting to someone's DM means it has been seen and handled.
            dmInbox.markReadFromUser(userId.trim());
            return "Reacted " + shown(reactions) + " to the DM from " + user.getName() + ".";
        }
        MessageChannel channel = getMessageChannelById(channelId.trim());
        if (channel == null) {
            throw channelFinder.notFound(channelId);
        }
        List<Emoji> reactions = EmojiResolver.parse(emoji, guildOf(channel), jda);
        for (Emoji reaction : reactions) {
            channel.addReactionById(messageId.trim(), reaction).complete();
        }
        return "Reacted " + shown(reactions) + " in #" + channel.getName() + ".";
    }

    private static String shown(List<Emoji> emoji) {
        return emoji.stream().map(Emoji::getFormatted).collect(java.util.stream.Collectors.joining(" "));
    }

    private static Guild guildOf(MessageChannel channel) {
        return channel instanceof net.dv8tion.jda.api.entities.channel.middleman.GuildChannel g ? g.getGuild() : null;
    }

    /**
     * Turns {@code @Name}, {@code @Role} and {@code #channel} written as plain text into real
     * Discord mentions, which is what happens when a person types them. A name is matched against
     * server nicknames, display names and usernames (and role names), longest first, and only when
     * exactly one person or role has it; anything already in mention form, and @everyone and
     * @here, are left as written.
     */
    public String resolveMentions(MessageChannel channel, String text) {
        Guild guild = guildOf(channel);
        if (guild == null || text == null || (text.indexOf('@') < 0 && text.indexOf('#') < 0)) {
            return text;
        }
        java.util.Map<String, String> people = new java.util.HashMap<>();
        int longest = 0;
        for (Member m : guild.getMembers()) {
            for (String n : new String[] {m.getNickname(), m.getUser().getGlobalName(), m.getUser().getName()}) {
                if (n == null || n.strip().length() < 3) {
                    continue;
                }
                String key = n.strip().toLowerCase();
                String mention = "<@" + m.getId() + ">";
                String had = people.putIfAbsent(key, mention);
                if (had != null && !had.equals(mention)) {
                    people.put(key, ""); // two people share this name: leave it as text
                }
                longest = Math.max(longest, key.length());
            }
        }
        for (Role r : guild.getRoles()) {
            if (r.isPublicRole() || r.getName().length() < 3) {
                continue;
            }
            String key = r.getName().toLowerCase();
            if (!people.containsKey(key)) {
                people.put(key, "<@&" + r.getId() + ">");
                longest = Math.max(longest, key.length());
            }
        }
        java.util.Map<String, String> channels = new java.util.HashMap<>();
        for (net.dv8tion.jda.api.entities.channel.middleman.GuildChannel c : guild.getChannels()) {
            if (c.getType().isMessage()) {
                channels.putIfAbsent(c.getName().toLowerCase(), "<#" + c.getId() + ">");
            }
        }
        return applyMentions(text, people, longest, channels);
    }

    /** The text with every recognised @name and #channel replaced; names map to "" when ambiguous. */
    static String applyMentions(String text, java.util.Map<String, String> people, int longest,
                                java.util.Map<String, String> channels) {
        StringBuilder out = new StringBuilder();
        String lower = text.toLowerCase();
        int i = 0;
        while (i < text.length()) {
            char ch = text.charAt(i);
            boolean startOk = i == 0 || !(Character.isLetterOrDigit(text.charAt(i - 1)) || text.charAt(i - 1) == '<');
            if (ch == '@' && startOk) {
                String found = null;
                int foundLen = 0;
                for (int len = Math.min(longest, text.length() - i - 1); len >= 3; len--) {
                    int end = i + 1 + len;
                    if (end < text.length() && Character.isLetterOrDigit(text.charAt(end))) {
                        continue; // would cut a word in half
                    }
                    String hit = people.get(lower.substring(i + 1, end));
                    if (hit != null) {
                        found = hit;
                        foundLen = len;
                        break;
                    }
                }
                if (found != null && !found.isEmpty()) {
                    out.append(found);
                    i += 1 + foundLen;
                    continue;
                }
            } else if (ch == '#' && startOk) {
                int end = i + 1;
                while (end < text.length() && (Character.isLetterOrDigit(text.charAt(end)) || text.charAt(end) == '-' || text.charAt(end) == '_')) {
                    end++;
                }
                String hit = end > i + 1 ? channels.get(lower.substring(i + 1, end)) : null;
                if (hit != null) {
                    out.append(hit);
                    i = end;
                    continue;
                }
            }
            out.append(ch);
            i++;
        }
        return out.toString();
    }

    /**
     * Removes a specified reaction (emoji) from a message in a Discord channel.
     *
     * @param channelId The ID of the channel containing the message.
     * @param messageId The ID of the message from which the reaction will be removed.
     * @param emoji     The emoji to remove from the message (can be a Unicode character or a custom emoji string).
     * @return A confirmation message with a link to the message.
     */
    @Tool(name = "remove_reaction", description = "Remove the bot's own reaction from a message. Emoji is given the same way as for add_reaction: the character, a common name, or a custom emoji name.", resultConverter = RawTextResult.class)
    public String removeReaction(@ToolParam(description = "Discord channel ID") String channelId,
                                 @ToolParam(description = "Discord message ID") String messageId,
                                 @ToolParam(description = "Emoji (Unicode or string)") String emoji) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }
        if (emoji == null || emoji.isEmpty()) {
            throw new IllegalArgumentException("emoji cannot be null");
        }

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw channelFinder.notFound(channelId);
        }
        Message message = channel.retrieveMessageById(messageId).complete();
        if (message == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }
        for (Emoji reaction : EmojiResolver.parse(emoji, guildOf(channel), jda)) {
            message.removeReaction(reaction).complete();
        }
        return "Removed reaction successfully. Message link: " + message.getJumpUrl();
    }

    /**
     * Retrieves attachment metadata from a specific message in a Discord channel.
     *
     * @param channelId    The ID of the channel containing the message.
     * @param messageId    The ID of the message to retrieve attachments from.
     * @param attachmentId Optional ID of a specific attachment (if omitted, returns all).
     * @return A formatted string containing attachment metadata.
     */
    @Tool(name = "get_attachment", description = "Get attachment metadata (filename, size, content type, URLs) from a specific message. Returns info only, does not download files.", resultConverter = RawTextResult.class)
    public String getAttachment(@ToolParam(description = "Discord channel ID") String channelId,
                                @ToolParam(description = "Discord message ID") String messageId,
                                @ToolParam(description = "Specific attachment ID (omit to get all attachments)", required = false) String attachmentId) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw channelFinder.notFound(channelId);
        }
        Message message = channel.retrieveMessageById(messageId).complete();
        if (message == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }

        List<Message.Attachment> attachments = message.getAttachments();
        if (attachments.isEmpty()) {
            return "This message has no attachments.";
        }

        if (attachmentId != null && !attachmentId.isEmpty()) {
            Message.Attachment attachment = attachments.stream()
                    .filter(a -> a.getId().equals(attachmentId))
                    .findFirst()
                    .orElse(null);
            if (attachment == null) {
                throw new IllegalArgumentException("Attachment not found by attachmentId");
            }
            return formatAttachmentDetail(attachment);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("**Found ").append(attachments.size()).append(" attachment(s):**\n");
        for (Message.Attachment attachment : attachments) {
            sb.append(formatAttachmentDetail(attachment)).append("\n");
        }
        return sb.toString().trim();
    }

    private String formatAttachmentDetail(Message.Attachment attachment) {
        return String.format(
                "- %s\n  Proxy URL: %s",
                formatAttachmentSummary(attachment),
                attachment.getProxyUrl()
        );
    }

    private String formatAttachmentSummary(Message.Attachment attachment) {
        return String.format(
                "(Attachment ID: %s) `%s` (%s, %s) URL: %s",
                attachment.getId(),
                attachment.getFileName(),
                formatFileSize(attachment.getSize()),
                attachment.getContentType() != null ? attachment.getContentType() : "unknown",
                attachment.getUrl()
        );
    }

    private List<String> formatMessages(List<Message> messages) {
        return messages.stream()
                .map(m -> {
                    User author = m.getAuthor();
                    Guild guild = m.isFromGuild() ? m.getGuild() : null;
                    String timestamp = m.getTimeCreated().toString();
                    String content = m.getContentRaw();
                    String msgId = m.getId();

                    StringBuilder sb = new StringBuilder();
                    sb.append(String.format("- (ID: %s) **[%s]** `%s`: ```%s```", msgId, describeUser(author, guild), timestamp, content));

                    List<String> mentions = new ArrayList<>();
                    for (User u : m.getMentions().getUsers()) {
                        mentions.add("<@" + u.getId() + "> = " + describeUser(u, guild));
                    }
                    for (Role r : m.getMentions().getRoles()) {
                        mentions.add("<@&" + r.getId() + "> = role " + r.getName());
                    }
                    m.getMentions().getChannels().forEach(c -> mentions.add("<#" + c.getId() + "> = channel " + c.getName()));
                    if (m.getMentions().mentionsEveryone()) {
                        mentions.add("@everyone/@here");
                    }
                    if (!mentions.isEmpty()) {
                        sb.append("\n  Mentions: ").append(String.join("; ", mentions));
                    }

                    List<Message.Attachment> attachments = m.getAttachments();
                    if (!attachments.isEmpty()) {
                        sb.append("\n  Attachments:");
                        for (Message.Attachment attachment : attachments) {
                            sb.append("\n    - ").append(formatAttachmentSummary(attachment));
                        }
                    }

                    return sb.toString();
                }).toList();
    }

    /**
     * "username | user ID: 123 | display name: X | nickname: Y" for a message author or mentioned user.
     */
    private String describeUser(User user, Guild guild) {
        StringBuilder sb = new StringBuilder(user.getName());
        sb.append(" | user ID: ").append(user.getId());
        if (user.getGlobalName() != null) {
            sb.append(" | display name: ").append(user.getGlobalName());
        }
        Member member = guild != null ? guild.getMemberById(user.getId()) : null;
        if (member != null && member.getNickname() != null) {
            sb.append(" | nickname: ").append(member.getNickname());
        }
        if (user.isBot()) {
            sb.append(" | BOT");
        }
        return sb.toString();
    }

    private String formatFileSize(int bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024));
    }
}
