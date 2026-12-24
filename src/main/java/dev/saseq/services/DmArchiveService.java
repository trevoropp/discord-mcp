package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.message.MessageUpdateEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.TimeUnit;

/**
 * A permanent, searchable record of every DM the bot receives and sends, kept by the bot itself.
 *
 * The inbox is a short work queue (what still needs an agent) and an agent's own memory is
 * private to that agent. This archive is the shared record: any agent connected to the bot can
 * search every DM conversation by person, words and date with {@code search_dms}, so nothing
 * depends on one agent remembering it. Both directions are stored, with no cap, in
 * {@code DM_ARCHIVE_FILE} (default: next to the DM inbox). Recording starts when this service is
 * first deployed; {@code backfill_dm_archive} pulls older conversations in from Discord.
 */
@Service
public class DmArchiveService extends ListenerAdapter {

    private static final String HEADER = "# discord-mcp dm archive v1";

    /** One DM. userId is always the human side of the conversation, whoever sent the message. */
    private record Rec(String messageId, String userId, String username, String displayName, boolean fromBot,
                       OffsetDateTime at, String content, List<String> attachments, boolean edited) {}

    private final JDA jda;
    private final CompactFormatter compact;
    private final Path file;
    /** Keyed by message ID, which Discord assigns in time order, so iteration is chronological. */
    private final ConcurrentSkipListMap<Long, Rec> records = new ConcurrentSkipListMap<>();
    private final Object fileLock = new Object();

