package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.attribute.ICategorizableChannel;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.events.channel.ChannelCreateEvent;
import net.dv8tion.jda.api.events.channel.ChannelDeleteEvent;
import net.dv8tion.jda.api.events.channel.update.ChannelUpdateNameEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberJoinEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRemoveEvent;
import net.dv8tion.jda.api.events.guild.update.GuildUpdateNameEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionAddEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.utils.FileUpload;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The live map of what the bot can see, and the events that keep an agent's picture of it current.
 *
 * {@code list_servers} reads straight from Discord every time, so a new channel, a renamed channel
 * or a renamed server shows up at once with no configuration. {@code set_channel_watch} edits the
 * list of channels whose every message is pushed to the server's agent. {@code store_file} keeps
 * files in the server's private media channel (the channel whose name ends with
 * {@code MEDIA_CHANNEL_SUFFIX}, default {@code announcer-media}).
 *
 * It also pushes structure events to the server's agent webhook: {@code channel_created},
 * {@code channel_renamed}, {@code channel_deleted}, and {@code server_renamed}. {@code member_joined}
 * and {@code member_left} are kept, but held and included in the next real push rather than waking
 * an agent by themselves. {@code reaction_added} is still pushed when someone answers one of the
 * bot's own messages with a decision emoji ({@code WEBHOOK_REACTION_EMOJIS}, default check mark
 * and cross), because that reaction is an approve/decline.
 * In a server channel only approvers count: anyone listed in {@code WEBHOOK_APPROVER_IDS}, anyone
 * holding the role named by {@code WEBHOOK_APPROVER_ROLE} (default "Full Access"), administrators
 * and the owner. In a DM the person the bot wrote to always counts.
 */
@Service
public class ServerDirectoryService extends ListenerAdapter {

    private final JDA jda;
    private final DmInboxService inbox;
    private final AttachmentFetcher attachments;
    private final String mediaSuffix;
    private final Set<String> dmLogChannelIds = new HashSet<>();
    private final Set<String> approverIds = new HashSet<>();
    private final String approverRole;
    private final Set<String> decisionEmojis = new HashSet<>();

    public ServerDirectoryService(JDA jda,
                                  DmInboxService inbox,
                                  AttachmentFetcher attachments,
                                  @Value("${MEDIA_CHANNEL_SUFFIX:announcer-media}") String mediaChannelSuffix,
                                  @Value("${DM_LOG_CHANNELS:}") String dmLogChannels,
                                  @Value("${WEBHOOK_APPROVER_IDS:}") String approvers,
                                  @Value("${WEBHOOK_APPROVER_ROLE:Full Access}") String approverRoleName,
                                  @Value("${WEBHOOK_REACTION_EMOJIS:}") String reactionEmojis) {
        this.jda = jda;
        this.inbox = inbox;
        this.attachments = attachments;
        this.mediaSuffix = mediaChannelSuffix == null || mediaChannelSuffix.isBlank()
                ? "announcer-media" : mediaChannelSuffix.trim().toLowerCase();
        for (String pair : csv(dmLogChannels)) {
            String[] parts = pair.split(":");
            if (parts.length == 2) {
                dmLogChannelIds.add(parts[1].trim());
            }
        }
        approverIds.addAll(csv(approvers));
        this.approverRole = approverRoleName == null ? "" : approverRoleName.trim();
        List<String> emojis = csv(reactionEmojis);
        decisionEmojis.addAll(emojis.isEmpty() ? List.of("✅", "❌") : emojis);
        jda.addEventListener(this);
        System.out.println("Server directory: change, member and reaction events on; member join/leave held until the next push; media channels end with '"
                + this.mediaSuffix + "'; " + approverIds.size() + " approver ID(s) plus role '" + this.approverRole + "'");
    }

    private static List<String> csv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private static Map<String, Object> fields() {
        return new LinkedHashMap<>();
    }

    private boolean isMedia(String channelName) {
        return channelName != null && channelName.toLowerCase().endsWith(mediaSuffix);
    }

    /** The server's private file-storage channel, or null when it has none. */
    private TextChannel mediaChannel(Guild guild) {
        for (TextChannel c : guild.getTextChannels()) {
            if (isMedia(c.getName())) {
                return c;
            }
        }
        return null;
    }

