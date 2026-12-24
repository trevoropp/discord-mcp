package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.utils.TimeUtil;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tools that let an agent find and follow what happened without re-reading history.
 *
 * {@code search_all} searches every channel message and every DM the bot has on record.
 * {@code catch_up} returns only what is new for a named reader since that reader last looked,
 * for one channel, one DM conversation or a whole server, and remembers the place.
 * The journal ({@code journal_add}, {@code journal_read}) is where an agent leaves a short note
 * of what it read or handled, so the next run starts from the note instead of the raw messages.
 * Reader places and the journal are saved next to the DM inbox.
 */
@Service
public class ReadingToolsService {

    private static final int TEXT_LIMIT = 300;
    private static final int DEFAULT_CATCH_UP_CHARS = 20_000;
    private static final int MAX_CATCH_UP_CHARS = 100_000;
    private static final int MAX_NOTE = 1000;
    private static final Pattern TERM = Pattern.compile("\"([^\"]+)\"|(\\S+)");

    private record Place(long lastId, OffsetDateTime at) {}

    private record Entry(long id, OffsetDateTime at, String guildId, String target, String by, String text) {}

    private final JDA jda;
    private final CompactFormatter compact;
    private final ChannelArchiveService archive;
    private final DmArchiveService dmArchive;
    private final Path stateFile;
    private final Path journalFile;
    /** "reader\ttarget" -> where that reader got to. Target is c:<channelId>, u:<userId> or g:<guildId>. */
    private final Map<String, Place> places = new ConcurrentHashMap<>();
    private final List<Entry> journal = new ArrayList<>();
    private long nextEntryId = 1;

    public ReadingToolsService(JDA jda,
                               CompactFormatter compact,
                               ChannelArchiveService archive,
                               DmArchiveService dmArchive,
                               DmInboxService inbox,
                               @Value("${INBOX_FILE:}") String inboxFilePath) {
        this.jda = jda;
        this.compact = compact;
        this.archive = archive;
        this.dmArchive = dmArchive;
        Path base = inboxFilePath == null || inboxFilePath.isBlank() ? null : Path.of(inboxFilePath.trim());
        this.stateFile = base == null ? null : base.resolveSibling("read-state.txt");
        this.journalFile = base == null ? null : base.resolveSibling("journal.txt");
        loadState();
        loadJournal();
        inbox.setJournalProvider(this::latestJournal);
        System.out.println("Reading tools: " + places.size() + " reader place(s), " + journal.size() + " journal entr(ies)");
    }

    // ---- search ----

