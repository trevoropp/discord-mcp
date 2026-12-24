package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.events.message.react.MessageReactionAddEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Answers computed by the bot from its own records, at no token cost to produce.
 *
 * {@code list_unanswered} finds conversations that ended on a team member's message with nobody
 * responding: the last message in a watched channel, or the last DM, is theirs and has sat for a
 * while. A reaction from the bot counts as a response. It is a list of things worth a look, not a
 * verdict: some messages simply need no answer.
 *
 * {@code daily_brief} is a per-server summary of the last day: how much was said and where, who
 * was most active, files posted, safety-keyword hits, people who joined or left, DMs in and out,
 * and what is still waiting.
 */
@Service
public class InsightsService extends ListenerAdapter {

    private static final int MAX_ACKED = 20_000;

    private final JDA jda;
    private final CompactFormatter compact;
    private final ChannelArchiveService archive;
    private final DmArchiveService dmArchive;
    private final DmInboxService inbox;
    private final Path ackFile;
    /** Messages the bot reacted to: an acknowledgement, so they are not "unanswered". */
    private final Set<String> acked = new LinkedHashSet<>();
    /** Messages the bot only reacted to with the eyes emoji: seen, but still waiting on an answer. */
    private final Set<String> seen = new LinkedHashSet<>();
    private static final String EYES = "\uD83D\uDC40";
    private static final String SEEN_MARK = "\tseen";

    public InsightsService(JDA jda,
                           CompactFormatter compact,
                           ChannelArchiveService archive,
                           DmArchiveService dmArchive,
                           DmInboxService inbox,
                           @Value("${INBOX_FILE:}") String inboxFilePath) {
        this.jda = jda;
        this.compact = compact;
        this.archive = archive;
        this.dmArchive = dmArchive;
        this.inbox = inbox;
        this.ackFile = inboxFilePath == null || inboxFilePath.isBlank() ? null
                : Path.of(inboxFilePath.trim()).resolveSibling("bot-reactions.txt");
        if (ackFile != null && Files.exists(ackFile)) {
            try {
                List<String> lines = Files.readAllLines(ackFile, StandardCharsets.UTF_8);
                for (String line : lines.subList(Math.max(0, lines.size() - MAX_ACKED), lines.size())) {
                    if (line.isBlank()) {
                        continue;
                    }
                    if (line.endsWith(SEEN_MARK)) {
                        String id = line.substring(0, line.length() - SEEN_MARK.length()).trim();
                        if (!acked.contains(id)) {
                            seen.add(id);
                        }
                    } else {
                        acked.add(line.trim());
                        seen.remove(line.trim());
                    }
                }
                if (lines.size() > MAX_ACKED * 2) {
                    List<String> compacted = new ArrayList<>(acked);
                    seen.forEach(id -> compacted.add(id + SEEN_MARK));
                    Files.write(ackFile, compacted, StandardCharsets.UTF_8);
                }
            } catch (Exception ex) {
                System.err.println("Could not load bot reactions: " + ex.getMessage());
            }
        }
        dmArchive.setReactionState(this::reactionState);
        jda.addEventListener(this);
    }

    /** 0 = the bot has not reacted to this message, 1 = only the eyes emoji (seen, still open), 2 = answered with a reaction. */
    public int reactionState(String messageId) {
        synchronized (acked) {
            return acked.contains(messageId) ? 2 : seen.contains(messageId) ? 1 : 0;
        }
    }

    @Override
    public void onMessageReactionAdd(MessageReactionAddEvent event) {
        if (event.getUserIdLong() != jda.getSelfUser().getIdLong()) {
            return;
        }
        boolean eyes = false;
        try {
            eyes = EYES.equals(event.getEmoji().getName());
        } catch (Exception ex) {
            // an emoji that cannot be read counts as an ordinary reaction
        }
        noteBotReaction(event.getMessageId(), eyes);
    }