    // ---- tools ----

    @Tool(name = "list_servers", description = "The live directory of every server the bot is in: server name and ID, then every category and channel with its ID, read fresh from Discord on each call. Use it to confirm servers and channels before acting, and after a channel_created, channel_renamed, channel_deleted or server_renamed event; never rely on a remembered channel list. Flags per channel: watch:fast, watch:batched, watch:slow or watch:digest (every message there reaches the agent without a mention; set_channel_watch explains the modes), media (the private file-storage channel, see store_file), dm-log (the bot's DM mirror), no-access (the bot cannot view it), and the channel type when it is not a text channel. Pass guildId to list one server only.", resultConverter = RawTextResult.class)
    public String listServers(@ToolParam(description = "Only this server (omit for all servers)", required = false) String guildId) {
        List<Guild> guilds = new ArrayList<>();
        if (guildId != null && !guildId.isBlank()) {
            Guild guild = jda.getGuildById(guildId.trim());
            if (guild == null) {
                throw new IllegalArgumentException("Server not found by guildId");
            }
            guilds.add(guild);
        } else {
            guilds.addAll(jda.getGuilds());
        }
        StringBuilder out = new StringBuilder();
        for (Guild guild : guilds) {
            Member self = guild.getSelfMember();
            List<GuildChannel> channels = guild.getChannels();
            long count = channels.stream().filter(c -> c.getType() != ChannelType.CATEGORY).count();
            out.append("## ").append(guild.getName()).append(" | id ").append(guild.getId())
               .append(" | ").append(guild.getMemberCount()).append(" members | ").append(count).append(" channels | agent webhook ")
               .append(inbox.isRouted(guild.getId()) ? "on" : "off").append("\n");
            for (GuildChannel channel : channels) {
                if (channel.getType() == ChannelType.CATEGORY) {
                    out.append("[").append(channel.getName()).append("] ").append(channel.getId()).append("\n");
                    continue;
                }
                List<String> flags = new ArrayList<>();
                if (channel.getType() != ChannelType.TEXT) {
                    flags.add(channel.getType().name().toLowerCase());
                }
                String mode = inbox.watchMode(channel.getId());
                if (mode != null) {
                    flags.add("watch:" + mode);
                }
                if (isMedia(channel.getName())) {
                    flags.add("media");
                }
                if (dmLogChannelIds.contains(channel.getId())) {
                    flags.add("dm-log");
                }
                if (!self.hasPermission(channel, Permission.VIEW_CHANNEL)) {
                    flags.add("no-access");
                }
                out.append("  #").append(channel.getName()).append(" ").append(channel.getId());
                if (!flags.isEmpty()) {
                    out.append(" (").append(String.join(", ", flags)).append(")");
                }
                out.append("\n");
            }
        }
        out.append("(@mentions of the bot, replies to the bot, and urgent keywords push from every channel; watched channels push every message)");
        return out.toString();
    }