    @Tool(name = "search_all", description = "Search everything the bot has on record: every message in every server channel and thread, and every DM. Use this to find context instead of reading channel history: one call returns the matching lines, however far back they are. All filters are optional and combine. query: words that must all appear, any order, case-insensitive; put a phrase in double quotes to match it exactly. guildId or channelId narrow to a server or a channel (its threads included). userId or name narrow to who wrote it. since/until take an ISO date or date-time. from=people leaves out bot posts, from=bots keeps only them. hasFiles=true keeps only messages with attachments. scope is all (channels and DMs, the default when no server or channel is given), channels, or dms. countBy=person, channel or day returns counts instead of messages, for questions like who posted most about something or how many per day. Results are the most recent matches, grouped by channel, oldest first, each with its message ID: read around a hit with read_messages(around=ID), or open its files with view_attachment.", resultConverter = RawTextResult.class)
    public String searchAll(@ToolParam(description = "Words that must all appear; \"quoted phrase\" for an exact phrase", required = false) String query,
                            @ToolParam(description = "Only this server", required = false) String guildId,
                            @ToolParam(description = "Only this channel (and its threads)", required = false) String channelId,
                            @ToolParam(description = "Only messages written by this user ID (for DMs: the conversation with them)", required = false) String userId,
                            @ToolParam(description = "Only people whose name, nickname or username contains this", required = false) String name,
                            @ToolParam(description = "Only at or after this time, e.g. 2026-12-01 or 2026-12-01T08:00:00-10:00", required = false) String since,
                            @ToolParam(description = "Only before this time, same format", required = false) String until,
                            @ToolParam(description = "people = no bot posts, bots = only bot posts; omit for both", required = false) String from,
                            @ToolParam(description = "true = only messages with files attached", required = false) String hasFiles,
                            @ToolParam(description = "all, channels or dms", required = false) String scope,
                            @ToolParam(description = "person, channel or day: return counts instead of messages (channels only)", required = false) String countBy,
                            @ToolParam(description = "Max messages to show, 1-100 (default 30)", required = false) String limit,
                            @ToolParam(description = "true = do not shorten long messages", required = false) String verbose) {
        List<String> terms = terms(query);
        String guild = blankToNull(guildId);
        String channel = blankToNull(channelId);
        String who = blankToNull(userId);
        String nameLike = name == null || name.isBlank() ? null : name.trim().toLowerCase();
        OffsetDateTime fromTime = parseTime(since, "since");
        OffsetDateTime toTime = parseTime(until, "until");
        String origin = from == null || from.isBlank() ? "" : from.trim().toLowerCase();
        if (!origin.isEmpty() && !origin.equals("people") && !origin.equals("bots")) {
            throw new IllegalArgumentException("from must be people or bots");
        }
        boolean filesOnly = "true".equalsIgnoreCase(hasFiles);
        String where = scope == null || scope.isBlank() ? (guild == null && channel == null ? "all" : "channels") : scope.trim().toLowerCase();
        if (!where.equals("all") && !where.equals("channels") && !where.equals("dms")) {
            throw new IllegalArgumentException("scope must be all, channels or dms");
        }
        String count = countBy == null || countBy.isBlank() ? null : countBy.trim().toLowerCase();
        if (count != null && !count.equals("person") && !count.equals("channel") && !count.equals("day")) {
            throw new IllegalArgumentException("countBy must be person, channel or day");
        }
        int max = number(limit, 30, 1, 100, "limit");
        boolean full = "true".equalsIgnoreCase(verbose);

        StringBuilder out = new StringBuilder();
        if (!where.equals("dms")) {
            List<ChannelArchiveService.Rec> hits = new ArrayList<>();
            Map<String, Integer> counts = new LinkedHashMap<>();
            int matched = 0;
            for (ChannelArchiveService.Rec r : archive.newestFirst()) {
                if (guild != null && !guild.equals(r.guildId())) {
                    continue;
                }
                if (channel != null && !channel.equals(r.channelId()) && !channel.equals(r.parentId())) {
                    continue;
                }
                if (who != null && !who.equals(r.userId())) {
                    continue;
                }
                if (origin.equals("people") && r.bot() || origin.equals("bots") && !r.bot()) {
                    continue;
                }
                if (filesOnly && r.files().isEmpty()) {
                    continue;
                }
                if (fromTime != null && r.at().isBefore(fromTime)) {
                    break; // newest first: everything further is older still
                }
                if (toTime != null && !r.at().isBefore(toTime)) {
                    continue;
                }
                if (nameLike != null && !containsIgnoreCase(r.author(), nameLike)
                        && !containsIgnoreCase(archive.authorName(r), nameLike)) {
                    continue;
                }
                if (!matches(r, terms)) {
                    continue;
                }
                matched++;
                if (count != null) {
                    String key = switch (count) {
                        case "person" -> archive.authorName(r) + " (" + r.userId() + ")";
                        case "channel" -> archive.channelLabel(r) + " (" + r.channelId() + ")";
                        default -> r.at().atZoneSameInstant(compact.zone()).toLocalDate().toString();
                    };
                    counts.merge(key, 1, Integer::sum);
                } else if (hits.size() < max) {
                    hits.add(r);
                }
            }
            String holds = "channel archive: " + archive.size() + " message(s)"
                    + (archive.oldestTime() == null ? "" : " since " + compact.time(archive.oldestTime()));
            if (count != null) {
                out.append(matched).append(" channel message(s) match, by ").append(count).append(":\n");
                counts.entrySet().stream()
                        .sorted(count.equals("day") ? Map.Entry.<String, Integer>comparingByKey()
                                : Map.Entry.<String, Integer>comparingByValue().reversed())
                        .limit(count.equals("day") ? 62 : 40)
                        .forEach(e -> out.append("- ").append(e.getKey()).append(": ").append(e.getValue()).append("\n"));
                out.append("(").append(holds).append(")");
                return out.toString();
            }
            if (hits.isEmpty()) {
                out.append("No channel messages match (").append(holds).append(").");
            } else {
                // Group by channel, channels in order of their most recent hit, lines oldest first.
                Map<String, List<ChannelArchiveService.Rec>> byChannel = new LinkedHashMap<>();
                for (ChannelArchiveService.Rec r : hits) {
                    byChannel.computeIfAbsent(r.channelId(), k -> new ArrayList<>()).add(0, r);
                }
                for (Map.Entry<String, List<ChannelArchiveService.Rec>> e : byChannel.entrySet()) {
                    ChannelArchiveService.Rec first = e.getValue().get(0);
                    out.append("## ").append(serverName(first.guildId())).append(" ").append(archive.channelLabel(first))
                       .append(" (").append(e.getKey()).append(")\n");
                    for (ChannelArchiveService.Rec r : e.getValue()) {
                        out.append(archive.render(r, full ? 0 : TEXT_LIMIT, true)).append("\n");
                    }
                }
                out.append("(").append(hits.size()).append(" shown of ").append(matched).append(" channel match(es), times ")
                   .append(compact.zone().getId()).append("; ").append(holds).append(")");
            }
        }
        if (!where.equals("channels") && count == null && !origin.equals("bots") && !filesOnly) {
            String dms = dmArchive.searchDms(query == null ? null : query.replace("\"", ""), userId, name, since, until, null, limit, verbose);
            if (!dms.startsWith("No DMs match") || where.equals("dms")) {
                if (out.length() > 0) {
                    out.append("\n\n");
                }
                out.append("## DMs\n").append(dms);
            }
        }
        return out.toString();
    }