    /** Records a reaction by the bot: the eyes emoji marks a message as seen, any other reaction as answered. */
    void noteBotReaction(String messageId, boolean eyes) {
        String line;
        synchronized (acked) {
            if (eyes) {
                if (acked.contains(messageId) || !seen.add(messageId)) {
                    return;
                }
                if (seen.size() > MAX_ACKED) {
                    seen.remove(seen.iterator().next());
                }
                line = messageId + SEEN_MARK;
            } else {
                seen.remove(messageId);
                if (!acked.add(messageId)) {
                    return;
                }
                if (acked.size() > MAX_ACKED) {
                    acked.remove(acked.iterator().next());
                }
                line = messageId;
            }
        }
        if (ackFile != null) {
            try {
                Files.write(ackFile, List.of(line), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (Exception ex) {
                // losing one acknowledgement only makes a message show as unanswered
            }
        }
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

    private Guild guild(String guildId) {
        if (guildId == null || guildId.isBlank()) {
            throw new IllegalArgumentException("guildId cannot be empty");
        }
        Guild g = jda.getGuildById(guildId.trim());
        if (g == null) {
            throw new IllegalArgumentException("Server not found by guildId");
        }
        return g;
    }

    /** Channel conversations in this server that ended on a person's message nobody responded to. */
    private List<ChannelArchiveService.Rec> openTails(Guild g, OffsetDateTime since, OffsetDateTime olderThan, boolean everyChannel) {
        Map<String, ChannelArchiveService.Rec> latest = new LinkedHashMap<>();
        for (ChannelArchiveService.Rec r : archive.newestFirst()) {
            if (r.at().isBefore(since)) {
                break;
            }
            if (r.guildId().equals(g.getId())) {
                latest.putIfAbsent(r.channelId(), r);
            }
        }
        List<ChannelArchiveService.Rec> out = new ArrayList<>();
        for (ChannelArchiveService.Rec r : latest.values()) {
            if (r.bot() || r.at().isAfter(olderThan)) {
                continue;
            }
            boolean watched = inbox.watchMode(r.channelId()) != null || (r.parentId() != null && inbox.watchMode(r.parentId()) != null);
            if (!everyChannel && !watched) {
                continue;
            }
            synchronized (acked) {
                if (acked.contains(Long.toUnsignedString(r.id()))) {
                    continue;
                }
            }
            if (DmInboxService.isAckOnly(r.content(), !r.files().isEmpty())) {
                continue; // "ok", "thanks": the end of a conversation, not a loose end
            }
            out.add(r);
        }
        return out;
    }

    /** DM conversations with this server's members that end on the person's message, leaving out a closing "ok" or "thanks". */
    private List<String[]> waitingDms(Guild g, OffsetDateTime since, OffsetDateTime olderThan) {
        List<String[]> out = new ArrayList<>();
        for (String[] d : dmArchive.waitingDms(since, olderThan, g)) {
            if (!d[3].equals("(attachment)") && DmInboxService.isAckOnly(d[3], false)) {
                continue;
            }
            int reaction = reactionState(d[4]);
            if (reaction == 2) {
                continue; // the bot answered with a reaction
            }
            if (reaction == 1) {
                d[3] = "[seen, eyes reaction, no answer yet] " + d[3];
            }
            try {
                Member member = g.getMemberById(d[0]);
                if (member != null) {
                    d[1] = member.getEffectiveName();
                }
            } catch (Exception ex) {
                // keep the name from the archive
            }
            out.add(d);
        }
        return out;
    }

    @Tool(name = "list_unanswered", description = "Find what may have slipped through: conversations in a server that ended on a team member's message with no one responding. It lists each watched channel whose latest message is from a person (not the bot), has sat for at least olderThanMinutes (default 30) within the last withinHours (default 24), and has no reaction from the bot; and each DM conversation whose latest message is from the person and has no reaction from the bot. A reaction from the bot counts as the answer (a thumbs up, a check mark), in channels and in DMs; the eyes emoji is the exception: it means seen and still open, so the message stays on the list, marked as seen. A closing 'ok' or 'thanks' is not counted. These are things worth a look, not proof something was missed. Give guildId; allChannels=true includes channels that are not watched. Use it in a sweep or before a digest, and react or reply to what needs it.", resultConverter = RawTextResult.class)
    public String listUnanswered(@ToolParam(description = "Server to check") String guildId,
                                 @ToolParam(description = "Only messages at least this many minutes old (default 30)", required = false) String olderThanMinutes,
                                 @ToolParam(description = "Look back this many hours (default 24, max 168)", required = false) String withinHours,
                                 @ToolParam(description = "true = include channels that are not watched", required = false) String allChannels) {
        Guild g = guild(guildId);
        int minutes = number(olderThanMinutes, 30, 1, 10_080, "olderThanMinutes");
        int hours = number(withinHours, 24, 1, 168, "withinHours");
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime since = now.minusHours(hours);
        OffsetDateTime olderThan = now.minusMinutes(minutes);
        StringBuilder out = new StringBuilder();
        List<ChannelArchiveService.Rec> tails = openTails(g, since, olderThan, "true".equalsIgnoreCase(allChannels));
        for (ChannelArchiveService.Rec r : tails) {
            out.append("- ").append(archive.channelLabel(r)).append(" (").append(r.channelId()).append("): ")
               .append(reactionState(Long.toUnsignedString(r.id())) == 1 ? "[seen, eyes reaction, no answer yet] " : "")
               .append(archive.render(r, 220, true).substring(2)).append("\n");
        }
        List<String[]> dms = waitingDms(g, since, olderThan);
        for (String[] d : dms) {
            String text = d[3].length() > 220 ? d[3].substring(0, 220) + "..." : d[3];
            out.append("- DM from ").append(d[1]).append(" (").append(d[0]).append("), ").append(d[2]).append(": ")
               .append(text.replace("\n", " ")).append("\n");
        }
        if (out.length() == 0) {
            return "Nothing waiting in " + g.getName() + ": every watched channel and DM from the last " + hours
                    + " hour(s) ends with a response, a bot reaction, or a closing thanks.";
        }
        return g.getName() + ": " + tails.size() + " channel conversation(s) and " + dms.size()
                + " DM(s) end on a person's message, at least " + minutes + " min old:\n" + out
                + "(times " + compact.zone().getId() + ")";
    }

    @Tool(name = "daily_brief", description = "A summary of one server's last day, computed by the bot from its own records: how many messages and where, the most active people, files posted, messages that matched a safety keyword, who joined or left, DMs received and sent, and how many conversations are still waiting on a response. Give guildId; hours changes the window (default 24, max 168). Start a digest or a morning check from this instead of reading the channels, then use search_all or catch_up for the parts that need detail.", resultConverter = RawTextResult.class)
    public String dailyBrief(@ToolParam(description = "Server to summarize") String guildId,
                             @ToolParam(description = "Window in hours (default 24, max 168)", required = false) String hours) {
        Guild g = guild(guildId);
        int h = number(hours, 24, 1, 168, "hours");
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime since = now.minusHours(h);
        int people = 0;
        int bots = 0;
        int files = 0;
        Map<String, Integer> byChannel = new LinkedHashMap<>();
        Map<String, Integer> byPerson = new LinkedHashMap<>();
        Map<String, String> personNames = new LinkedHashMap<>();
        List<String> urgent = new ArrayList<>();
        for (ChannelArchiveService.Rec r : archive.newestFirst()) {
            if (r.at().isBefore(since)) {
                break;
            }
            if (!r.guildId().equals(g.getId())) {
                continue;
            }
            byChannel.merge(archive.channelLabel(r), 1, Integer::sum);
            if (r.bot()) {
                bots++;
                continue;
            }
            people++;
            files += r.files().size();
            byPerson.merge(r.userId(), 1, Integer::sum);
            personNames.putIfAbsent(r.userId(), archive.authorName(r));
            String keyword = inbox.urgentKeywordOf(r.content());
            if (keyword != null && urgent.size() < 6) {
                String text = r.content().replace("\n", " ");
                urgent.add(0, "- " + compact.time(r.at()) + " " + archive.channelLabel(r) + " " + archive.authorName(r) + " (\"" + keyword + "\"): "
                        + (text.length() > 160 ? text.substring(0, 160) + "..." : text));
            }
        }
        StringBuilder out = new StringBuilder();
        out.append(g.getName()).append(", last ").append(h).append(" hour(s): ").append(people).append(" message(s) from people, ")
           .append(bots).append(" from bots, ").append(files).append(" file(s) posted.\n");
        if (!byChannel.isEmpty()) {
            out.append("Busiest channels: ");
            out.append(top(byChannel, 8, null)).append("\n");
        }
        if (!byPerson.isEmpty()) {
            out.append("Most active: ").append(top(byPerson, 6, personNames)).append("\n");
        }
        int[] dm = dmArchive.counts(since, g);
        out.append("DMs with this server's members: ").append(dm[0]).append(" received, ").append(dm[1]).append(" sent.\n");
        int days = Math.max(1, (h + 23) / 24);
        int joined = inbox.statCount(g.getId(), "held_member_joined", days);
        int left = inbox.statCount(g.getId(), "held_member_left", days);
        out.append("Members: ").append(g.getMemberCount()).append(" now; about ").append(joined).append(" joined and ").append(left)
           .append(" left (counted by calendar day).\n");
        if (urgent.isEmpty()) {
            out.append("Safety keywords: none matched.\n");
        } else {
            out.append("Safety keyword matches (check these):\n").append(String.join("\n", urgent)).append("\n");
        }
        OffsetDateTime olderThan = now.minusMinutes(30);
        int tails = openTails(g, since, olderThan, false).size();
        int waitingDms = waitingDms(g, since, olderThan).size();
        out.append("Possibly waiting on a response: ").append(tails).append(" channel conversation(s), ").append(waitingDms)
           .append(" DM(s). list_unanswered shows them.\n");
        out.append("(times ").append(compact.zone().getId()).append(")");
        return out.toString();
    }

    private static String top(Map<String, Integer> counts, int n, Map<String, String> names) {
        List<Map.Entry<String, Integer>> sorted = new ArrayList<>(counts.entrySet());
        sorted.sort((a, b) -> b.getValue() - a.getValue());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(n, sorted.size()); i++) {
            String label = names == null ? sorted.get(i).getKey() : names.getOrDefault(sorted.get(i).getKey(), sorted.get(i).getKey());
            sb.append(i == 0 ? "" : ", ").append(label).append(" ").append(sorted.get(i).getValue());
        }
        if (sorted.size() > n) {
            sb.append(", and ").append(sorted.size() - n).append(" more");
        }
        return sb.toString();
    }
}
