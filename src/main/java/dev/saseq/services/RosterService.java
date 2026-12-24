package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Who each Discord account is at work. The roster ties a Discord user ID to the identifiers the
 * business systems use (an Amazon transporter ID, a DoorDash ID, the name on payroll, position,
 * station), so an agent matching a scorecard or a schedule to a person looks the ID up instead of
 * guessing from a name. Roster values are also available as {placeholders} in bulk DMs.
 *
 * {@code person_brief} gathers what the bot knows about one person in a single call: roles in
 * each server, roster fields, saved notes, the latest DMs and the latest channel posts.
 *
 * The roster is for work identifiers only: keys or values that look like an SSN, pay, bank,
 * home address or phone number are refused. Saved next to the DM inbox.
 */
@Service
public class RosterService {

    private static final Pattern FORBIDDEN_KEY = Pattern.compile(
            "ssn|social|salary|wage|pay[ _]?rate|hourly|bank|routing|account|address|phone|(^|_)cell|mobile|dob|birth", Pattern.CASE_INSENSITIVE);
    private static final Pattern SSN = Pattern.compile("\\b\\d{3}-\\d{2}-\\d{4}\\b");

    private final JDA jda;
    private final CompactFormatter compact;
    private final DmInboxService inbox;
    private final PersonNotesService notes;
    private final DmArchiveService dmArchive;
    private final ChannelArchiveService archive;
    private final Path file;
    /** user ID -> field name (lower case) -> value. */
    private final Map<String, Map<String, String>> roster = new ConcurrentHashMap<>();

    public RosterService(JDA jda,
                         CompactFormatter compact,
                         PersonNotesService notes,
                         DmArchiveService dmArchive,
                         ChannelArchiveService archive,
                         DmInboxService inbox,
                         @Value("${INBOX_FILE:}") String inboxFilePath) {
        this.jda = jda;
        this.compact = compact;
        this.notes = notes;
        this.dmArchive = dmArchive;
        this.archive = archive;
        this.file = inboxFilePath == null || inboxFilePath.isBlank() ? null
                : Path.of(inboxFilePath.trim()).resolveSibling("roster.txt");
        load();
        this.inbox = inbox;
        inbox.setRosterProvider(this::fieldsOf);
        System.out.println("Roster: " + roster.size() + " person(s) on record");
    }

    /** The person's roster fields (lower-case names), empty when there are none. */
    public Map<String, String> fieldsOf(String userId) {
        Map<String, String> f = roster.get(userId);
        return f == null ? Map.of() : new LinkedHashMap<>(f);
    }