    private static List<String> terms(String query) {
        List<String> terms = new ArrayList<>();
        if (query == null || query.isBlank()) {
            return terms;
        }
        Matcher m = TERM.matcher(query.trim());
        while (m.find()) {
            String t = m.group(1) != null ? m.group(1) : m.group(2);
            if (!t.isBlank()) {
                terms.add(t.toLowerCase());
            }
        }
        return terms;
    }

    private static boolean matches(ChannelArchiveService.Rec r, List<String> terms) {
        for (String t : terms) {
            if (containsIgnoreCase(r.content(), t)) {
                continue;
            }
            boolean inFile = false;
            for (String f : r.files()) {
                if (containsIgnoreCase(f, t)) {
                    inFile = true;
                    break;
                }
            }
            if (!inFile) {
                return false;
            }
        }
        return true;
    }

    /** needleLower must already be lower case. */
    private static boolean containsIgnoreCase(String haystack, String needleLower) {
        if (haystack == null) {
            return false;
        }
        int n = needleLower.length();
        for (int i = haystack.length() - n; i >= 0; i--) {
            if (haystack.regionMatches(true, i, needleLower, 0, n)) {
                return true;
            }
        }
        return false;
    }

    // ---- catch up ----

    @Tool(name = "catch_up", description = "Read only what is new since you last looked, so nothing is read twice. Give reader, a short fixed name for you or your routine (for example amazon-discord or dd-night-wrap): the bot remembers each reader's place separately. Then give exactly one of channelId (one channel with its threads), userId (your DM conversation with that person) or guildId (every channel in a server, grouped by channel). Returns the journal notes left since your last look, then the new messages, and moves your place forward. The first time for a channel or DM you get the latest 30 messages; the first time for a server you get the last 24 hours. Long results are cut at maxChars and say how much remains: call again to continue from there. Files are shown by name with the message ID; open them with view_attachment. peek=true reads without moving your place (use it to look with a reader name whose place you must not move; a routine reading under its own name should not use it, or it sees the same messages every run). With guildId, excludeChannelIds leaves out channels you do not want (the bot's DM-log channels are never included). Before you finish, leave a one- or two-line journal_add of what mattered, so your next look starts from that note.", resultConverter = RawTextResult.class)
    public String catchUp(@ToolParam(description = "Your fixed reader name, e.g. amazon-discord") String reader,
                          @ToolParam(description = "One channel (with its threads)", required = false) String channelId,
                          @ToolParam(description = "The DM conversation with this user ID", required = false) String userId,
                          @ToolParam(description = "A whole server, grouped by channel", required = false) String guildId,
                          @ToolParam(description = "Size limit of the reply in characters (default 20000, max 100000)", required = false) String maxChars,
                          @ToolParam(description = "true = do not move your place", required = false) String peek,
                          @ToolParam(description = "true = do not shorten long messages", required = false) String verbose,
                          @ToolParam(description = "With guildId: comma-separated channel IDs to leave out (their threads too)", required = false) String excludeChannelIds) {
        java.util.Set<String> excluded = new java.util.HashSet<>();
        if (excludeChannelIds != null) {
            for (String id : excludeChannelIds.split(",")) {
                if (!id.isBlank()) {
                    excluded.add(id.trim());
                }
            }
        }
        String who = reader == null ? "" : reader.trim().toLowerCase();
        if (who.isEmpty() || who.contains("\t")) {
            throw new IllegalArgumentException("reader is required: a short fixed name such as amazon-discord");
        }
        int given = (blankToNull(channelId) != null ? 1 : 0) + (blankToNull(userId) != null ? 1 : 0) + (blankToNull(guildId) != null ? 1 : 0);
        if (given != 1) {
            throw new IllegalArgumentException("Give exactly one of channelId, userId or guildId");
        }
        int budget = number(maxChars, DEFAULT_CATCH_UP_CHARS, 1000, MAX_CATCH_UP_CHARS, "maxChars");
        boolean keepPlace = "true".equalsIgnoreCase(peek);
        int textLimit = "true".equalsIgnoreCase(verbose) ? 0 : 600;

        String target;
        String title;
        String journalGuild;
        String journalTarget;
        if (blankToNull(userId) != null) {
            target = "u:" + userId.trim();
            title = "DMs with " + userName(userId.trim());
            journalGuild = null;
            journalTarget = target;
        } else if (blankToNull(channelId) != null) {
            target = "c:" + channelId.trim();
            title = channelTitle(channelId.trim());
            journalGuild = null;
            journalTarget = channelId.trim();
        } else {
            Guild guild = jda.getGuildById(guildId.trim());
            if (guild == null) {
                throw new IllegalArgumentException("Server not found by guildId");
            }
            target = "g:" + guildId.trim();
            title = guild.getName();
            journalGuild = guildId.trim();
            journalTarget = null;
        }
        String key = who + "\t" + target;
        Place place = places.get(key);
        OffsetDateTime now = OffsetDateTime.now();

        StringBuilder body = new StringBuilder();
        long last = place == null ? 0 : place.lastId();
        int shown = 0;
        int remaining = 0;
        boolean first = place == null;

        if (target.startsWith("u:")) {
            List<Map.Entry<Long, String>> lines = dmArchive.conversation(userId.trim(), first ? 0 : place.lastId(), 30);
            boolean cut = false;
            for (Map.Entry<Long, String> e : lines) {
                if (cut || (body.length() + e.getValue().length() > budget && shown > 0)) {
                    cut = true;
                    remaining++;
                    continue;
                }
                body.append(e.getValue()).append("\n");
                last = e.getKey();
                shown++;
            }
        } else {
            List<ChannelArchiveService.Rec> recs = new ArrayList<>();
            if (target.startsWith("c:")) {
                String id = channelId.trim();
                if (first) {
                    for (ChannelArchiveService.Rec r : archive.newestFirst()) {
                        if (id.equals(r.channelId()) || id.equals(r.parentId())) {
                            recs.add(0, r);
                            if (recs.size() == 30) {
                                break;
                            }
                        }
                    }
                } else {
                    for (ChannelArchiveService.Rec r : archive.after(place.lastId())) {
                        if (id.equals(r.channelId()) || id.equals(r.parentId())) {
                            recs.add(r);
                        }
                    }
                }
            } else {
                long start = first ? TimeUtil.getDiscordTimestamp(System.currentTimeMillis() - 24L * 60 * 60 * 1000) : place.lastId();
                for (ChannelArchiveService.Rec r : archive.after(start)) {
                    if (guildId.trim().equals(r.guildId()) && !excluded.contains(r.channelId())
                            && (r.parentId() == null || !excluded.contains(r.parentId()))) {
                        recs.add(r);
                    }
                }
            }
            // Take messages in time order until the size limit, so one place marks exactly what was shown.
            List<ChannelArchiveService.Rec> take = new ArrayList<>();
            int size = 0;
            for (ChannelArchiveService.Rec r : recs) {
                String line = archive.render(r, textLimit, false);
                if (size + line.length() > budget && !take.isEmpty()) {
                    remaining = recs.size() - take.size();
                    break;
                }
                size += line.length() + 1;
                take.add(r);
                last = r.id();
            }
            shown = take.size();
            if (target.startsWith("g:")) {
                Map<String, List<ChannelArchiveService.Rec>> byChannel = new LinkedHashMap<>();
                for (ChannelArchiveService.Rec r : take) {
                    byChannel.computeIfAbsent(r.channelId(), k -> new ArrayList<>()).add(r);
                }
                for (Map.Entry<String, List<ChannelArchiveService.Rec>> e : byChannel.entrySet()) {
                    body.append("### ").append(archive.channelLabel(e.getValue().get(0))).append(" (").append(e.getKey()).append(")\n");
                    for (ChannelArchiveService.Rec r : e.getValue()) {
                        body.append(archive.render(r, textLimit, false)).append("\n");
                    }
                }
            } else {
                for (ChannelArchiveService.Rec r : take) {
                    body.append(archive.render(r, textLimit, false)).append("\n");
                }
            }
        }

        // Notes left since this reader's last look (or the latest few on a first look).
        List<Entry> notes = new ArrayList<>();
        synchronized (journal) {
            for (Entry e : journal) {
                boolean sameTarget = journalGuild != null ? journalGuild.equals(e.guildId()) : journalTarget.equals(e.target());
                if (sameTarget && (first || e.at().isAfter(place.at()))) {
                    notes.add(e);
                }
            }
        }
        if (first && notes.size() > 5) {
            notes = notes.subList(notes.size() - 5, notes.size());
        }

        StringBuilder out = new StringBuilder();
        out.append("Catch-up for ").append(who).append(" in ").append(title).append(": ");
        if (first) {
            out.append(target.startsWith("g:") ? "first look, last 24 hours, " : "first look, latest ").append(shown).append(" message(s)");
        } else {
            out.append(shown).append(" new message(s) since ").append(compact.time(place.at()));
        }
        out.append("\n");
        if (!notes.isEmpty()) {
            out.append("Journal:\n");
            for (Entry e : notes) {
                out.append(renderEntry(e, journalGuild != null)).append("\n");
            }
        }
        if (shown > 0) {
            out.append("Messages:\n").append(body);
        }
        if (remaining > 0) {
            out.append("(").append(remaining).append(" more new message(s) not shown to stay under ").append(budget)
               .append(" characters: call catch_up again to continue)\n");
        }
        if (!keepPlace) {
            // With nothing new the place still moves to now, so later journal notes count as new.
            long mark = shown > 0 ? last : (place == null ? TimeUtil.getDiscordTimestamp(System.currentTimeMillis()) : place.lastId());
            OffsetDateTime at = remaining > 0 && place != null ? place.at() : now;
            places.put(key, new Place(mark, at));
            saveState();
        }
        out.append("(times ").append(compact.zone().getId()).append(keepPlace ? "; peek: place not moved)" : ")");
        return out.toString();
    }