    @Tool(name = "set_channel_watch", description = "Add, change or remove watched channels. In a watched channel every human message reaches that server's agent with no @mention needed (threads follow their parent channel). mode=fast pushes each sender's messages after a short hold, for channels where a reply is time-sensitive (attendance, shift swaps, delivery issues). mode=batched waits until the channel has been quiet for about 2 minutes (5 minutes at most) and pushes the whole exchange as one event. mode=slow is for channels that are mostly people talking to each other: it waits for 10 quiet minutes (30 at most), but a message that looks addressed to the bot (a question, a request, the bot's name) goes out at once together with what was held. mode=digest sends no wakes of its own: the channel's messages are collected and delivered with the server's digest at set times (set_wake_options sets them), except a message that looks addressed to the bot, which goes out at once. mode=off stops watching. The setting is saved and survives restarts. @mentions, replies to the bot and urgent keywords always push at once from any channel, watched or not. Use list_servers to see current settings and get_push_stats to see what each channel costs.", resultConverter = RawTextResult.class)
    public String setChannelWatch(@ToolParam(description = "Comma-separated channel IDs") String channelIds,
                                  @ToolParam(description = "fast, batched, slow, digest or off") String mode) {
        if (channelIds == null || channelIds.isBlank()) {
            throw new IllegalArgumentException("channelIds cannot be empty");
        }
        String m = mode == null ? "" : mode.trim().toLowerCase();
        if (!m.equals(DmInboxService.MODE_FAST) && !m.equals(DmInboxService.MODE_BATCHED)
                && !m.equals(DmInboxService.MODE_SLOW) && !m.equals(DmInboxService.MODE_DIGEST) && !m.equals("off")) {
            throw new IllegalArgumentException("mode must be fast, batched, slow, digest or off");
        }
        List<String> ids = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        for (String id : csv(channelIds)) {
            GuildChannel channel;
            try {
                channel = jda.getGuildChannelById(id);
            } catch (Exception ex) {
                channel = null;
            }
            if (channel == null) {
                if (m.equals("off") && inbox.watchMode(id) != null) {
                    ids.add(id); // a deleted channel can still be removed from the list
                    lines.add("- " + id + " (channel no longer exists): off");
                    continue;
                }
                throw new IllegalArgumentException("Channel not found by channelId: " + id + " (nothing was changed)");
            }
            if (!channel.getType().isMessage()) {
                throw new IllegalArgumentException("#" + channel.getName() + " is a " + channel.getType().name().toLowerCase()
                        + " channel and has no messages to watch (nothing was changed)");
            }
            ids.add(id);
            lines.add("- " + channel.getGuild().getName() + " #" + channel.getName() + ": " + m
                    + (inbox.isRouted(channel.getGuild().getId()) ? "" : " (this server has no agent webhook, so nothing is pushed yet)"));
        }
        inbox.setWatch(ids, m.equals("off") ? null : m);
        return "Updated " + ids.size() + " channel(s):\n" + String.join("\n", lines)
                + "\nNow watching " + inbox.watchedSnapshot().size() + " channel(s) in total.";
    }

    @Tool(name = "store_file", description = "Save files to a server's private media channel (the channel whose name ends with announcer-media) so they can be reused later. Give attachmentUrls as comma-separated http(s) URLs; the bot downloads and posts them there with your note. Returns a message link that never expires: pass that link in attachmentUrls of send_message or send_private_message at any time to re-send the stored files (plain Discord file URLs stop working after about a day, a message link does not). Use it for anything worth keeping: flyers, schedules, photos of damage, signed forms.", resultConverter = RawTextResult.class)
    public String storeFile(@ToolParam(description = "Server to store the files in") String guildId,
                            @ToolParam(description = "Comma-separated file sources: URLs, a Discord message link to copy that message's files, or upload:... references from the bot's /files endpoint") String attachmentUrls,
                            @ToolParam(description = "Short label saved with the files so they can be found again, e.g. 'Dec schedule flyer'", required = false) String note) {
        if (guildId == null || guildId.isBlank()) {
            throw new IllegalArgumentException("guildId cannot be empty");
        }
        Guild guild = jda.getGuildById(guildId.trim());
        if (guild == null) {
            throw new IllegalArgumentException("Server not found by guildId");
        }
        TextChannel media = mediaChannel(guild);
        if (media == null) {
            throw new IllegalArgumentException("No channel ending with '" + mediaSuffix + "' in " + guild.getName());
        }
        List<FileUpload> files = attachments.fetch(attachmentUrls);
        if (files.isEmpty()) {
            throw new IllegalArgumentException("attachmentUrls must contain at least one file");
        }
        Message sent = (note == null || note.isBlank())
                ? media.sendFiles(files).complete()
                : media.sendMessage(note).addFiles(files).complete();
        return "Stored " + files.size() + " file(s) in " + guild.getName() + " #" + media.getName()
                + ". Reuse them any time by passing this link in attachmentUrls: " + sent.getJumpUrl();
    }