    /** Parses "key=value; key=value" (or commas, or new lines) and rejects what the roster must not hold. */
    static Map<String, String> parseFields(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        for (String part : raw.split("[;\\n]|,(?=\\s*[A-Za-z0-9_ ]+=)")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq).trim().toLowerCase().replaceAll("\\s+", "_");
            String value = part.substring(eq + 1).trim();
            if (key.isEmpty() || key.length() > 40 || !key.matches("[a-z0-9_]+")) {
                throw new IllegalArgumentException("Field names use letters, digits and underscores (got '" + part.substring(0, eq).trim() + "')");
            }
            if (FORBIDDEN_KEY.matcher(key).find() || SSN.matcher(value).find()) {
                throw new IllegalArgumentException("The roster holds work identifiers only, not SSNs, pay, bank details, addresses or phone numbers (field '" + key + "')");
            }
            if (value.length() > 200) {
                throw new IllegalArgumentException("Value of '" + key + "' is too long (200 characters at most)");
            }
            out.put(key, value);
        }
        return out;
    }

    @Tool(name = "set_roster", description = "Record who a Discord account is at work, so people are matched by ID instead of by guessing from names. Give the userId and fields as 'name=value; name=value', for example transporter_id=A1B2C3; payroll_name=Kristan Fernandez; position=Driver; station=DHI2. A field with an empty value is removed. Use the same field names for everyone in a business so lookups and bulk-DM placeholders work. Work identifiers only: SSNs, pay, bank details, home addresses and phone numbers are refused. To load many people at once, pass rows instead: one person per line as 'userId | name=value; name=value'. Two fields change what the bot does: a status (or employment_status) of terminated, termed, resigned, separated, offboarded, former or DoNotContact, or do_not_dm=yes, stops DMs to that person from every agent (bulk sends skip them; a single DM needs overrideBlock with a reason).", resultConverter = RawTextResult.class)
    public String setRoster(@ToolParam(description = "Discord user ID (omit when using rows)", required = false) String userId,
                            @ToolParam(description = "Fields for that person: name=value; name=value", required = false) String fields,
                            @ToolParam(description = "Many people: one per line as 'userId | name=value; name=value'", required = false) String rows) {
        int people = 0;
        int changed = 0;
        List<String[]> work = new ArrayList<>();
        if (rows != null && !rows.isBlank()) {
            for (String line : rows.split("\n")) {
                if (line.isBlank()) {
                    continue;
                }
                int bar = line.indexOf('|');
                if (bar <= 0) {
                    throw new IllegalArgumentException("Each row is 'userId | name=value; name=value' (got '" + line.trim() + "')");
                }
                work.add(new String[] {line.substring(0, bar).trim(), line.substring(bar + 1)});
            }
        } else if (userId != null && !userId.isBlank()) {
            work.add(new String[] {userId.trim(), fields});
        } else {
            throw new IllegalArgumentException("Give userId with fields, or rows");
        }
        // Validate everything before changing anything.
        List<Map<String, String>> parsed = new ArrayList<>();
        for (String[] w : work) {
            if (!w[0].matches("\\d{15,22}")) {
                throw new IllegalArgumentException("'" + w[0] + "' is not a Discord user ID");
            }
            parsed.add(parseFields(w[1]));
        }
        for (int i = 0; i < work.size(); i++) {
            Map<String, String> current = roster.computeIfAbsent(work.get(i)[0], k -> new LinkedHashMap<>());
            synchronized (current) {
                for (Map.Entry<String, String> e : parsed.get(i).entrySet()) {
                    if (e.getValue().isEmpty()) {
                        if (current.remove(e.getKey()) != null) {
                            changed++;
                        }
                    } else if (!e.getValue().equals(current.put(e.getKey(), e.getValue()))) {
                        changed++;
                    }
                }
            }
            if (current.isEmpty()) {
                roster.remove(work.get(i)[0]);
            }
            people++;
        }
        save();
        return "Roster updated: " + changed + " field(s) changed for " + people + " person(s). " + roster.size() + " on the roster.";
    }

    @Tool(name = "find_person", description = "Find a person by a work identifier or a name: a transporter ID, a DoorDash ID, a payroll name, or any part of their Discord name or nickname. Returns their Discord user ID, name and roster fields, up to 10 matches. Use it to turn an ID from a scorecard, schedule or report into the right Discord account before messaging anyone.", resultConverter = RawTextResult.class)
    public String findPerson(@ToolParam(description = "An identifier or part of a name") String query,
                             @ToolParam(description = "Only people in this server", required = false) String guildId) {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("query cannot be empty");
        }
        String q = query.trim().toLowerCase();
        Guild only = guildId == null || guildId.isBlank() ? null : jda.getGuildById(guildId.trim());
        if (guildId != null && !guildId.isBlank() && only == null) {
            throw new IllegalArgumentException("Server not found by guildId");
        }
        Map<String, String> found = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : roster.entrySet()) {
            for (String v : e.getValue().values()) {
                if (v.toLowerCase().contains(q)) {
                    found.put(e.getKey(), "roster");
                    break;
                }
            }
        }
        for (Guild guild : only == null ? jda.getGuilds() : List.of(only)) {
            for (Member m : guild.getMembers()) {
                User u = m.getUser();
                if (u.getId().equals(q) || u.getName().toLowerCase().contains(q)
                        || (u.getGlobalName() != null && u.getGlobalName().toLowerCase().contains(q))
                        || (m.getNickname() != null && m.getNickname().toLowerCase().contains(q))) {
                    found.putIfAbsent(u.getId(), "name");
                }
            }
        }
        if (only != null) {
            found.keySet().removeIf(id -> only.getMemberById(id) == null);
        }
        if (found.isEmpty()) {
            return "Nobody matches '" + query.trim() + "'.";
        }
        StringBuilder out = new StringBuilder();
        int shown = 0;
        for (String id : found.keySet()) {
            if (shown == 10) {
                out.append("(").append(found.size() - 10).append(" more match; narrow the search)\n");
                break;
            }
            out.append("- ").append(bestName(id, only)).append(" | id ").append(id);
            Map<String, String> f = roster.get(id);
            if (f != null && !f.isEmpty()) {
                out.append(" | ").append(f.entrySet().stream().map(x -> x.getKey() + "=" + x.getValue()).collect(Collectors.joining("; ")));
            }
            out.append("\n");
            shown++;
        }
        return out.toString().stripTrailing();
    }

    @Tool(name = "person_brief", description = "Everything the bot knows about one person in a single call, instead of several lookups: who they are in each server (nickname, roles, when they joined), their roster fields, the saved notes about them, their latest DMs with the bot, and their latest posts in channels. Give userId; pass guildId to keep it to one business (that server's roles, notes and posts). Read this before handling anything personal with someone. It also shows how many unprompted DMs the bot has sent them today (all agents together) and says when DMs to them are blocked by the roster.", resultConverter = RawTextResult.class)
    public String personBrief(@ToolParam(description = "Discord user ID") String userId,
                              @ToolParam(description = "Limit to this server", required = false) String guildId) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId cannot be empty");
        }
        String id = userId.trim();
        Guild only = guildId == null || guildId.isBlank() ? null : jda.getGuildById(guildId.trim());
        if (guildId != null && !guildId.isBlank() && only == null) {
            throw new IllegalArgumentException("Server not found by guildId");
        }
        User user = jda.getUserById(id);
        if (user == null) {
            user = jda.retrieveUserById(id).complete();
        }
        StringBuilder out = new StringBuilder();
        out.append(user.getGlobalName() != null ? user.getGlobalName() : user.getName()).append(" | id ").append(id)
           .append(" | username ").append(user.getName()).append(user.isBot() ? " | BOT" : "").append("\n");
        for (Guild guild : only == null ? jda.getGuilds() : List.of(only)) {
            Member m = guild.getMemberById(id);
            if (m == null) {
                continue;
            }
            out.append("- ").append(guild.getName()).append(": ")
               .append(m.getNickname() == null ? "" : "nickname " + m.getNickname() + "; ")
               .append(m.getRoles().isEmpty() ? "no roles" : m.getRoles().stream().map(Role::getName).collect(Collectors.joining(", ")))
               .append(m.isOwner() ? "; server owner" : "")
               .append(m.hasTimeJoined() ? "; joined " + m.getTimeJoined().toLocalDate() : "").append("\n");
        }
        Map<String, String> f = roster.get(id);
        if (f != null && !f.isEmpty()) {
            out.append("Roster: ").append(f.entrySet().stream().map(x -> x.getKey() + "=" + x.getValue()).collect(Collectors.joining("; "))).append("\n");
        }
        List<String> saved = only == null ? List.of() : notes.notesFor(id, only.getId(), 10);
        if (only == null) {
            String all = notes.getPersonNotes(id, null);
            if (!all.startsWith("No notes")) {
                out.append("Notes:\n").append(all).append("\n");
            }
        } else if (!saved.isEmpty()) {
            out.append("Notes:\n");
            for (String n : saved) {
                out.append("- ").append(n).append("\n");
            }
        }
        String blockedBy = OutreachRules.blockedBy(f);
        if (blockedBy != null) {
            out.append("DMs to this person are blocked (").append(blockedBy).append("); a single DM needs overrideBlock with a reason.\n");
        }
        try {
            String clockGuild = only != null ? only.getId() : inbox.dmRouteGuildId(user);
            long now = System.currentTimeMillis();
            List<ContactLedger.Contact> today = inbox.contacts().contactsSince(id, inbox.settings().startOfDay(clockGuild, now));
            if (!today.isEmpty()) {
                ContactLedger.Contact last = today.get(today.size() - 1);
                out.append("Unprompted DMs from the bot today: ").append(today.size()).append(" (latest ")
                   .append(compact.time(java.time.OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(last.at()), java.time.ZoneOffset.UTC)))
                   .append(last.owner().isEmpty() ? "" : " by " + last.owner()).append(")\n");
            } else {
                out.append("Unprompted DMs from the bot today: 0\n");
            }
        } catch (Exception ex) {
            // the brief is still useful without the count
        }
        List<Map.Entry<Long, String>> dms = dmArchive.conversation(id, 0, 5);
        if (!dms.isEmpty()) {
            out.append("Latest DMs:\n");
            for (Map.Entry<Long, String> e : dms) {
                String line = e.getValue();
                out.append(line.length() > 260 ? line.substring(0, 260) + "..." : line).append("\n");
            }
        }
        List<String> posts = new ArrayList<>();
        int inThirtyDays = 0;
        OffsetDateTime monthAgo = OffsetDateTime.now().minusDays(30);
        for (ChannelArchiveService.Rec r : archive.newestFirst()) {
            if (r.at().isBefore(monthAgo)) {
                break;
            }
            if (!r.userId().equals(id) || (only != null && !only.getId().equals(r.guildId()))) {
                continue;
            }
            inThirtyDays++;
            if (posts.size() < 5) {
                posts.add(0, archive.channelLabel(r) + " " + archive.render(r, 160, false).substring(2));
            }
        }
        if (!posts.isEmpty()) {
            out.append("Latest posts:\n");
            for (String p : posts) {
                out.append("- ").append(p).append("\n");
            }
        }
        out.append("(").append(inThirtyDays).append(" channel message(s) in the last 30 days; times ").append(compact.zone().getId()).append(")");
        return out.toString();
    }

    private String bestName(String userId, Guild guild) {
        for (Guild g : guild == null ? jda.getGuilds() : List.of(guild)) {
            Member m = g.getMemberById(userId);
            if (m != null) {
                return m.getNickname() != null && !m.getNickname().isBlank() ? m.getNickname()
                        : m.getUser().getGlobalName() != null ? m.getUser().getGlobalName() : m.getUser().getName();
            }
        }
        User u = jda.getUserById(userId);
        return u == null ? "(not in a server)" : (u.getGlobalName() != null ? u.getGlobalName() : u.getName());
    }

    // ---- persistence: userId, then base64 of "name=value" lines ----

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] f = line.split("\t");
                if (f.length != 2) {
                    continue;
                }
                Map<String, String> fields = new LinkedHashMap<>();
                for (String entry : new String(Base64.getDecoder().decode(f[1]), StandardCharsets.UTF_8).split("\n")) {
                    int eq = entry.indexOf('=');
                    if (eq > 0) {
                        fields.put(entry.substring(0, eq), entry.substring(eq + 1));
                    }
                }
                if (!fields.isEmpty()) {
                    roster.put(f[0], fields);
                }
            }
        } catch (Exception ex) {
            System.err.println("Could not load the roster from " + file + ": " + ex.getMessage());
        }
    }

    private synchronized void save() {
        if (file == null) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>();
            for (Map.Entry<String, Map<String, String>> e : roster.entrySet()) {
                String body = e.getValue().entrySet().stream().map(x -> x.getKey() + "=" + x.getValue()).collect(Collectors.joining("\n"));
                lines.add(e.getKey() + "\t" + Base64.getEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8)));
            }
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save the roster to " + file + ": " + ex.getMessage());
        }
    }
}