    private String channelTitle(String channelId) {
        try {
            var channel = jda.getGuildChannelById(channelId);
            if (channel != null) {
                return channel.getGuild().getName() + " #" + channel.getName();
            }
        } catch (Exception ex) {
            // fall through
        }
        throw new IllegalArgumentException("Channel not found by channelId");
    }

    private String userName(String userId) {
        try {
            User user = jda.getUserById(userId);
            if (user != null) {
                return user.getGlobalName() != null ? user.getGlobalName() : user.getName();
            }
        } catch (Exception ex) {
            // fall through
        }
        return userId;
    }

    private String serverName(String guildId) {
        Guild guild = jda.getGuildById(guildId);
        return guild == null ? guildId : guild.getName();
    }

    // ---- journal ----

    /** The newest journal notes about a server and its channels, newest last, each cut to 300 characters; rides along in wakes. */
    public List<String> latestJournal(String guildId, int howMany) {
        List<String> out = new ArrayList<>();
        synchronized (journal) {
            for (int i = journal.size() - 1; i >= 0 && out.size() < howMany; i--) {
                Entry e = journal.get(i);
                if (!e.guildId().equals(guildId)) {
                    continue;
                }
                String line = renderEntry(e, true).substring(2).replace("\n    ", " ");
                out.add(0, line.length() > 300 ? line.substring(0, 300) + "..." : line);
            }
        }
        return out;
    }