    @Tool(name = "find_member", description = "Look up a person by user ID or by part of their name, username or server nickname, and see who they are in each server: nickname, roles, and when they joined. Use it to check what access or position someone has (for example whether they hold Full Access), to tell apart people with similar names, or to get a user ID from a name. Searches every server unless guildId is given. Returns up to 10 people.", resultConverter = RawTextResult.class)
    public String findMember(@ToolParam(description = "User ID, or part of a name, username or nickname") String query,
                             @ToolParam(description = "Only look in this server", required = false) String guildId) {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("query cannot be empty");
        }
        String q = query.trim().toLowerCase();
        List<Guild> guilds = new ArrayList<>();
        if (guildId != null && !guildId.isBlank()) {
            Guild guild = jda.getGuildById(guildId.trim());
            if (guild == null) {
                throw new IllegalArgumentException("Server not found by guildId");
            }
            guilds.add(guild);
        } else {
            guilds.addAll(jda.getGuilds());
        }
        // user ID -> one line per server the person matched in
        Map<String, List<String>> found = new LinkedHashMap<>();
        Map<String, String> heading = new LinkedHashMap<>();
        for (Guild guild : guilds) {
            for (Member m : guild.getMembers()) {
                User u = m.getUser();
                String global = u.getGlobalName() == null ? "" : u.getGlobalName();
                String nick = m.getNickname() == null ? "" : m.getNickname();
                boolean match = u.getId().equals(q) || u.getName().toLowerCase().contains(q)
                        || global.toLowerCase().contains(q) || nick.toLowerCase().contains(q);
                if (!match) {
                    continue;
                }
                heading.putIfAbsent(u.getId(), (global.isEmpty() ? u.getName() : global) + " | id " + u.getId()
                        + " | username " + u.getName() + (u.isBot() ? " | BOT" : ""));
                String roles = m.getRoles().isEmpty() ? "no roles"
                        : m.getRoles().stream().map(Role::getName).collect(java.util.stream.Collectors.joining(", "));
                found.computeIfAbsent(u.getId(), k -> new ArrayList<>()).add("  " + guild.getName() + ": "
                        + (nick.isEmpty() ? "" : "nickname " + nick + "; ") + roles
                        + (m.isOwner() ? "; server owner" : "")
                        + (m.hasTimeJoined() ? "; joined " + m.getTimeJoined().toLocalDate() : ""));
            }
        }
        if (found.isEmpty()) {
            return "No member matches '" + query.trim() + "'.";
        }
        StringBuilder out = new StringBuilder();
        int shown = 0;
        for (Map.Entry<String, List<String>> e : found.entrySet()) {
            if (shown == 10) {
                out.append("(").append(found.size() - 10).append(" more match; narrow the search)\n");
                break;
            }
            out.append(heading.get(e.getKey())).append("\n").append(String.join("\n", e.getValue())).append("\n");
            shown++;
        }
        return out.toString().stripTrailing();
    }

    @Tool(name = "list_role_members", description = "List everyone who holds a role in a server, with their user IDs. Give the role as its ID or its exact name (for example Full Access). Use it to see who has a level of access, or to build the recipient list for a group message.", resultConverter = RawTextResult.class)
    public String listRoleMembers(@ToolParam(description = "Discord server ID") String guildId,
                                  @ToolParam(description = "Role ID or exact role name") String role) {
        if (guildId == null || guildId.isBlank()) {
            throw new IllegalArgumentException("guildId cannot be empty");
        }
        Guild guild = jda.getGuildById(guildId.trim());
        if (guild == null) {
            throw new IllegalArgumentException("Server not found by guildId");
        }
        if (role == null || role.isBlank()) {
            throw new IllegalArgumentException("role cannot be empty");
        }
        Role found = null;
        try {
            found = guild.getRoleById(role.trim());
        } catch (Exception ex) {
            // not an ID: fall through to the name lookup
        }
        if (found == null) {
            List<Role> byName = guild.getRolesByName(role.trim(), true);
            if (byName.size() > 1) {
                throw new IllegalArgumentException("More than one role is named '" + role.trim() + "'; pass the role ID");
            }
            found = byName.isEmpty() ? null : byName.get(0);
        }
        if (found == null) {
            throw new IllegalArgumentException("Role not found in " + guild.getName() + ": " + role.trim());
        }
        List<Member> members = guild.getMembersWithRoles(found);
        if (members.isEmpty()) {
            return "Nobody in " + guild.getName() + " holds " + found.getName() + ".";
        }
        StringBuilder out = new StringBuilder(found.getName() + " in " + guild.getName() + " (" + members.size() + "):\n");
        for (Member m : members) {
            User u = m.getUser();
            String name = m.getNickname() != null && !m.getNickname().isBlank() ? m.getNickname()
                    : u.getGlobalName() != null ? u.getGlobalName() : u.getName();
            out.append("- ").append(name).append(" | id ").append(u.getId()).append(u.isBot() ? " | BOT" : "").append("\n");
        }
        return out.toString().stripTrailing();
    }

    // ---- structure events ----

    @Override
    public void onChannelCreate(ChannelCreateEvent event) {
        if (!event.isFromGuild() || event.getChannelType().isThread()) {
            return;
        }
        Map<String, Object> f = channelFields(event.getChannel().getId(), event.getChannel().getName(), event.getChannelType());
        f.put("categoryName", categoryName(event.getChannel()));
        f.put("isMediaChannel", isMedia(event.getChannel().getName()));
        f.put("watch", "off");
        push(event.getGuild(), "channel_created", f);
    }

    @Override
    public void onChannelDelete(ChannelDeleteEvent event) {
        if (!event.isFromGuild() || event.getChannelType().isThread()) {
            return;
        }
        String id = event.getChannel().getId();
        boolean wasWatched = inbox.watchMode(id) != null;
        if (wasWatched) {
            inbox.setWatch(List.of(id), null);
        }
        Map<String, Object> f = channelFields(id, event.getChannel().getName(), event.getChannelType());
        f.put("wasWatched", wasWatched);
        push(event.getGuild(), "channel_deleted", f);
    }

    @Override
    public void onChannelUpdateName(ChannelUpdateNameEvent event) {
        if (!event.isFromGuild() || event.getChannelType().isThread()) {
            return;
        }
        String id = event.getChannel().getId();
        Map<String, Object> f = channelFields(id, event.getNewValue(), event.getChannelType());
        f.put("oldName", event.getOldValue());
        f.put("categoryName", categoryName(event.getChannel()));
        String mode = inbox.watchMode(id);
        f.put("watch", mode == null ? "off" : mode);
        push(event.getGuild(), "channel_renamed", f);
    }

    @Override
    public void onGuildUpdateName(GuildUpdateNameEvent event) {
        Map<String, Object> f = fields();
        f.put("guildId", event.getGuild().getId());
        f.put("oldName", event.getOldName());
        f.put("newName", event.getNewName());
        push(event.getGuild(), "server_renamed", f);
    }

    private static Map<String, Object> channelFields(String id, String name, ChannelType type) {
        Map<String, Object> f = fields();
        f.put("channelId", id);
        f.put("channelName", name);
        f.put("channelType", type.name().toLowerCase());
        return f;
    }

    private static String categoryName(Object channel) {
        if (channel instanceof ICategorizableChannel c) {
            Category parent = c.getParentCategory();
            return parent == null ? null : parent.getName();
        }
        return null;
    }

    // ---- people events ----

    @Override
    public void onGuildMemberJoin(GuildMemberJoinEvent event) {
        User user = event.getUser();
        Map<String, Object> f = fields();
        f.put("userId", user.getId());
        f.put("username", user.getName());
        f.put("displayName", user.getGlobalName() != null ? user.getGlobalName() : user.getName());
        f.put("isBot", user.isBot());
        f.put("memberCount", event.getGuild().getMemberCount());
        hold(event.getGuild(), "member_joined", f);
    }

    @Override
    public void onGuildMemberRemove(GuildMemberRemoveEvent event) {
        User user = event.getUser();
        Member member = event.getMember(); // the cached member, so their nickname and roles are still known
        Map<String, Object> f = fields();
        f.put("userId", user.getId());
        f.put("username", user.getName());
        f.put("displayName", user.getGlobalName() != null ? user.getGlobalName() : user.getName());
        f.put("nickname", member == null ? null : member.getNickname());
        f.put("roles", member == null ? List.of() : member.getRoles().stream().map(Role::getName).toList());
        f.put("isBot", user.isBot());
        f.put("memberCount", event.getGuild().getMemberCount());
        hold(event.getGuild(), "member_left", f);
    }

    // ---- reactions on the bot's own messages ----

    @Override
    public void onMessageReactionAdd(MessageReactionAddEvent event) {
        try {
            long selfId = jda.getSelfUser().getIdLong();
            if (event.getUserIdLong() == selfId || event.getMessageAuthorIdLong() != selfId) {
                return; // only other people's reactions, and only on messages the bot wrote
            }
            String emoji = event.getEmoji().getName();
            if (!decisionEmojis.contains(emoji)) {
                return;
            }
            if (event.isFromGuild()) {
                Member member = event.getMember();
                if (member == null || member.getUser().isBot() || !isApprover(member)) {
                    return;
                }
                Guild guild = event.getGuild();
                Map<String, Object> f = reactionFields(emoji, event.getMessageId(), member.getUser(), member);
                f.put("guildId", guild.getId());
                f.put("channelId", event.getChannel().getId());
                f.put("channelName", event.getChannel().getName());
                withMessageText(event, f, guild.getId());
            } else {
                event.retrieveUser().queue(user -> {
                    String routeGuildId = user.isBot() ? null : inbox.dmRouteGuildId(user);
                    if (routeGuildId == null) {
                        return;
                    }
                    Guild routed = jda.getGuildById(routeGuildId);
                    Member member = routed == null ? null : routed.getMember(user);
                    Map<String, Object> f = reactionFields(emoji, event.getMessageId(), user, member);
                    f.put("guildId", null);
                    f.put("channelId", null);
                    f.put("channelName", null);
                    withMessageText(event, f, routeGuildId);
                }, err -> System.err.println("Reaction event: could not resolve the user: " + err.getMessage()));
            }
        } catch (Exception ex) {
            System.err.println("Reaction event failed: " + ex.getMessage());
        }
    }

    private Map<String, Object> reactionFields(String emoji, String messageId, User user, Member member) {
        Map<String, Object> f = fields();
        f.put("emoji", emoji);
        f.put("decision", emoji.equals("✅") ? "approved" : emoji.equals("❌") ? "declined" : null);
        f.put("messageId", messageId);
        f.put("userId", user.getId());
        f.put("username", user.getName());
        String nickname = member == null ? null : member.getNickname();
        f.put("name", nickname != null && !nickname.isBlank() ? nickname
                : user.getGlobalName() != null ? user.getGlobalName() : user.getName());
        f.put("roles", member == null ? List.of() : member.getRoles().stream().map(Role::getName).toList());
        f.put("isApprover", member != null && isApprover(member));
        return f;
    }

    /** Adds the text of the message that was reacted to (so the agent knows what was answered), then pushes. */
    private void withMessageText(MessageReactionAddEvent event, Map<String, Object> f, String routeGuildId) {
        event.retrieveMessage().queue(message -> {
            String text = message.getContentDisplay();
            f.put("messageText", text.length() > 400 ? text.substring(0, 400) + "..." : text);
            f.put("messageLink", message.getJumpUrl());
            inbox.pushEvent(routeGuildId, "reaction_added", f);
        }, err -> {
            f.put("messageText", null);
            inbox.pushEvent(routeGuildId, "reaction_added", f);
        });
    }

    /** True when this person is a configured approver, or an owner, administrator or approver-role holder in any server the bot is in. */
    public boolean isApproverUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return false;
        }
        if (approverIds.contains(userId.trim())) {
            return true;
        }
        for (Guild guild : jda.getGuilds()) {
            try {
                // Every server's full member list is kept in memory, so a miss means "not a member".
                Member member = guild.getMemberById(userId.trim());
                if (member != null && isApprover(member)) {
                    return true;
                }
            } catch (Exception ex) {
                // not a member of this server
            }
        }
        return false;
    }

    public boolean isApprover(Member member) {
        if (approverIds.contains(member.getId()) || member.isOwner() || member.hasPermission(Permission.ADMINISTRATOR)) {
            return true;
        }
        if (approverRole.isEmpty()) {
            return false;
        }
        for (Role role : member.getRoles()) {
            if (role.getName().equalsIgnoreCase(approverRole)) {
                return true;
            }
        }
        return false;
    }

    private void push(Guild guild, String type, Map<String, Object> f) {
        try {
            inbox.pushEvent(guild.getId(), type, f);
        } catch (Exception ex) {
            System.err.println("Could not push " + type + " for " + guild.getName() + ": " + ex.getMessage());
        }
    }

    private void hold(Guild guild, String type, Map<String, Object> f) {
        try {
            inbox.holdMemberEvent(guild.getId(), type, f);
        } catch (Exception ex) {
            System.err.println("Could not hold " + type + " for " + guild.getName() + ": " + ex.getMessage());
        }
    }
}
