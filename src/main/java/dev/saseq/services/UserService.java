package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.utils.FileUpload;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class UserService {

    private final JDA jda;
    private final CompactFormatter compact;
    private final DmInboxService dmInbox;
    private final AttachmentFetcher attachments;

    @Value("${DISCORD_GUILD_ID:}")
    private String defaultGuildId;

    private final RosterService roster;
    private final CampaignService campaigns;
    private final DmGate gate;

    public UserService(JDA jda, CompactFormatter compact, DmInboxService dmInbox, AttachmentFetcher attachments,
                       RosterService roster, CampaignService campaigns, DmGate gate) {
        this.jda = jda;
        this.compact = compact;
        this.dmInbox = dmInbox;
        this.attachments = attachments;
        this.roster = roster;
        this.campaigns = campaigns;
        this.gate = gate;
    }

    /** The checks every outgoing DM passes; other services that DM people use the same ones. */
    public DmGate gate() {
        return gate;
    }

    private String resolveGuildId(String guildId) {
        if ((guildId == null || guildId.isEmpty()) && defaultGuildId != null && !defaultGuildId.isEmpty()) {
            return defaultGuildId;
        }
        return guildId;
    }

    private Guild requireGuild(String guildId) {
        guildId = resolveGuildId(guildId);
        if (guildId == null || guildId.isEmpty()) {
            throw new IllegalArgumentException("guildId cannot be null");
        }
        Guild guild = jda.getGuildById(guildId);
        if (guild == null) {
            throw new IllegalArgumentException("Discord server not found by guildId");
        }
        return guild;
    }

    /**
     * Returns every member of the guild. Asks Discord for the full list; falls back to the local cache on failure.
     */
    private List<Member> loadAllMembers(Guild guild) {
        try {
            return guild.loadMembers().get();
        } catch (Exception ex) {
            return guild.getMembers();
        }
    }

    static String describeMember(Member m) {
        User u = m.getUser();
        String nickname = m.getNickname();
        String globalName = u.getGlobalName();
        return String.format("ID: %s | mention: <@%s> | username: %s | display name: %s | server nickname: %s%s",
                u.getId(), u.getId(), u.getName(),
                globalName != null ? globalName : "(none)",
                nickname != null ? nickname : "(none)",
                u.isBot() ? " | BOT" : "");
    }

    private static boolean nameMatches(Member m, String query, boolean exact) {
        String q = query.toLowerCase();
        for (String candidate : new String[]{m.getUser().getName(), m.getUser().getGlobalName(), m.getNickname()}) {
            if (candidate == null) continue;
            String c = candidate.toLowerCase();
            if (exact ? c.equals(q) : c.contains(q)) return true;
        }
        return false;
    }

    /**
     * Finds members by username, display name or server nickname and returns their IDs and names.
     */
    @Tool(name = "get_user_id_by_name", description = "Find a Discord member by username, display name, or server nickname (case-insensitive; partial matches allowed). Returns user ID, username, display name and server nickname for each match. Ping a user with <@id>.", resultConverter = RawTextResult.class)
    public String getUserIdByName(
            @ToolParam(description = "Username, display name, or server nickname (full or partial)") String username,
            @ToolParam(description = "Discord server ID", required = false) String guildId) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("username cannot be null");
        }
        Guild guild = requireGuild(guildId);
        String query = username.trim();
        if (query.startsWith("@")) {
            query = query.substring(1);
        }
        int hash = query.lastIndexOf('#');
        if (hash > 0 && query.substring(hash + 1).matches("\\d{1,4}")) {
            query = query.substring(0, hash);
        }
        final String q = query;
        List<Member> all = loadAllMembers(guild);
        List<Member> matches = all.stream().filter(m -> nameMatches(m, q, true)).toList();
        if (matches.isEmpty()) {
            matches = all.stream().filter(m -> nameMatches(m, q, false)).toList();
        }
        if (matches.isEmpty()) {
            throw new IllegalArgumentException("No member found matching '" + username + "' (checked username, display name and server nickname of " + all.size() + " members)");
        }
        int shown = Math.min(matches.size(), 25);
        return "Found " + matches.size() + " member(s) matching '" + username + "'" + (matches.size() > shown ? " (showing first " + shown + ")" : "") + ":\n"
                + matches.stream().limit(shown).map(m -> "- " + describeMember(m)).collect(Collectors.joining("\n"));
    }

    /**
     * Lists all members of a guild with IDs, usernames, display names and nicknames.
     */
    @Tool(name = "list_members", description = "List all members of a server with user ID, username, display name and server nickname. Use it to build a name-to-ID roster. Paginated: 200 per page by default.", resultConverter = RawTextResult.class)
    public String listMembers(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Page number starting at 1 (default 1)", required = false) String page,
            @ToolParam(description = "Members per page, 1-500 (default 200)", required = false) String pageSize,
            @ToolParam(description = "Include bot accounts: true or false (default false)", required = false) String includeBots) {
        Guild guild = requireGuild(guildId);
        int size = parseIntInRange(pageSize, 200, 1, 500, "pageSize");
        int pageNumber = parseIntInRange(page, 1, 1, Integer.MAX_VALUE, "page");
        boolean bots = "true".equalsIgnoreCase(includeBots);
        List<Member> members = loadAllMembers(guild).stream()
                .filter(m -> bots || !m.getUser().isBot())
                .sorted(java.util.Comparator.comparing(m -> m.getEffectiveName().toLowerCase()))
                .toList();
        int totalPages = Math.max(1, (int) Math.ceil(members.size() / (double) size));
        if (pageNumber > totalPages) {
            throw new IllegalArgumentException("page " + pageNumber + " is past the last page (" + totalPages + ")");
        }
        int from = (pageNumber - 1) * size;
        int to = Math.min(members.size(), from + size);
        return "Server: " + guild.getName() + " | " + members.size() + " members | page " + pageNumber + " of " + totalPages + "\n"
                + members.subList(from, to).stream().map(m -> "- " + describeMember(m)).collect(Collectors.joining("\n"));
    }

    private int parseIntInRange(String value, int defaultValue, int min, int max, String name) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            if (parsed < min || parsed > max) {
                throw new IllegalArgumentException(name + " is out of range");
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(name + " must be a whole number");
        }
    }

    /**
     * Sends a private message to a specified Discord user.
     *
     * @param userId  The ID of the user to whom the private message will be sent.
     * @param message The content of the private message.
     * @return A confirmation message with a link to the sent message.
     */
    @Tool(name = "send_private_message", description = "Send a private message to a specific user, optionally with file attachments. Give attachmentUrls as comma-separated http(s) URLs (Discord CDN links, Google Drive share links, any public file); the bot downloads each and attaches it, so images preview inline. Up to 10 files, 8 MB each. A Discord message link (for example one returned by store_file) also works and attaches that message's files; unlike a plain Discord file URL it does not expire. To attach a file from your own workspace, send it to the bot first with: curl -sT ./file.png <bot address>/files/file.png, then pass the upload:... value it answers with. If the DM only needs acknowledging, use add_reaction with userId instead of sending a reply. A message over Discord's 2,000 character limit is sent as several messages, split at line breaks, so one call is enough for a long list. The bot keeps track of contacts for every agent together: a DM counts as a reply when the person wrote in the last hour or their latest message is still unanswered; anything else is an unprompted contact, counted per person per day (the result says how many they have had today). maxContacts skips the send when the person has already had that many today. countsAsContact=false is for a message that should not count (a confirmation they asked for, a lead or shop operations message). urgent=true sends now during the server's DM quiet hours and does not count. Without it, an unprompted DM during DM quiet hours (set_wake_options dmQuietHours, off by default) is held and goes out when they end; replies are never held. A person the roster marks as terminated, resigned or do_not_dm is not messaged unless overrideBlock gives a reason. For someone in several servers, the quiet hours and the clock for the daily count are those of the server that handles their DMs (DoorDash, then Amazon, Fleet, Black Sheep); pass guildId to use your own server's instead. The count itself and the roster block are per person, the same in every server.", resultConverter = RawTextResult.class)
    public String sendPrivateMessage(@ToolParam(description = "Discord user ID") String userId,
                                     @ToolParam(description = "Message content (may be empty when attachments are given)", required = false) String message,
                                     @ToolParam(description = "Comma-separated file sources: URLs, Discord message links, or upload:... references", required = false) String attachmentUrls,
                                     @ToolParam(description = "ID of a message in this DM to reply to, the way a person uses Reply", required = false) String replyToMessageId,
                                     @ToolParam(description = "true = no push notification for this message", required = false) String silent,
                                     @ToolParam(description = "true = time-sensitive: send during DM quiet hours, and do not count it as a contact", required = false) String urgent,
                                     @ToolParam(description = "false = do not count this toward the person's unprompted contacts today", required = false) String countsAsContact,
                                     @ToolParam(description = "Do not send if the person has already had this many unprompted DMs today", required = false) String maxContacts,
                                     @ToolParam(description = "Reason for messaging someone the roster marks as terminated, resigned or do_not_dm", required = false) String overrideBlock,
                                     @ToolParam(description = "Your agent name, recorded with the contact", required = false) String owner,
                                     @ToolParam(description = "Your server: its DM quiet hours and clock apply (default: the server that handles this person's DMs)", required = false) String guildId) {
        return sendPrivateMessage(userId, message, attachmentUrls, replyToMessageId, silent,
                DmGate.options(knownGuild(guildId), urgent, countsAsContact, overrideBlock, maxContacts), owner);
    }

    /** A server ID given as an option, checked; null when none was given. */
    private String knownGuild(String guildId) {
        if (guildId == null || guildId.isBlank()) {
            return null;
        }
        if (jda.getGuildById(guildId.trim()) == null) {
            throw new IllegalArgumentException("Server not found by guildId");
        }
        return guildId.trim();
    }

    /** The plain send used inside the bot (approved messages and the like): default options. */
    public String sendPrivateMessage(String userId, String message, String attachmentUrls, String replyToMessageId, String silent) {
        return sendPrivateMessage(userId, message, attachmentUrls, replyToMessageId, silent, DmGate.options(null, null, null, null, null), null);
    }

    public String sendPrivateMessage(String userId, String message, String attachmentUrls, String replyToMessageId, String silent,
                                     DmGate.Options options, String owner) {
        if (userId == null || userId.isEmpty()) {
            throw new IllegalArgumentException("userId cannot be null");
        }
        userId = userId.trim();
        boolean hasText = message != null && !message.isBlank();
        boolean hasFiles = attachmentUrls != null && !attachmentUrls.isBlank();
        if (!hasText && !hasFiles) {
            throw new IllegalArgumentException("message cannot be empty unless attachmentUrls is given");
        }
        List<String> parts = hasText ? MessageSplitter.split(message) : List.of();
        if (parts.size() > MessageSplitter.MAX_PARTS) {
            throw new IllegalArgumentException("The message is " + message.length() + " characters, more than " + MessageSplitter.MAX_PARTS
                    + " Discord messages; shorten it or send it as a file");
        }
        User user = getUserById(userId);
        if (user == null) {
            throw new IllegalArgumentException("User not found by userId");
        }
        String who = compact.bestName(user, null);

        // The checks every outgoing DM passes: roster block, contact cap, DM quiet hours.
        OutreachRules.Verdict verdict = gate.check(userId, options);
        switch (verdict.action()) {
            case BLOCKED -> throw new IllegalArgumentException(gate.blockedText(who, verdict));
            case SKIP_CAP -> {
                return "Not sent: " + gate.capText(who, verdict, options) + ".";
            }
            case HOLD_QUIET -> {
                return gate.hold(userId, options, verdict, message, attachmentUrls, "true".equalsIgnoreCase(silent), null, owner, false);
            }
            default -> { }
        }

        List<FileUpload> files = attachments.fetch(attachmentUrls);
        if (!hasText && files.isEmpty()) {
            throw new IllegalArgumentException("message cannot be empty unless attachmentUrls is given");
        }
        var channel = user.openPrivateChannel().complete();
        Message first = null;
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
            if (i == 0 && replyToMessageId != null && !replyToMessageId.isBlank()) {
                action = action.setMessageReference(replyToMessageId.trim()).failOnInvalidReply(false);
            }
            if ("true".equalsIgnoreCase(silent)) {
                action = action.setSuppressedNotifications(true);
            }
            Message sent = action.complete();
            if (first == null) {
                first = sent;
            }
        }
        // Replying to someone means their pending DMs have been handled.
        dmInbox.markReadFromUser(userId);
        String note = gate.sent(userId, verdict, options, owner);
        return "Message sent successfully" + (parts.size() > 1 ? " as " + parts.size() + " messages (it was over 2,000 characters)" : "")
                + ". Message link: " + first.getJumpUrl() + note;
    }

    private static final int BULK_MAX_RECIPIENTS = 50;
    private static final long BULK_WAIT_MILLIS = 50_000;

    @Tool(name = "send_bulk_private_message", description = "Send a DM to many people in one call instead of one send_private_message per person. Recipients are userIds (comma-separated), everyone holding a role (role = role ID or exact role name, with guildId), and/or rows; bots are skipped and nobody gets it twice. Up to " + BULK_MAX_RECIPIENTS + " recipients per call. Personalize with placeholders in the message: {name} and {first} are filled in for everyone, any roster field works as {field_name}, and rows supplies values per person, one line each as 'userId | route=CX12; time=9:40 AM', used as {route} and {time}. A person with a placeholder that has no value is skipped and reported, never sent a half-filled message. attachmentUrls works as in send_private_message; the files are downloaded once. Returns who received it, who could not be reached and why, and a campaignId: campaign_status with that ID later shows who replied and who has not. Pass dryRun=true to see the recipient list and the first filled-in message without sending anything; do that first for any role-based send. Each DM is still copied to the DM log and the archive. The same checks as send_private_message apply to each person: someone the roster marks as terminated, resigned or do_not_dm is skipped; with maxContacts, anyone who has already had that many unprompted DMs today is skipped; during the server's DM quiet hours the people it would reach unprompted are held and sent when quiet hours end (urgent=true sends now). Skipped and held people are listed in the result and in a dry run. countsAsContact=false sends without counting it as a contact. A message over 2,000 characters is split at line breaks.", resultConverter = RawTextResult.class)
    public String sendBulkPrivateMessage(@ToolParam(description = "Comma-separated user IDs", required = false) String userIds,
                                         @ToolParam(description = "Server used for the role, nicknames, and the clock for quiet hours and the daily count", required = false) String guildId,
                                         @ToolParam(description = "Role ID or exact role name: everyone in guildId holding it is added", required = false) String role,
                                         @ToolParam(description = "Message content; may use {name} and {first}", required = false) String message,
                                         @ToolParam(description = "Comma-separated URLs of files to attach", required = false) String attachmentUrls,
                                         @ToolParam(description = "true = list the recipients and send nothing", required = false) String dryRun,
                                         @ToolParam(description = "Per-person values, one line each: userId | key=value; key=value", required = false) String rows,
                                         @ToolParam(description = "Skip anyone who has already had this many unprompted DMs today, e.g. 2", required = false) String maxContacts,
                                         @ToolParam(description = "true = time-sensitive: send during DM quiet hours, and do not count it as a contact", required = false) String urgent,
                                         @ToolParam(description = "false = do not count this toward people's unprompted contacts today", required = false) String countsAsContact,
                                         @ToolParam(description = "Your agent name, recorded with the contacts", required = false) String owner) {
        return sendBulkPrivateMessage(userIds, guildId, role, message, attachmentUrls, dryRun, rows,
                DmGate.options(guildId, urgent, countsAsContact, null, maxContacts), owner);
    }

    /** The plain bulk send used inside the bot: default options. */
    public String sendBulkPrivateMessage(String userIds, String guildId, String role, String message, String attachmentUrls,
                                         String dryRun, String rows) {
        return sendBulkPrivateMessage(userIds, guildId, role, message, attachmentUrls, dryRun, rows,
                DmGate.options(guildId, null, null, null, null), null);
    }

    public String sendBulkPrivateMessage(String userIds, String guildId, String role, String message, String attachmentUrls,
                                         String dryRun, String rows, DmGate.Options options, String owner) {
        // Per-person values from rows; each row's person is also a recipient.
        java.util.Map<String, java.util.Map<String, String>> rowValues = new java.util.LinkedHashMap<>();
        if (rows != null && !rows.isBlank()) {
            for (String line : rows.split("\n")) {
                if (line.isBlank()) {
                    continue;
                }
                int bar = line.indexOf('|');
                String id = (bar < 0 ? line : line.substring(0, bar)).trim();
                if (!id.matches("\\d{15,22}")) {
                    throw new IllegalArgumentException("Each row starts with a Discord user ID (got '" + id + "')");
                }
                java.util.Map<String, String> values = new java.util.LinkedHashMap<>();
                if (bar >= 0) {
                    for (String part : line.substring(bar + 1).split(";")) {
                        int eq = part.indexOf('=');
                        if (eq > 0) {
                            values.put(part.substring(0, eq).trim().toLowerCase(), part.substring(eq + 1).trim());
                        }
                    }
                }
                rowValues.put(id, values);
            }
            userIds = (userIds == null || userIds.isBlank() ? "" : userIds + ",") + String.join(",", rowValues.keySet());
        }
        Guild guild = null;
        if (guildId != null && !guildId.isBlank()) {
            guild = jda.getGuildById(guildId.trim());
            if (guild == null) {
                throw new IllegalArgumentException("Server not found by guildId");
            }
        }
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        if (userIds != null && !userIds.isBlank()) {
            for (String id : userIds.split("[,\\n]")) {
                if (!id.isBlank()) {
                    ids.add(id.trim());
                }
            }
        }
        if (role != null && !role.isBlank()) {
            if (guild == null) {
                throw new IllegalArgumentException("guildId is required when role is given");
            }
            net.dv8tion.jda.api.entities.Role found = null;
            try {
                found = guild.getRoleById(role.trim());
            } catch (Exception ex) {
                // not an ID: fall through to the name lookup
            }
            if (found == null) {
                List<net.dv8tion.jda.api.entities.Role> byName = guild.getRolesByName(role.trim(), true);
                if (byName.size() > 1) {
                    throw new IllegalArgumentException("More than one role is named '" + role.trim() + "'; pass the role ID");
                }
                found = byName.isEmpty() ? null : byName.get(0);
            }
            if (found == null) {
                throw new IllegalArgumentException("Role not found in " + guild.getName() + ": " + role.trim());
            }
            for (Member m : guild.getMembersWithRoles(found)) {
                if (!m.getUser().isBot()) {
                    ids.add(m.getId());
                }
            }
        }
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("No recipients: give userIds, or role with guildId");
        }
        if (ids.size() > BULK_MAX_RECIPIENTS) {
            throw new IllegalArgumentException(ids.size() + " recipients; the limit is " + BULK_MAX_RECIPIENTS
                    + " per call. Split the list and call again.");
        }
        boolean preview = "true".equalsIgnoreCase(dryRun);
        List<AttachmentFetcher.Fetched> files = preview ? List.of() : attachments.fetchRaw(attachmentUrls);
        boolean hasText = message != null && !message.isBlank();
        if (!preview && !hasText && files.isEmpty()) {
            throw new IllegalArgumentException("message cannot be empty unless attachmentUrls is given");
        }

        // Resolve everyone first so a bad ID is reported before anything is sent.
        java.util.LinkedHashMap<String, User> users = new java.util.LinkedHashMap<>();
        java.util.LinkedHashMap<String, String> names = new java.util.LinkedHashMap<>();
        List<String> problems = new java.util.ArrayList<>();
        long selfId = jda.getSelfUser().getIdLong();
        for (String id : ids) {
            try {
                User user = getUserById(id);
                if (user == null) {
                    user = jda.retrieveUserById(id).complete();
                }
                if (user.isBot() || user.getIdLong() == selfId) {
                    continue;
                }
                users.put(id, user);
                names.put(id, compact.bestName(user, guild));
            } catch (Exception ex) {
                problems.add("- " + id + ": user not found");
            }
        }
        // Fill in each person's message; anyone with a placeholder left empty is not messaged.
        java.util.LinkedHashMap<String, String> texts = new java.util.LinkedHashMap<>();
        if (hasText) {
            for (String id : new java.util.ArrayList<>(users.keySet())) {
                java.util.Map<String, String> values = new java.util.HashMap<>(roster.fieldsOf(id));
                values.putAll(rowValues.getOrDefault(id, java.util.Map.of()));
                String name = names.get(id);
                values.put("name", name == null ? "" : name);
                values.put("first", name == null ? "" : name.trim().split("\\s+")[0]);
                String filled = fill(message, values);
                java.util.regex.Matcher left = PLACEHOLDER.matcher(filled);
                if (left.find()) {
                    problems.add("- " + name + " (" + id + "): no value for " + left.group() + ", not sent");
                    users.remove(id);
                    continue;
                }
                texts.put(id, filled);
            }
        }
        int notFound = problems.size();
        int considered = users.size() + notFound;

        // The checks every outgoing DM passes, per person: roster block, contact cap, DM quiet hours.
        DmGate.Options opts = options.withGuild(guild == null ? null : guild.getId());
        java.util.Map<String, OutreachRules.Verdict> verdicts = new java.util.HashMap<>();
        List<String> skipped = new java.util.ArrayList<>();
        java.util.LinkedHashSet<String> heldIds = new java.util.LinkedHashSet<>();
        OutreachRules.Verdict heldVerdict = null;
        java.util.Map<String, String> filled = new java.util.LinkedHashMap<>(texts);
        for (String id : new java.util.ArrayList<>(users.keySet())) {
            OutreachRules.Verdict v = gate.check(id, opts);
            String label = names.get(id) + " (" + id + ")";
            switch (v.action()) {
                case BLOCKED -> {
                    skipped.add("- " + label + ": the roster says " + v.blockedBy() + ", not messaged");
                    users.remove(id);
                    texts.remove(id);
                }
                case SKIP_CAP -> {
                    skipped.add("- " + label + ": already had " + v.contactsToday() + " unprompted DM(s) today");
                    users.remove(id);
                    texts.remove(id);
                }
                case HOLD_QUIET -> {
                    heldIds.add(id);
                    if (heldVerdict == null) {
                        heldVerdict = v;
                    }
                    users.remove(id);
                    texts.remove(id);
                }
                default -> verdicts.put(id, v);
            }
        }
        String skippedNote = skipped.isEmpty() ? "" : "\nSkipped:\n" + String.join("\n", skipped);
        // The sample is the message of someone who would actually get it: sent now, or held for later.
        String sampleOf = !texts.isEmpty() ? texts.keySet().iterator().next() : heldIds.isEmpty() ? null : heldIds.iterator().next();
        String sample = sampleOf == null || filled.get(sampleOf) == null ? "" : "\nFirst message as it would be sent:\n" + filled.get(sampleOf);
        if (preview) {
            return "Dry run, nothing sent. " + users.size() + " recipient(s)" + (users.isEmpty() ? "." : ":\n")
                    + users.keySet().stream().map(id -> "- " + names.get(id) + " (" + id + ")").collect(Collectors.joining("\n"))
                    + (heldIds.isEmpty() ? "" : "\nWould be held until DM quiet hours end (" + gate.quietText(heldIds.iterator().next(), opts, heldVerdict) + "):\n"
                            + heldIds.stream().map(id -> "- " + names.get(id) + " (" + id + ")").collect(Collectors.joining("\n")))
                    + skippedNote
                    + (problems.isEmpty() ? "" : "\nProblems:\n" + String.join("\n", problems)) + sample;
        }
        java.util.Map<String, List<String>> partsOf = new java.util.HashMap<>();
        for (Map.Entry<String, String> e : texts.entrySet()) {
            List<String> parts = MessageSplitter.split(e.getValue());
            if (parts.size() > MessageSplitter.MAX_PARTS) {
                throw new IllegalArgumentException("The message for " + names.get(e.getKey()) + " is " + e.getValue().length()
                        + " characters, more than " + MessageSplitter.MAX_PARTS + " Discord messages; nothing was sent");
            }
            partsOf.put(e.getKey(), parts);
        }
        // People in DM quiet hours get theirs when those end, as one scheduled bulk send.
        String heldNote = "";
        if (!heldIds.isEmpty()) {
            StringBuilder heldRows = new StringBuilder();
            for (String id : heldIds) {
                java.util.Map<String, String> values = rowValues.get(id);
                if (values != null && !values.isEmpty()) {
                    heldRows.append(id).append(" | ").append(values.entrySet().stream()
                            .map(x -> x.getKey() + "=" + x.getValue()).collect(Collectors.joining("; "))).append("\n");
                }
            }
            heldNote = "\n" + gate.hold(String.join(",", heldIds), opts, heldVerdict, message, attachmentUrls, false,
                    heldRows.length() == 0 ? null : heldRows.toString(), owner, true);
        }

        java.util.LinkedHashMap<String, java.util.concurrent.CompletableFuture<Message>> sends = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, User> e : users.entrySet()) {
            List<String> parts = hasText ? partsOf.get(e.getKey()) : List.of();
            sends.put(e.getKey(), e.getValue().openPrivateChannel()
                    .flatMap(channel -> bulkSend(channel, parts, files))
                    .submit());
        }
        java.util.LinkedHashMap<String, String> sentIds = new java.util.LinkedHashMap<>();
        long deadline = System.currentTimeMillis() + BULK_WAIT_MILLIS;
        int delivered = 0;
        for (Map.Entry<String, java.util.concurrent.CompletableFuture<Message>> e : sends.entrySet()) {
            String who = names.get(e.getKey()) + " (" + e.getKey() + ")";
            try {
                Message got = e.getValue().get(Math.max(1, deadline - System.currentTimeMillis()), java.util.concurrent.TimeUnit.MILLISECONDS);
                sentIds.put(e.getKey(), got.getId());
                delivered++;
                gate.sent(e.getKey(), verdicts.get(e.getKey()), opts, owner);
            } catch (java.util.concurrent.TimeoutException ex) {
                problems.add("- " + who + ": still sending when this call returned (Discord is rate limiting); it should arrive, check search_dms before resending");
            } catch (Exception ex) {
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                if (cause instanceof ErrorResponseException ere && ere.getErrorResponse() == ErrorResponse.CANNOT_SEND_TO_USER) {
                    problems.add("- " + who + ": cannot be DMed (their DMs are closed or they blocked the bot)");
                } else {
                    problems.add("- " + who + ": " + cause.getMessage());
                }
            }
        }
        String campaign = sentIds.isEmpty() ? "" : " Campaign ID " + campaigns.record(guild == null ? null : guild.getId(), message, sentIds)
                + ": campaign_status shows who replies.";
        return "Sent to " + delivered + " of " + considered + " recipient(s)." + campaign
                + (problems.isEmpty() ? "" : "\nNot delivered:\n" + String.join("\n", problems))
                + skippedNote + heldNote;
    }

    private static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile("\\{[A-Za-z][A-Za-z0-9_ ]{0,39}\\}");

    /** Replaces every {key} that has a value; keys are matched without regard to case. */
    static String fill(String message, java.util.Map<String, String> values) {
        java.util.regex.Matcher m = PLACEHOLDER.matcher(message);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String key = m.group().substring(1, m.group().length() - 1).trim().toLowerCase().replace(' ', '_');
            String value = values.get(key);
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(value == null || value.isEmpty() ? m.group() : value));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** Sends one person's message: the first part carries the files, further parts follow in order. Completes with the first message. */
    private static net.dv8tion.jda.api.requests.RestAction<Message> bulkSend(
            net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel channel, List<String> parts, List<AttachmentFetcher.Fetched> files) {
        String text = parts.isEmpty() ? null : parts.get(0);
        net.dv8tion.jda.api.requests.RestAction<Message> action;
        if (files.isEmpty()) {
            action = channel.sendMessage(text);
        } else {
            List<FileUpload> uploads = files.stream().map(AttachmentFetcher.Fetched::upload).toList();
            action = text == null ? channel.sendFiles(uploads) : channel.sendMessage(text).addFiles(uploads);
        }
        for (int i = 1; i < parts.size(); i++) {
            String part = parts.get(i);
            action = action.flatMap(firstMessage -> channel.sendMessage(part).map(later -> firstMessage));
        }
        return action;
    }


    /**
     * Edits a private message sent to a specified Discord user.
     *
     * @param userId     The ID of the user to whom the private message was sent.
     * @param messageId  The ID of the message to be edited.
     * @param newMessage The new content for the message.
     * @return A confirmation message with a link to the edited message.
     */
    @Tool(name = "edit_private_message", description = "Edit a private message from a specific user", resultConverter = RawTextResult.class)
    public String editPrivateMessage(@ToolParam(description = "Discord user ID") String userId,
                                     @ToolParam(description = "Specific message ID") String messageId,
                                     @ToolParam(description = "New message content") String newMessage) {
        if (userId == null || userId.isEmpty()) {
            throw new IllegalArgumentException("userId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }
        if (newMessage == null || newMessage.isEmpty()) {
            throw new IllegalArgumentException("newMessage cannot be null");
        }
        MessageSplitter.requireFits(newMessage, "An edited message");

        User user = getUserById(userId);
        if (user == null) {
            throw new IllegalArgumentException("User not found by userId");
        }
        Message messageById = user.openPrivateChannel().complete().retrieveMessageById(messageId).complete();
        if (messageById == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }
        Message editedMessage = messageById.editMessage(newMessage).complete();
        return "Message edited successfully. Message link: " + editedMessage.getJumpUrl();
    }

    /**
     * Deletes a private message sent to a specified Discord user.
     *
     * @param userId    The ID of the user to whom the private message was sent.
     * @param messageId The ID of the message to be deleted.
     * @return A confirmation message indicating the message was deleted successfully.
     */
    @Tool(name = "delete_private_message", description = "Delete a private message from a specific user", resultConverter = RawTextResult.class)
    public String deletePrivateMessage(@ToolParam(description = "Discord user ID") String userId,
                                       @ToolParam(description = "Specific message ID") String messageId) {
        if (userId == null || userId.isEmpty()) {
            throw new IllegalArgumentException("userId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }

        User user = getUserById(userId);
        if (user == null) {
            throw new IllegalArgumentException("User not found by userId");
        }
        Message messageById = user.openPrivateChannel().complete().retrieveMessageById(messageId).complete();
        if (messageById == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }
        messageById.delete().queue();
        return "Message deleted successfully";
    }

    /**
     * Reads private message history from a specified Discord user.
     *
     * @param userId  The ID of the user from whom to read the private messages.
     * @param count   Optional number of messages to retrieve (default is 100, max is 100).
     * @param before  Optional message ID to fetch messages before this message.
     * @param after   Optional message ID to fetch messages after this message.
     * @param around  Optional message ID to fetch messages around this message.
     * @return A formatted string containing the retrieved private messages.
     */
    @Tool(name = "read_private_messages", description = "Read the DM conversation with a user, oldest first, including the bot's own replies. Default is the most recent 10 messages in a compact one-line-per-message format (local time, name, text, attachment names); the oldest and newest message IDs are given once at the end for paging. Narrow with before/after/around (message IDs) or since (ISO date-time: only messages at or after that time). Pass verbose=true for per-message IDs and user IDs.", resultConverter = RawTextResult.class)
    public String readPrivateMessages(@ToolParam(description = "Discord user ID") String userId,
                                      @ToolParam(description = "Number of messages to retrieve, 1-100 (default 10)", required = false) String count,
                                      @ToolParam(description = "Message ID to fetch messages before this message", required = false) String before,
                                      @ToolParam(description = "Message ID to fetch messages after this message", required = false) String after,
                                      @ToolParam(description = "Message ID to fetch messages around this message", required = false) String around,
                                      @ToolParam(description = "Only messages sent at or after this time. ISO date-time, e.g. 2026-10-23T08:00:00-10:00", required = false) String since,
                                      @ToolParam(description = "true = full detail per message (IDs, user IDs, usernames). Default false = compact.", required = false) String verbose) {
        if (userId == null || userId.isEmpty()) {
            throw new IllegalArgumentException("userId is required: the person's Discord user ID. A DM is addressed by the person, not by a channel ID");
        }
        int limit = parseMessageLimit(count);
        validateCursorParameters(before, after, around);

        User user = getUserById(userId);
        if (user == null) {
            throw new IllegalArgumentException("User not found by userId");
        }
        var privateChannel = user.openPrivateChannel().complete();
        List<Message> messages;
        if (isProvided(since)) {
            java.time.Instant sinceTime;
            try {
                sinceTime = java.time.OffsetDateTime.parse(since.trim()).toInstant();
            } catch (java.time.format.DateTimeParseException ex) {
                throw new IllegalArgumentException("since must be an ISO date-time like 2026-10-23T08:00:00-10:00");
            }
            String cursor = Long.toUnsignedString(net.dv8tion.jda.api.utils.TimeUtil.getDiscordTimestamp(sinceTime.toEpochMilli()));
            messages = privateChannel.getHistoryAfter(cursor, limit).complete().getRetrievedHistory();
        } else if (isProvided(before)) {
            messages = privateChannel.getHistoryBefore(before, limit).complete().getRetrievedHistory();
        } else if (isProvided(after)) {
            messages = privateChannel.getHistoryAfter(after, limit).complete().getRetrievedHistory();
        } else if (isProvided(around)) {
            messages = privateChannel.getHistoryAround(around, limit).complete().getRetrievedHistory();
        } else {
            messages = privateChannel.getHistory().retrievePast(limit).complete();
        }
        if (!"true".equalsIgnoreCase(verbose)) {
            return compact.page(messages);
        }
        List<String> formatedMessages = formatMessages(messages);
        return "**Retrieved " + messages.size() + " messages:** \n" + String.join("\n", formatedMessages);
    }

    private int parseMessageLimit(String count) {
        if (count == null || count.isBlank()) {
            return 10;
        }

        int limit;
        try {
            limit = Integer.parseInt(count);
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
     * Looks a user up globally by ID, so a DM works no matter which of the bot's servers the user is in.
     * Previously this fetched the user as a member of each server in turn, and Discord's
     * "10007: Unknown Member" error from the first server they were not in aborted the lookup.
     */
    private User getUserById(String userId) {
        try {
            return jda.retrieveUserById(userId).complete();
        } catch (ErrorResponseException ex) {
            if (ex.getErrorResponse() == ErrorResponse.UNKNOWN_USER) {
                return null;
            }
            throw ex;
        }
    }

    private List<String> formatMessages(List<Message> messages) {
        return messages.stream()
                .map(m -> {
                    String authorName = m.getAuthor().getName();
                    String timestamp = m.getTimeCreated().toString();
                    String content = m.getContentRaw();
                    String msgId = m.getId();

                    StringBuilder sb = new StringBuilder();
                    sb.append(String.format("- (ID: %s) **[%s | user ID: %s]** `%s`: ```%s```", msgId, authorName, m.getAuthor().getId(), timestamp, content));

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

    private String formatFileSize(int bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024));
    }
}