    @Tool(name = "journal_add", description = "Leave a short note of what you read, handled or decided, so later runs (yours or another agent's) can start from the note instead of re-reading the messages. Attach it to a channel (channelId), to a DM conversation (userId) or to a whole server (guildId only). Write one or two lines a colleague could act on: what happened, what you did, what is still open. catch_up shows the notes added since the reader's last look, and journal_read lists them. Not for lasting facts about a person (use save_person_note), and never phone numbers, addresses, SSNs or pay amounts.", resultConverter = RawTextResult.class)
    public String journalAdd(@ToolParam(description = "The note, at most " + MAX_NOTE + " characters") String note,
                             @ToolParam(description = "Channel the note is about", required = false) String channelId,
                             @ToolParam(description = "DM conversation the note is about (user ID)", required = false) String userId,
                             @ToolParam(description = "Server the note is about (required unless channelId or userId is given)", required = false) String guildId,
                             @ToolParam(description = "Who is writing, e.g. your reader name", required = false) String by) {
        if (note == null || note.isBlank()) {
            throw new IllegalArgumentException("note cannot be empty");
        }
        String text = note.strip();
        if (text.length() > MAX_NOTE) {
            throw new IllegalArgumentException("note is " + text.length() + " characters; the limit is " + MAX_NOTE);
        }
        String guild = blankToNull(guildId);
        String target;
        if (blankToNull(channelId) != null) {
            var channel = jda.getGuildChannelById(channelId.trim());
            if (channel == null) {
                throw new IllegalArgumentException("Channel not found by channelId");
            }
            guild = channel.getGuild().getId();
            target = channelId.trim();
        } else if (blankToNull(userId) != null) {
            target = "u:" + userId.trim();
        } else if (guild != null) {
            if (jda.getGuildById(guild) == null) {
                throw new IllegalArgumentException("Server not found by guildId");
            }
            target = "-";
        } else {
            throw new IllegalArgumentException("Give channelId, userId or guildId");
        }
        Entry entry;
        synchronized (journal) {
            entry = new Entry(nextEntryId++, OffsetDateTime.now(), guild == null ? "-" : guild, target,
                    by == null || by.isBlank() ? "" : by.trim(), text);
            journal.add(entry);
            saveJournal();
        }
        return "Journal note #" + entry.id() + " saved.";
    }