    public DmArchiveService(JDA jda,
                            CompactFormatter compact,
                            DmInboxService inbox,
                            @Value("${DM_ARCHIVE_FILE:}") String archiveFilePath,
                            @Value("${INBOX_FILE:}") String inboxFilePath) {
        this.jda = jda;
        this.compact = compact;
        if (archiveFilePath != null && !archiveFilePath.isBlank()) {
            this.file = Path.of(archiveFilePath.trim());
        } else if (inboxFilePath != null && !inboxFilePath.isBlank()) {
            this.file = Path.of(inboxFilePath.trim()).resolveSibling("dm-archive.txt");
        } else {
            this.file = null;
        }
        boolean existed = file != null && Files.exists(file);
        int lines = load();
        if (!existed) {
            // First run: start the archive with the incoming DMs the inbox still holds.
            for (String[] e : inbox.inboxExport()) {
                try {
                    Rec rec = new Rec(e[0], e[1], e[2], e[3], false, OffsetDateTime.parse(e[4]), e[5],
                            e[6].isEmpty() ? List.of() : Arrays.asList(e[6].split("\n")), false);
                    records.put(Long.parseUnsignedLong(rec.messageId()), rec);
                } catch (Exception ex) {
                    // a malformed inbox entry is not worth failing startup over
                }
            }
            rewrite();
        } else if (lines > records.size() * 2 + 100) {
            rewrite(); // edits and backfills append duplicates; fold them away now and then
        }
        jda.addEventListener(this);
        System.out.println("DM archive: " + records.size() + " DM(s) on record"
                + (file == null ? " (memory only: set INBOX_FILE or DM_ARCHIVE_FILE to keep them)" : " in " + file));
    }

    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        if (event.getChannelType() == ChannelType.PRIVATE) {
            record(event.getMessage(), false);
        }
    }

    @Override
    public void onMessageUpdate(MessageUpdateEvent event) {
        if (event.getChannelType() == ChannelType.PRIVATE) {
            record(event.getMessage(), true);
        }
    }

    private void record(Message message, boolean edited) {
        try {
            User author = message.getAuthor();
            boolean fromBot = author.getIdLong() == jda.getSelfUser().getIdLong();
            if (author.isBot() && !fromBot) {
                return;
            }
            if (!fromBot) {
                store(message, author, false, edited, true);
                return;
            }
            PrivateChannel pc = message.getChannel().asPrivateChannel();
            User recipient = pc.getUser();
            if (recipient != null) {
                store(message, recipient, true, edited, true);
            } else {
                pc.retrieveUser().queue(user -> store(message, user, true, edited, true),
                        err -> System.err.println("DM archive: could not resolve the recipient of " + message.getId() + ": " + err.getMessage()));
            }
        } catch (Exception ex) {
            System.err.println("DM archive: failed to record " + message.getId() + ": " + ex.getMessage());
        }
    }

    /** Returns true when the message was not on record before. */
    private boolean store(Message message, User person, boolean fromBot, boolean edited, boolean overwrite) {
        long key = message.getIdLong();
        if (!overwrite && records.containsKey(key)) {
            return false;
        }
        Rec rec = new Rec(message.getId(), person.getId(), person.getName(),
                person.getGlobalName() != null ? person.getGlobalName() : person.getName(),
                fromBot, message.getTimeCreated(), message.getContentDisplay(),
                message.getAttachments().stream().map(Message.Attachment::getFileName).toList(),
                edited || message.isEdited());
        boolean isNew = records.put(key, rec) == null;
        append(rec);
        return isNew;
    }

    // ---- tools ----

    @Tool(name = "search_dms", description = "Search the bot's permanent record of every DM it has received and sent, across all people. This is the shared memory of DM conversations: use it instead of relying on what you remember, and to answer questions like 'what did we tell Nathaniel about his schedule' or 'who mentioned calling out this week'. All filters are optional and combine: query (words that must all appear in the message, any order, case-insensitive), userId (one person's conversation), name (part of their name or username), since/until (ISO date or date-time), direction (in = from the person, out = from the bot). Returns the most recent matches, oldest first, one line each with local time, who said it and the text, then the user IDs of the people shown. For one person's full recent thread read_private_messages is also fine; this tool is for finding things.", resultConverter = RawTextResult.class)
    public String searchDms(@ToolParam(description = "Words that must all appear in the message text", required = false) String query,
                            @ToolParam(description = "Only the conversation with this user ID", required = false) String userId,
                            @ToolParam(description = "Only people whose name or username contains this", required = false) String name,
                            @ToolParam(description = "Only DMs at or after this time, e.g. 2026-12-01 or 2026-12-01T08:00:00-10:00", required = false) String since,
                            @ToolParam(description = "Only DMs before this time, same format", required = false) String until,
                            @ToolParam(description = "in = sent by the person, out = sent by the bot; omit for both", required = false) String direction,
                            @ToolParam(description = "Max results, 1-100 (default 30)", required = false) String limit,
                            @ToolParam(description = "true = add message IDs and do not shorten long messages", required = false) String verbose) {
        List<String> terms = new ArrayList<>();
        if (query != null && !query.isBlank()) {
            for (String t : query.toLowerCase().trim().split("\\s+")) {
                terms.add(t);
            }
        }
        String who = userId == null || userId.isBlank() ? null : userId.trim();
        String nameLike = name == null || name.isBlank() ? null : name.trim().toLowerCase();
        OffsetDateTime from = parseTime(since, "since");
        OffsetDateTime to = parseTime(until, "until");
        Boolean wantBot = null;
        if (direction != null && !direction.isBlank()) {
            String d = direction.trim().toLowerCase();
            if (!d.equals("in") && !d.equals("out")) {
                throw new IllegalArgumentException("direction must be in or out");
            }
            wantBot = d.equals("out");
        }
        int max = 30;
        if (limit != null && !limit.isBlank()) {
            try {
                max = Math.max(1, Math.min(100, Integer.parseInt(limit.trim())));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("limit must be a number");
            }
        }
        boolean full = "true".equalsIgnoreCase(verbose);

        // Newest first so the limit keeps the most recent matches.
        List<Rec> hits = new ArrayList<>();
        int matched = 0;
        for (Rec r : records.descendingMap().values()) {
            if (who != null && !who.equals(r.userId())) {
                continue;
            }
            if (wantBot != null && wantBot != r.fromBot()) {
                continue;
            }
            if (from != null && r.at().isBefore(from)) {
                continue;
            }
            if (to != null && !r.at().isBefore(to)) {
                continue;
            }
            if (nameLike != null && !r.username().toLowerCase().contains(nameLike)
                    && !r.displayName().toLowerCase().contains(nameLike) && !nicknames(r.userId()).contains(nameLike)) {
                continue;
            }
            if (!terms.isEmpty()) {
                String text = r.content().toLowerCase();
                boolean all = true;
                for (String t : terms) {
                    if (!text.contains(t)) {
                        all = false;
                        break;
                    }
                }
                if (!all) {
                    continue;
                }
            }
            matched++;
            if (hits.size() < max) {
                hits.add(r);
            }
        }
        String scope = records.isEmpty() ? "The archive is empty."
                : "Archive: " + records.size() + " DM(s) since " + compact.time(records.firstEntry().getValue().at()) + ".";
        if (hits.isEmpty()) {
            return "No DMs match. " + scope + " Older conversations can be added with backfill_dm_archive.";
        }
        String bot = jda.getSelfUser().getName();
        Map<String, String> people = new LinkedHashMap<>();
        StringBuilder out = new StringBuilder();
        for (int i = hits.size() - 1; i >= 0; i--) {
            Rec r = hits.get(i);
            people.putIfAbsent(r.userId(), r.displayName());
            String text = r.content().isBlank() ? (r.attachments().isEmpty() ? "(no text)" : "(attachment)") : r.content();
            if (!full && text.length() > 300) {
                text = text.substring(0, 300) + "...";
            }
            out.append("- ").append(compact.time(r.at())).append("  ")
               .append(r.fromBot() ? bot + " to " + r.displayName() : r.displayName())
               .append(": ").append(text.replace("\n", "\n    "));
            if (r.edited()) {
                out.append(" (edited)");
            }
            for (String a : r.attachments()) {
                out.append(" [file: ").append(a).append("]");
            }
            if (full) {
                out.append(" (message ").append(r.messageId()).append(")");
            }
            out.append("\n");
        }
        out.append("People: ");
        boolean first = true;
        for (Map.Entry<String, String> p : people.entrySet()) {
            out.append(first ? "" : "; ").append(p.getValue()).append(" = ").append(p.getKey());
            first = false;
        }
        out.append("\n(").append(hits.size()).append(" shown of ").append(matched).append(" match(es), times ")
           .append(compact.zone().getId()).append(". ").append(scope).append(")");
        return out.toString();
    }

    /**
     * One person's DM conversation as ready-to-show lines, oldest first, each paired with its
     * message ID: every DM with an ID above {@code afterId}, or only the latest {@code lastN}
     * when {@code afterId} is 0. Used by catch_up.
     */
    public List<Map.Entry<Long, String>> conversation(String userId, long afterId, int lastN) {
        String bot = jda.getSelfUser().getName();
        List<Map.Entry<Long, String>> out = new ArrayList<>();
        for (Map.Entry<Long, Rec> e : (afterId == 0 ? records : records.tailMap(afterId, false)).entrySet()) {
            Rec r = e.getValue();
            if (!r.userId().equals(userId)) {
                continue;
            }
            String text = r.content().isBlank() ? (r.attachments().isEmpty() ? "(no text)" : "") : r.content();
            StringBuilder sb = new StringBuilder("- ").append(compact.time(r.at())).append("  ")
                    .append(r.fromBot() ? bot : r.displayName()).append(": ").append(text.replace("\n", "\n    "));
            for (String a : r.attachments()) {
                sb.append(" [file: ").append(a).append("]");
            }
            if (!r.attachments().isEmpty()) {
                sb.append(" (id ").append(r.messageId()).append(")");
            }
            out.add(Map.entry(e.getKey(), sb.toString()));
        }
        if (afterId == 0 && out.size() > lastN) {
            return new ArrayList<>(out.subList(out.size() - lastN, out.size()));
        }
        return out;
    }

    /** The text of the first DM this person sent after the given message ID, or null when they have not written since. */
    public String firstIncomingAfter(String userId, long afterId) {
        for (Rec r : records.tailMap(afterId, false).values()) {
            if (!r.fromBot() && r.userId().equals(userId)) {
                return r.content().isBlank() ? "(attachment)" : r.content();
            }
        }
        return null;
    }

    /** True when this person has sent the bot a DM since the given time. */
    public boolean hasIncomingSince(String userId, OffsetDateTime since) {
        for (Rec r : records.descendingMap().values()) {
            if (r.at().isBefore(since)) {
                return false;
            }
            if (!r.fromBot() && r.userId().equals(userId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * DM conversations whose latest message is from the person, not the bot: sent between
     * {@code since} and {@code olderThan}, so something may still be waiting on an answer.
     * Each entry is {userId, display name, time, text, messageId}. With a guild, only its members.
     */
    public List<String[]> waitingDms(OffsetDateTime since, OffsetDateTime olderThan, Guild guild) {
        Map<String, Rec> latest = new LinkedHashMap<>();
        for (Rec r : records.descendingMap().values()) {
            if (r.at().isBefore(since)) {
                break;
            }
            latest.putIfAbsent(r.userId(), r);
        }
        List<String[]> out = new ArrayList<>();
        for (Rec r : latest.values()) {
            if (r.fromBot() || r.at().isAfter(olderThan)) {
                continue;
            }
            if (guild != null && guild.getMemberById(r.userId()) == null) {
                continue;
            }
            out.add(new String[] {r.userId(), r.displayName(), compact.time(r.at()),
                    r.content().isBlank() ? "(attachment)" : r.content(), r.messageId()});
        }
        return out;
    }

    /** messageId -> 0 no bot reaction, 1 seen (the eyes emoji), 2 answered by a reaction. Set by the insights service. */
    private volatile java.util.function.ToIntFunction<String> reactionState;

    public void setReactionState(java.util.function.ToIntFunction<String> reactionState) {
        this.reactionState = reactionState;
    }

    private int reactionOf(String messageId) {
        java.util.function.ToIntFunction<String> f = reactionState;
        try {
            return f == null ? 0 : f.applyAsInt(messageId);
        } catch (Exception ex) {
            return 0;
        }
    }

    private static String cut(String text, int max) {
        String flat = text.replace("\n", " ").strip();
        return flat.length() > max ? flat.substring(0, max) + "..." : flat;
    }

    private String nameOf(Rec r, Guild guild) {
        if (guild != null) {
            Member m = guild.getMemberById(r.userId());
            if (m != null) {
                return m.getEffectiveName();
            }
        }
        return r.displayName();
    }

    @Tool(name = "list_dm_conversations", description = "List the bot's DM conversations from its own archive, newest activity first, each with who wrote last and whether it is waiting on an answer. It covers the whole archive, not only conversations since the last restart, and makes no calls to Discord. Each line gives the person, their user ID, when the latest message was sent, who sent it and how it starts. A conversation whose latest message is from the person is marked 'no answer yet', unless that message is a closing thanks, or the bot reacted to it: a reaction such as a thumbs up or check mark counts as the answer, while the eyes emoji means seen and still open. Give guildId for one server's members (their nicknames are shown), withinHours to look back (default 72, max 720), limit (default 30, max 100), and waitingOnly=true for only the ones with no answer yet.", resultConverter = RawTextResult.class)
    public String listDmConversations(@ToolParam(description = "Only conversations with members of this server", required = false) String guildId,
                                      @ToolParam(description = "Look back this many hours (default 72, max 720)", required = false) String withinHours,
                                      @ToolParam(description = "Max conversations (default 30, max 100)", required = false) String limit,
                                      @ToolParam(description = "true = only conversations with no answer yet", required = false) String waitingOnly) {
        Guild guild = null;
        if (guildId != null && !guildId.isBlank()) {
            guild = jda.getGuildById(guildId.trim());
            if (guild == null) {
                throw new IllegalArgumentException("Server not found by guildId");
            }
        }
        int hours = clamp(withinHours, 72, 1, 720, "withinHours");
        int max = clamp(limit, 30, 1, 100, "limit");
        boolean onlyWaiting = "true".equalsIgnoreCase(waitingOnly == null ? "" : waitingOnly.trim());
        OffsetDateTime since = OffsetDateTime.now().minusHours(hours);
        Map<String, Rec> latest = new LinkedHashMap<>();
        for (Rec r : records.descendingMap().values()) {
            if (r.at().isBefore(since)) {
                break;
            }
            latest.putIfAbsent(r.userId(), r);
        }
        String bot = jda.getSelfUser().getName();
        List<String> lines = new ArrayList<>();
        int total = 0;
        int waiting = 0;
        for (Rec r : latest.values()) {
            if (guild != null && guild.getMemberById(r.userId()) == null) {
                continue;
            }
            String text = r.content().isBlank() ? (r.attachments().isEmpty() ? "(no text)" : "(file: " + String.join(", ", r.attachments()) + ")") : cut(r.content(), 100);
            String state;
            boolean open = false;
            if (r.fromBot()) {
                state = bot + " wrote last";
            } else if (r.attachments().isEmpty() && DmInboxService.isAckOnly(r.content(), false)) {
                state = "they wrote last (a closing thanks)";
            } else {
                int reaction = reactionOf(r.messageId());
                if (reaction == 2) {
                    state = "they wrote last, answered with a reaction";
                } else {
                    open = true;
                    state = reaction == 1 ? "they wrote last, seen (eyes) but no answer yet" : "they wrote last, no answer yet";
                }
            }
            total++;
            if (open) {
                waiting++;
            }
            if (onlyWaiting && !open) {
                continue;
            }
            if (lines.size() < max) {
                lines.add("- " + nameOf(r, guild) + " (" + r.userId() + ") | " + compact.time(r.at()) + " | " + state + ": " + text);
            }
        }
        if (lines.isEmpty()) {
            return (onlyWaiting ? "No DM conversation is waiting on an answer" : "No DM conversations") + " in the last " + hours + " hour(s)"
                    + (guild == null ? "" : " with members of " + guild.getName()) + ".";
        }
        return total + " DM conversation(s) in the last " + hours + " hour(s)" + (guild == null ? "" : " with members of " + guild.getName())
                + ", " + waiting + " with no answer yet" + (lines.size() < (onlyWaiting ? waiting : total) ? "; showing " + lines.size() : "") + ":\n"
                + String.join("\n", lines) + "\n(times " + compact.zone().getId() + ")";
    }

    @Tool(name = "get_dm_last_messages", description = "The latest DMs with several people in one call: for each user ID, the last few messages either way, with who sent each and when. Use it before messaging a list of people (coaching, reminders, follow-ups) instead of one read_private_messages per person. Up to 25 user IDs; count is how many messages per person (default 2, max 5). Read from the bot's own archive, so it makes no calls to Discord; long messages are cut at 300 characters and files are shown by name. Each person's line also says whether the conversation is waiting on the bot.", resultConverter = RawTextResult.class)
    public String getDmLastMessages(@ToolParam(description = "Comma-separated user IDs, up to 25") String userIds,
                                    @ToolParam(description = "Messages per person (default 2, max 5)", required = false) String count,
                                    @ToolParam(description = "Server whose nicknames to show", required = false) String guildId) {
        if (userIds == null || userIds.isBlank()) {
            throw new IllegalArgumentException("userIds cannot be empty");
        }
        List<String> ids = new ArrayList<>();
        for (String id : userIds.split("[,\\s]+")) {
            if (!id.isBlank() && !ids.contains(id.trim())) {
                ids.add(id.trim());
            }
        }
        if (ids.isEmpty() || ids.size() > 25) {
            throw new IllegalArgumentException("Give 1 to 25 user IDs");
        }
        int per = clamp(count, 2, 1, 5, "count");
        Guild guild = guildId == null || guildId.isBlank() ? null : jda.getGuildById(guildId.trim());
        Map<String, List<Rec>> found = new LinkedHashMap<>();
        for (String id : ids) {
            found.put(id, new ArrayList<>());
        }
        int full = 0;
        for (Rec r : records.descendingMap().values()) {
            List<Rec> list = found.get(r.userId());
            if (list == null || list.size() >= per) {
                continue;
            }
            list.add(r);
            if (list.size() == per && ++full == ids.size()) {
                break;
            }
        }
        String bot = jda.getSelfUser().getName();
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, List<Rec>> e : found.entrySet()) {
            List<Rec> list = e.getValue();
            if (list.isEmpty()) {
                out.append(e.getKey()).append(": no DMs on record\n");
                continue;
            }
            Rec newest = list.get(0);
            String state = newest.fromBot() ? bot + " wrote last"
                    : newest.attachments().isEmpty() && DmInboxService.isAckOnly(newest.content(), false) ? "they wrote last (a closing thanks)"
                    : reactionOf(newest.messageId()) == 2 ? "they wrote last, answered with a reaction" : "they wrote last, no answer yet";
            out.append(nameOf(newest, guild)).append(" (").append(e.getKey()).append("), ").append(state).append(":\n");
            for (int i = list.size() - 1; i >= 0; i--) {
                Rec r = list.get(i);
                out.append("- ").append(compact.time(r.at())).append("  ").append(r.fromBot() ? bot : nameOf(r, guild)).append(": ")
                   .append(r.content().isBlank() ? "" : cut(r.content(), 300));
                for (String a : r.attachments()) {
                    out.append(" [file: ").append(a).append("]");
                }
                out.append("\n");
            }
        }
        return out + "(times " + compact.zone().getId() + ")";
    }

    private static int clamp(String raw, int fallback, int min, int max, String name) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(raw.trim())));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(name + " must be a number");
        }
    }

    /**
     * After a restart: looks in the DM conversations that were active lately for messages the
     * archive does not have yet (sent while the bot was down), records them, and returns the ones
     * people sent, oldest first. Discord does not replay DMs that arrive while a bot is offline,
     * so without this they would sit unseen until someone opened that conversation.
     */
    public List<Message> syncRecentDms(int maxPeople, OffsetDateTime activeSince) {
        List<String> people = new ArrayList<>();
        for (Rec r : records.descendingMap().values()) {
            if (r.at().isBefore(activeSince) || people.size() >= maxPeople) {
                break;
            }
            if (!people.contains(r.userId())) {
                people.add(r.userId());
            }
        }
        List<Message> found = new ArrayList<>();
        long selfId = jda.getSelfUser().getIdLong();
        for (String id : people) {
            try {
                User user = jda.retrieveUserById(id).complete();
                PrivateChannel pc = user.openPrivateChannel().complete();
                List<Message> latest = pc.getHistory().retrievePast(10).complete();
                for (Message m : latest) {
                    boolean fromBot = m.getAuthor().getIdLong() == selfId;
                    if (m.getAuthor().isBot() && !fromBot) {
                        continue;
                    }
                    if (store(m, user, fromBot, false, false) && !fromBot) {
                        found.add(m);
                    }
                }
            } catch (Exception ex) {
                // closed DMs or a deleted account: nothing to catch up for this person
            }
        }
        found.sort((x, y) -> Long.compareUnsigned(x.getIdLong(), y.getIdLong()));
        return found;
    }

    /** {DMs received, DMs sent} since the given time; with a guild, only conversations with its members. */
    public int[] counts(OffsetDateTime since, Guild guild) {
        int in = 0;
        int outgoing = 0;
        for (Rec r : records.descendingMap().values()) {
            if (r.at().isBefore(since)) {
                break;
            }
            if (guild != null && guild.getMemberById(r.userId()) == null) {
                continue;
            }
            if (r.fromBot()) {
                outgoing++;
            } else {
                in++;
            }
        }
        return new int[] {in, outgoing};
    }

    /** The person's nicknames across servers, lower-cased and joined, so a name filter also finds "Madi Zubatch". */
    private String nicknames(String userId) {
        StringBuilder sb = new StringBuilder();
        for (Guild guild : jda.getGuilds()) {
            Member m = guild.getMemberById(userId);
            if (m != null && m.getNickname() != null) {
                sb.append(m.getNickname().toLowerCase()).append('\n');
            }
        }
        return sb.toString();
    }

    @Tool(name = "backfill_dm_archive", description = "Copy older DM conversations from Discord into the bot's archive so search_dms can find them. The archive records every DM from the day it was switched on; this fills in what came before. Give userIds (comma-separated, up to 25) to backfill those people, or guildId with page to work through a server's members 25 at a time (page 1, 2, ... until it says there are no more). Safe to repeat: DMs already on record are skipped. Sends nothing to anyone.", resultConverter = RawTextResult.class)
    public String backfillDmArchive(@ToolParam(description = "Comma-separated user IDs to backfill (up to 25)", required = false) String userIds,
                                    @ToolParam(description = "Backfill this server's members instead, 25 per page", required = false) String guildId,
                                    @ToolParam(description = "Which page of the server's members, starting at 1 (default 1)", required = false) String page,
                                    @ToolParam(description = "Max messages to read per person, 1-2000 (default 500)", required = false) String maxPerPerson) {
        int perPerson = 500;
        if (maxPerPerson != null && !maxPerPerson.isBlank()) {
            try {
                perPerson = Math.max(1, Math.min(2000, Integer.parseInt(maxPerPerson.trim())));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("maxPerPerson must be a number");
            }
        }
        List<String> ids = new ArrayList<>();
        String more = "";
        if (userIds != null && !userIds.isBlank()) {
            for (String id : userIds.split(",")) {
                if (!id.isBlank()) {
                    ids.add(id.trim());
                }
            }
            if (ids.size() > 25) {
                throw new IllegalArgumentException("At most 25 user IDs per call (got " + ids.size() + ")");
            }
        } else if (guildId != null && !guildId.isBlank()) {
            Guild guild = jda.getGuildById(guildId.trim());
            if (guild == null) {
                throw new IllegalArgumentException("Server not found by guildId");
            }
            int p = 1;
            if (page != null && !page.isBlank()) {
                try {
                    p = Math.max(1, Integer.parseInt(page.trim()));
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("page must be a number");
                }
            }
            List<Member> members = guild.getMembers().stream().filter(m -> !m.getUser().isBot())
                    .sorted((a, b) -> a.getId().compareTo(b.getId())).toList();
            int start = (p - 1) * 25;
            for (int i = start; i < Math.min(members.size(), start + 25); i++) {
                ids.add(members.get(i).getId());
            }
            int pages = (members.size() + 24) / 25;
            more = p < pages ? " Page " + p + " of " + pages + ": call again with page=" + (p + 1) + "."
                    : " Page " + p + " of " + pages + ": that was the last page.";
        } else {
            throw new IllegalArgumentException("Give userIds or guildId");
        }

        int added = 0;
        int peopleWithDms = 0;
        List<String> failed = new ArrayList<>();
        long selfId = jda.getSelfUser().getIdLong();
        for (String id : ids) {
            try {
                User user = jda.retrieveUserById(id).complete();
                PrivateChannel pc = user.openPrivateChannel().complete();
                List<Message> history = pc.getIterableHistory().takeAsync(perPerson).get(60, TimeUnit.SECONDS);
                int before = added;
                for (Message m : history) {
                    boolean fromBot = m.getAuthor().getIdLong() == selfId;
                    if (m.getAuthor().isBot() && !fromBot) {
                        continue;
                    }
                    if (store(m, user, fromBot, false, false)) {
                        added++;
                    }
                }
                if (!history.isEmpty()) {
                    peopleWithDms++;
                }
                if (added == before && history.isEmpty()) {
                    continue;
                }
            } catch (Exception ex) {
                failed.add(id + " (" + ex.getMessage() + ")");
            }
        }
        return "Backfill checked " + ids.size() + " people: " + peopleWithDms + " have DMs with the bot, " + added
                + " DM(s) added to the archive (now " + records.size() + ")."
                + (failed.isEmpty() ? "" : " Could not read: " + String.join("; ", failed) + ".") + more;
    }

    private OffsetDateTime parseTime(String value, String name) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim();
        try {
            return OffsetDateTime.parse(v);
        } catch (DateTimeParseException ex) {
            try {
                return LocalDate.parse(v).atStartOfDay(compact.zone()).toOffsetDateTime();
            } catch (DateTimeParseException ex2) {
                throw new IllegalArgumentException(name + " must be an ISO date (2026-12-01) or date-time (2026-12-01T08:00:00-10:00)");
            }
        }
    }

    // ---- persistence: one DM per line, tab-separated, free text base64-encoded; a later line for the same message wins ----

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String unb64(String s) {
        return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }

    private static String line(Rec r) {
        return r.messageId() + "\t" + r.userId() + "\t" + b64(r.username()) + "\t" + b64(r.displayName()) + "\t"
                + (r.fromBot() ? "out" : "in") + "\t" + r.at() + "\t" + b64(r.content()) + "\t"
                + b64(String.join("\n", r.attachments())) + "\t" + (r.edited() ? "1" : "0");
    }

    private int load() {
        if (file == null || !Files.exists(file)) {
            return 0;
        }
        int lines = 0;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] f = line.split("\t", -1);
                if (f.length < 9) {
                    continue;
                }
                lines++;
                String files = unb64(f[7]);
                records.put(Long.parseUnsignedLong(f[0]), new Rec(f[0], f[1], unb64(f[2]), unb64(f[3]), "out".equals(f[4]),
                        OffsetDateTime.parse(f[5]), unb64(f[6]),
                        files.isEmpty() ? List.of() : Arrays.asList(files.split("\n")), "1".equals(f[8])));
            }
        } catch (Exception ex) {
            System.err.println("Could not load the DM archive from " + file + ": " + ex.getMessage());
        }
        return lines;
    }

    private void append(Rec rec) {
        if (file == null) {
            return;
        }
        synchronized (fileLock) {
            try {
                if (!Files.exists(file)) {
                    Path parent = file.toAbsolutePath().getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    Files.write(file, List.of(HEADER), StandardCharsets.UTF_8);
                }
                Files.write(file, List.of(line(rec)), StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            } catch (Exception ex) {
                System.err.println("Could not write to the DM archive " + file + ": " + ex.getMessage());
            }
        }
    }

    private void rewrite() {
        if (file == null) {
            return;
        }
        synchronized (fileLock) {
            try {
                List<String> lines = new ArrayList<>(records.size() + 1);
                lines.add(HEADER);
                for (Rec r : records.values()) {
                    lines.add(line(r));
                }
                Path parent = file.toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.write(tmp, lines, StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception ex) {
                System.err.println("Could not rewrite the DM archive " + file + ": " + ex.getMessage());
            }
        }
    }
}
