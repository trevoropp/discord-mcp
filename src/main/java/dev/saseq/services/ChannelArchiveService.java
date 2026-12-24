package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.events.message.MessageBulkDeleteEvent;
import net.dv8tion.jda.api.events.message.MessageDeleteEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.message.MessageUpdateEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * A permanent copy of every server-channel message the bot can see, kept in memory and on disk,
 * so agents can search and catch up without paging through Discord history. Discord gives bots
 * no search of their own; this is what makes search possible.
 *
 * Every message in every text channel and thread is recorded as it arrives (the bot's own posts
 * and other bots' posts included, flagged as such). Edits replace the stored text and a deleted
 * message is removed, so the archive mirrors what a person signed in to Discord would see. The DM
 * log channels are left out because they only repeat the DM archive. After a restart the gap is
 * filled from Discord; {@code backfill_channel_archive} pulls in history from before the archive
 * existed. Stored in {@code CHANNEL_ARCHIVE_FILE} (default: next to the DM inbox).
 */
@Service
public class ChannelArchiveService extends ListenerAdapter {

    private static final String HEADER = "# discord-mcp channel archive v1";

    /** One message. channelId is the thread's own ID for a thread message, with parentId its channel. */
    public record Rec(long id, String guildId, String channelId, String parentId, String userId, String author,
                      boolean bot, OffsetDateTime at, String content, List<String> files, boolean edited) {}

    private final JDA jda;
    private final CompactFormatter compact;
    private final Path file;
    /** Keyed by message ID, which Discord assigns in time order across all channels. */
    private final ConcurrentSkipListMap<Long, Rec> records = new ConcurrentSkipListMap<>();
    /** channel ID -> {oldest archived ID, newest archived ID}. */
    private final Map<String, long[]> bounds = new ConcurrentHashMap<>();
    private final Set<String> excludedChannels = new HashSet<>();
    /** Channels whose history has been read back to the very first message, in this run. */
    private final Set<String> complete = ConcurrentHashMap.newKeySet();
    private final Object fileLock = new Object();
    private int linesInFile;

    public ChannelArchiveService(JDA jda,
                                 CompactFormatter compact,
                                 @Value("${DM_LOG_CHANNELS:}") String dmLogChannels,
                                 @Value("${CHANNEL_ARCHIVE_FILE:}") String archiveFilePath,
                                 @Value("${INBOX_FILE:}") String inboxFilePath) {
        this.jda = jda;
        this.compact = compact;
        if (dmLogChannels != null) {
            for (String pair : dmLogChannels.split(",")) {
                String[] parts = pair.trim().split(":");
                if (parts.length == 2) {
                    excludedChannels.add(parts[1].trim());
                }
            }
        }
        if (archiveFilePath != null && !archiveFilePath.isBlank()) {
            this.file = Path.of(archiveFilePath.trim());
        } else if (inboxFilePath != null && !inboxFilePath.isBlank()) {
            this.file = Path.of(inboxFilePath.trim()).resolveSibling("channel-archive.txt");
        } else {
            this.file = null;
        }
        load();
        if (linesInFile > records.size() * 2 + 1000) {
            rewrite();
        }
        jda.addEventListener(this);
        System.out.println("Channel archive: " + records.size() + " message(s) on record"
                + (file == null ? " (memory only: set INBOX_FILE or CHANNEL_ARCHIVE_FILE to keep them)" : " in " + file));
        Thread sync = new Thread(this::syncRecent, "channel-archive-sync");
        sync.setDaemon(true);
        sync.start();
    }

    // ---- recording ----

    private boolean eligible(Message message) {
        return message.isFromGuild() && !excludedChannels.contains(message.getChannel().getId());
    }

    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        if (eligible(event.getMessage())) {
            store(event.getMessage(), true);
        }
    }

    @Override
    public void onMessageUpdate(MessageUpdateEvent event) {
        if (eligible(event.getMessage())) {
            store(event.getMessage(), true);
        }
    }

    @Override
    public void onMessageDelete(MessageDeleteEvent event) {
        forget(event.getMessageIdLong());
    }

    @Override
    public void onMessageBulkDelete(MessageBulkDeleteEvent event) {
        for (String id : event.getMessageIds()) {
            try {
                forget(Long.parseUnsignedLong(id));
            } catch (NumberFormatException ex) {
                // not an ID we could have stored
            }
        }
    }

    private void forget(long id) {
        if (records.remove(id) != null) {
            appendLine("D\t" + Long.toUnsignedString(id));
        }
    }

    /** Returns true when the message was not on record before. With overwrite false an existing copy is kept. */
    private boolean store(Message m, boolean overwrite) {
        try {
            long key = m.getIdLong();
            if (!overwrite && records.containsKey(key)) {
                return false;
            }
            String parentId = null;
            if (m.getChannelType().isThread()) {
                try {
                    parentId = m.getChannel().asThreadChannel().getParentChannel().getId();
                } catch (Exception ex) {
                    parentId = null;
                }
            }
            String content = m.getContentDisplay();
            if (content.isBlank() && !m.getEmbeds().isEmpty()) {
                // Bots and webhooks often post only an embed; keep its words so it can be found.
                StringBuilder sb = new StringBuilder();
                for (MessageEmbed e : m.getEmbeds()) {
                    if (e.getTitle() != null) {
                        sb.append(e.getTitle()).append(". ");
                    }
                    if (e.getDescription() != null) {
                        sb.append(e.getDescription()).append(' ');
                    }
                }
                content = sb.toString().trim();
            }
            String extras = CompactFormatter.extras(m);
            if (!extras.isEmpty()) {
                content = content.isBlank() ? extras : content + " " + extras;
            }
            Rec rec = new Rec(key, m.getGuild().getId(), m.getChannel().getId(), parentId, m.getAuthor().getId(),
                    compact.bestName(m.getAuthor(), m.getGuild()), m.getAuthor().isBot(), m.getTimeCreated(), content,
                    m.getAttachments().stream().map(Message.Attachment::getFileName).toList(), m.isEdited());
            boolean isNew = records.put(key, rec) == null;
            noteBounds(rec);
            appendLine(line(rec));
            return isNew;
        } catch (Exception ex) {
            System.err.println("Channel archive: failed to record " + m.getId() + ": " + ex.getMessage());
            return false;
        }
    }

    private void noteBounds(Rec rec) {
        bounds.compute(rec.channelId(), (id, b) -> b == null ? new long[] {rec.id(), rec.id()}
                : new long[] {Math.min(b[0], rec.id()), Math.max(b[1], rec.id())});
    }

    // ---- what other services read ----

    public int size() {
        return records.size();
    }

    /** Every message, newest first. */
    public Collection<Rec> newestFirst() {
        return records.descendingMap().values();
    }

    /** Messages with an ID above the given one, oldest first. */
    public Collection<Rec> after(long id) {
        NavigableMap<Long, Rec> tail = records.tailMap(id, false);
        return tail.values();
    }

    public OffsetDateTime oldestTime() {
        Map.Entry<Long, Rec> first = records.firstEntry();
        return first == null ? null : first.getValue().at();
    }

    /** "#channel" as it is named now, or "#channel > thread" for a thread. */
    public String channelLabel(Rec r) {
        GuildChannel channel = null;
        try {
            channel = jda.getGuildChannelById(r.channelId());
        } catch (Exception ex) {
            channel = null;
        }
        if (channel == null) {
            return "#deleted-channel";
        }
        if (channel instanceof ThreadChannel thread) {
            return "#" + thread.getParentChannel().getName() + " > " + thread.getName();
        }
        return "#" + channel.getName();
    }

    /** The author's name as it is now in that server (nickname first), else as recorded. */
    public String authorName(Rec r) {
        Guild guild = jda.getGuildById(r.guildId());
        if (guild != null) {
            Member m = guild.getMemberById(r.userId());
            if (m != null) {
                return m.getNickname() != null && !m.getNickname().isBlank() ? m.getNickname() : r.author();
            }
        }
        return r.author();
    }

    /**
     * One line for a message: time, who, text, file names. Long text is cut to {@code textLimit}
     * characters (0 = never) with a note of how much was left out. The message ID is added when
     * {@code withId} is set or the message has files, since the ID is what opens them.
     */
    public String render(Rec r, int textLimit, boolean withId) {
        String text = r.content().isBlank() ? (r.files().isEmpty() ? "(no text)" : "") : r.content();
        if (textLimit > 0 && text.length() > textLimit) {
            text = text.substring(0, textLimit) + " ...(+" + (text.length() - textLimit) + " chars)";
        }
        StringBuilder sb = new StringBuilder("- ").append(compact.time(r.at())).append("  ")
                .append(authorName(r)).append(r.bot() ? " [bot]" : "").append(": ").append(text.replace("\n", "\n    "));
        if (r.edited()) {
            sb.append(" (edited)");
        }
        for (String f : r.files()) {
            sb.append(" [file: ").append(f).append("]");
        }
        if (withId || !r.files().isEmpty()) {
            sb.append(" (id ").append(Long.toUnsignedString(r.id())).append(")");
        }
        return sb.toString();
    }

    // ---- filling gaps and history ----

    private List<GuildMessageChannel> readableChannels(Guild guild) {
        List<GuildMessageChannel> out = new ArrayList<>();
        List<GuildMessageChannel> all = new ArrayList<>();
        all.addAll(guild.getTextChannels());
        all.addAll(guild.getNewsChannels());
        all.addAll(guild.getThreadChannels());
        for (GuildMessageChannel c : all) {
            if (!excludedChannels.contains(c.getId())
                    && guild.getSelfMember().hasPermission(c, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY)) {
                out.add(c);
            }
        }
        return out;
    }

    /** Completes once the catch-up after a restart is done, with the messages that were posted while the bot was down. */
    private final java.util.concurrent.CompletableFuture<List<Message>> startupGap = new java.util.concurrent.CompletableFuture<>();
    private static final int MAX_GAP_MESSAGES = 500;

    /** The messages posted while the bot was down, oldest first per channel, once the catch-up has run. */
    public java.util.concurrent.CompletableFuture<List<Message>> startupGap() {
        return startupGap;
    }

    /** After a restart: fetch whatever was posted while the bot was down, for channels already on record. */
    private void syncRecent() {
        int added = 0;
        List<Message> missed = new ArrayList<>();
        try {
            for (Guild guild : jda.getGuilds()) {
                for (GuildMessageChannel channel : readableChannels(guild)) {
                    long[] b = bounds.get(channel.getId());
                    if (b == null) {
                        continue; // never archived: history comes from backfill_channel_archive
                    }
                    long latest = channel.getLatestMessageIdLong();
                    if (latest != 0 && Long.compareUnsigned(latest, b[1]) <= 0) {
                        continue;
                    }
                    long cursor = b[1];
                    for (int page = 0; page < 20; page++) {
                        List<Message> got = channel.getHistoryAfter(Long.toUnsignedString(cursor), 100).complete().getRetrievedHistory();
                        if (got.isEmpty()) {
                            break;
                        }
                        List<Message> oldestFirst = new ArrayList<>(got);
                        oldestFirst.sort((x, y) -> Long.compareUnsigned(x.getIdLong(), y.getIdLong()));
                        for (Message m : oldestFirst) {
                            if (store(m, false)) {
                                added++;
                                if (missed.size() < MAX_GAP_MESSAGES) {
                                    missed.add(m);
                                }
                            }
                            cursor = Math.max(cursor, m.getIdLong());
                        }
                        if (got.size() < 100) {
                            break;
                        }
                    }
                }
            }
            if (added > 0) {
                System.out.println("Channel archive: caught up " + added + " message(s) posted while the bot was down");
            }
        } catch (Exception ex) {
            System.err.println("Channel archive: catch-up after restart stopped early: " + ex.getMessage());
        } finally {
            startupGap.complete(missed);
        }
    }

    @Tool(name = "backfill_channel_archive", description = "Copy older channel history from Discord into the bot's archive so search_all and catch_up can use it. The archive records every channel message from the day it was switched on; this fills in what came before, newest to oldest. Give guildId to work through that server's channels, or channelId for one channel. Each call runs for up to about 40 seconds and reports per channel whether it reached the beginning; call again until it says everything is complete. Safe to repeat. Reads only, posts nothing.", resultConverter = RawTextResult.class)
    public String backfillChannelArchive(@ToolParam(description = "Server whose channels to backfill", required = false) String guildId,
                                         @ToolParam(description = "Backfill only this channel or thread", required = false) String channelId) {
        List<GuildMessageChannel> targets = new ArrayList<>();
        if (channelId != null && !channelId.isBlank()) {
            GuildMessageChannel c = jda.getChannelById(GuildMessageChannel.class, channelId.trim());
            if (c == null) {
                throw new IllegalArgumentException("Channel not found by channelId");
            }
            targets.add(c);
        } else if (guildId != null && !guildId.isBlank()) {
            Guild guild = jda.getGuildById(guildId.trim());
            if (guild == null) {
                throw new IllegalArgumentException("Server not found by guildId");
            }
            targets.addAll(readableChannels(guild));
        } else {
            throw new IllegalArgumentException("Give guildId or channelId");
        }
        long deadline = System.currentTimeMillis() + 40_000;
        int added = 0;
        int finished = 0;
        List<String> lines = new ArrayList<>();
        List<String> waiting = new ArrayList<>();
        for (GuildMessageChannel channel : targets) {
            if (complete.contains(channel.getId())) {
                finished++;
                continue;
            }
            if (System.currentTimeMillis() >= deadline) {
                waiting.add("#" + channel.getName());
                continue;
            }
            int here = 0;
            boolean reachedStart = false;
            try {
                while (System.currentTimeMillis() < deadline) {
                    long[] b = bounds.get(channel.getId());
                    List<Message> page = b == null
                            ? channel.getHistory().retrievePast(100).complete()
                            : channel.getHistoryBefore(Long.toUnsignedString(b[0]), 100).complete().getRetrievedHistory();
                    if (page.isEmpty()) {
                        reachedStart = true;
                        break;
                    }
                    for (Message m : page) {
                        if (store(m, false)) {
                            here++;
                        }
                    }
                    if (page.size() < 100) {
                        reachedStart = true;
                        break;
                    }
                }
            } catch (Exception ex) {
                lines.add("- #" + channel.getName() + ": could not read (" + ex.getMessage() + ")");
                continue;
            }
            added += here;
            if (reachedStart) {
                complete.add(channel.getId());
                finished++;
            }
            if (here > 0 || !reachedStart) {
                lines.add("- #" + channel.getName() + ": +" + here + (reachedStart ? ", complete" : ", more remains"));
            }
        }
        boolean done = finished == targets.size();
        return "Backfill added " + added + " message(s); " + finished + " of " + targets.size() + " channel(s) complete. Archive now holds "
                + records.size() + " message(s)." + (lines.isEmpty() ? "" : "\n" + String.join("\n", lines))
                + (waiting.isEmpty() ? "" : "\nNot started yet: " + String.join(", ", waiting))
                + (done ? "\nEverything requested is complete." : "\nCall again to continue.");
    }

    // ---- persistence: one message per line, tab-separated, free text base64; a later line for the same ID wins; "D <id>" deletes ----

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString((s == null ? "" : s).getBytes(StandardCharsets.UTF_8));
    }

    private static String unb64(String s) {
        return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }

    private static String line(Rec r) {
        return Long.toUnsignedString(r.id()) + "\t" + r.guildId() + "\t" + r.channelId() + "\t" + (r.parentId() == null ? "-" : r.parentId())
                + "\t" + r.userId() + "\t" + b64(r.author()) + "\t" + (r.bot() ? "1" : "0") + "\t" + r.at() + "\t" + b64(r.content())
                + "\t" + b64(String.join("\n", r.files())) + "\t" + (r.edited() ? "1" : "0");
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try (BufferedReader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                linesInFile++;
                try {
                    String[] f = line.split("\t", -1);
                    if (f[0].equals("D") && f.length >= 2) {
                        records.remove(Long.parseUnsignedLong(f[1]));
                        continue;
                    }
                    if (f.length < 11) {
                        continue;
                    }
                    String files = unb64(f[9]);
                    Rec rec = new Rec(Long.parseUnsignedLong(f[0]), f[1], f[2], f[3].equals("-") ? null : f[3], f[4], unb64(f[5]),
                            "1".equals(f[6]), OffsetDateTime.parse(f[7]), unb64(f[8]),
                            files.isEmpty() ? List.of() : Arrays.asList(files.split("\n")), "1".equals(f[10]));
                    records.put(rec.id(), rec);
                } catch (Exception ex) {
                    // one damaged line must not cost the rest of the archive
                }
            }
        } catch (Exception ex) {
            System.err.println("Could not load the channel archive from " + file + ": " + ex.getMessage());
        }
        for (Rec r : records.values()) {
            noteBounds(r);
        }
    }

    private void appendLine(String line) {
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
                Files.write(file, List.of(line), StandardCharsets.UTF_8, StandardOpenOption.APPEND);
                linesInFile++;
            } catch (Exception ex) {
                System.err.println("Could not write to the channel archive " + file + ": " + ex.getMessage());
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
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.write(tmp, lines, StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                linesInFile = records.size();
            } catch (Exception ex) {
                System.err.println("Could not rewrite the channel archive " + file + ": " + ex.getMessage());
            }
        }
    }
}