    @Tool(name = "journal_read", description = "Read the journal: the short notes agents left about what they read or handled. Give guildId for everything in a server (its channels included), channelId for one channel, or userId for one DM conversation. Narrow with since (ISO date or date-time) or query (words that must all appear). Newest notes last. Start here, or with catch_up, before re-reading messages.", resultConverter = RawTextResult.class)
    public String journalRead(@ToolParam(description = "Notes about this server and its channels", required = false) String guildId,
                              @ToolParam(description = "Notes about this channel", required = false) String channelId,
                              @ToolParam(description = "Notes about the DM conversation with this user ID", required = false) String userId,
                              @ToolParam(description = "Only notes at or after this time", required = false) String since,
                              @ToolParam(description = "Words that must all appear in the note", required = false) String query,
                              @ToolParam(description = "Max notes, 1-100 (default 20)", required = false) String limit) {
        String guild = blankToNull(guildId);
        String channel = blankToNull(channelId);
        String user = blankToNull(userId) == null ? null : "u:" + userId.trim();
        if (guild == null && channel == null && user == null) {
            throw new IllegalArgumentException("Give guildId, channelId or userId");
        }
        OffsetDateTime fromTime = parseTime(since, "since");
        List<String> terms = terms(query);
        int max = number(limit, 20, 1, 100, "limit");
        List<Entry> found = new ArrayList<>();
        synchronized (journal) {
            for (Entry e : journal) {
                if (channel != null ? !channel.equals(e.target()) : user != null ? !user.equals(e.target()) : !guild.equals(e.guildId())) {
                    continue;
                }
                if (fromTime != null && e.at().isBefore(fromTime)) {
                    continue;
                }
                boolean all = true;
                for (String t : terms) {
                    if (!containsIgnoreCase(e.text(), t)) {
                        all = false;
                        break;
                    }
                }
                if (all) {
                    found.add(e);
                }
            }
        }
        if (found.isEmpty()) {
            return "No journal notes match.";
        }
        int total = found.size();
        if (total > max) {
            found = found.subList(total - max, total);
        }
        StringBuilder out = new StringBuilder();
        for (Entry e : found) {
            out.append(renderEntry(e, channel == null && user == null)).append("\n");
        }
        out.append("(").append(found.size()).append(" of ").append(total).append(" note(s), times ").append(compact.zone().getId()).append(")");
        return out.toString();
    }

    private String renderEntry(Entry e, boolean withPlace) {
        String where = "";
        if (withPlace && !e.target().equals("-")) {
            if (e.target().startsWith("u:")) {
                where = " DM " + userName(e.target().substring(2));
            } else {
                try {
                    var channel = jda.getGuildChannelById(e.target());
                    where = channel == null ? "" : " #" + channel.getName();
                } catch (Exception ex) {
                    where = "";
                }
            }
        }
        return "- " + compact.time(e.at()) + where + (e.by().isEmpty() ? "" : " [" + e.by() + "]") + ": " + e.text().replace("\n", "\n    ");
    }

    // ---- helpers ----

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static int number(String raw, int fallback, int min, int max, String name) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(raw.trim())));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(name + " must be a number");
        }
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

    // ---- persistence ----

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String unb64(String s) {
        return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }

    private void loadState() {
        if (stateFile == null || !Files.exists(stateFile)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(stateFile, StandardCharsets.UTF_8)) {
                String[] f = line.split("\t");
                if (f.length == 4) {
                    places.put(f[0] + "\t" + f[1], new Place(Long.parseUnsignedLong(f[2]), OffsetDateTime.parse(f[3])));
                }
            }
        } catch (Exception ex) {
            System.err.println("Could not load reader places from " + stateFile + ": " + ex.getMessage());
        }
    }

    private synchronized void saveState() {
        if (stateFile == null) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>();
            for (Map.Entry<String, Place> e : places.entrySet()) {
                lines.add(e.getKey() + "\t" + Long.toUnsignedString(e.getValue().lastId()) + "\t" + e.getValue().at());
            }
            write(stateFile, lines);
        } catch (Exception ex) {
            System.err.println("Could not save reader places to " + stateFile + ": " + ex.getMessage());
        }
    }

    private void loadJournal() {
        if (journalFile == null || !Files.exists(journalFile)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(journalFile, StandardCharsets.UTF_8)) {
                String[] f = line.split("\t", -1);
                if (f.length == 6) {
                    long id = Long.parseLong(f[0]);
                    journal.add(new Entry(id, OffsetDateTime.parse(f[1]), f[2], f[3], unb64(f[4]), unb64(f[5])));
                    nextEntryId = Math.max(nextEntryId, id + 1);
                }
            }
        } catch (Exception ex) {
            System.err.println("Could not load the journal from " + journalFile + ": " + ex.getMessage());
        }
    }

    /** Must be called with the journal lock held. */
    private void saveJournal() {
        if (journalFile == null) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>(journal.size());
            for (Entry e : journal) {
                lines.add(e.id() + "\t" + e.at() + "\t" + e.guildId() + "\t" + e.target() + "\t" + b64(e.by()) + "\t" + b64(e.text()));
            }
            write(journalFile, lines);
        } catch (Exception ex) {
            System.err.println("Could not save the journal to " + journalFile + ": " + ex.getMessage());
        }
    }

    private static void write(Path file, List<String> lines) throws java.io.IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, lines, StandardCharsets.UTF_8);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
