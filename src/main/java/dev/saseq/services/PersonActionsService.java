package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageReaction;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.attribute.IThreadContainer;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.managers.channel.concrete.ThreadChannelManager;
import net.dv8tion.jda.api.requests.restaction.pagination.PinnedMessagePaginationAction;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Things a person does in Discord without thinking about them, made available to an agent:
 * seeing who reacted to a message, reading the pinned messages, forwarding a message somewhere
 * else, and managing threads (rename, close, reopen, lock, add or remove people).
 */
@Service
public class PersonActionsService {

    private final JDA jda;
    private final CompactFormatter compact;

    public PersonActionsService(JDA jda, CompactFormatter compact) {
        this.jda = jda;
        this.compact = compact;
    }

    private MessageChannel channelOrDm(String channelId, String userId) {
        if (channelId != null && !channelId.isBlank()) {
            MessageChannel channel = jda.getChannelById(MessageChannel.class, channelId.trim());
            if (channel == null) {
                throw new IllegalArgumentException("Channel not found by channelId");
            }
            return channel;
        }
        if (userId != null && !userId.isBlank()) {
            return jda.retrieveUserById(userId.trim()).complete().openPrivateChannel().complete();
        }
        throw new IllegalArgumentException("Give channelId, or userId for a DM");
    }

    private static String name(User user, Guild guild) {
        if (guild != null) {
            Member m = guild.getMemberById(user.getId());
            if (m != null && m.getNickname() != null && !m.getNickname().isBlank()) {
                return m.getNickname();
            }
        }
        return user.getGlobalName() != null ? user.getGlobalName() : user.getName();
    }

    @Tool(name = "get_reactions", description = "See who reacted to a message and with what, the way a person hovers over the reactions. Use it to check who acknowledged an announcement, who voted for what in an emoji vote, or who has not responded yet. Give messageId with channelId, or with userId for a DM. Lists each emoji with its count and the names of up to 50 people who used it.", resultConverter = RawTextResult.class)
    public String getReactions(@ToolParam(description = "Discord message ID") String messageId,
                               @ToolParam(description = "Channel ID (for a server message)", required = false) String channelId,
                               @ToolParam(description = "User ID (for a DM)", required = false) String userId) {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("messageId cannot be empty");
        }
        MessageChannel channel = channelOrDm(channelId, userId);
        Message message = channel.retrieveMessageById(messageId.trim()).complete();
        Guild guild = message.isFromGuild() ? message.getGuild() : null;
        if (message.getReactions().isEmpty()) {
            return "No reactions on that message.";
        }
        StringBuilder out = new StringBuilder();
        for (MessageReaction reaction : message.getReactions()) {
            List<User> users = reaction.retrieveUsers().limit(50).complete();
            List<String> names = new ArrayList<>();
            for (User u : users) {
                names.add(name(u, guild) + (u.isBot() ? " [bot]" : ""));
            }
            out.append("- ").append(reaction.getEmoji().getFormatted()).append(" ").append(reaction.getCount()).append(": ")
               .append(String.join(", ", names));
            if (reaction.getCount() > users.size()) {
                out.append(", and ").append(reaction.getCount() - users.size()).append(" more");
            }
            out.append("\n");
        }
        return out.toString().stripTrailing();
    }

    @Tool(name = "list_pins", description = "Read a channel's pinned messages: the things people pinned so they can be found again (schedules, procedures, key info). Give channelId, or userId for a DM. Pin or unpin with pin_message.", resultConverter = RawTextResult.class)
    public String listPins(@ToolParam(description = "Channel ID", required = false) String channelId,
                           @ToolParam(description = "User ID, for a DM", required = false) String userId) {
        MessageChannel channel = channelOrDm(channelId, userId);
        List<PinnedMessagePaginationAction.PinnedMessage> pins = channel.retrievePinnedMessages().limit(50).complete();
        if (pins.isEmpty()) {
            return "No pinned messages.";
        }
        StringBuilder out = new StringBuilder();
        for (PinnedMessagePaginationAction.PinnedMessage pin : pins) {
            Message m = pin.getMessage();
            out.append(compact.line(m, true, false));
            if (m.getAttachments().isEmpty()) {
                out.append(" (id ").append(m.getId()).append(")");
            }
            out.append("\n");
        }
        return out.append("(").append(pins.size()).append(" pinned, newest first, times ").append(compact.zone().getId()).append(")").toString();
    }

    @Tool(name = "forward_message", description = "Forward a message to another channel or to a person's DMs, the way a person uses Forward: the original text and its files arrive intact and marked as forwarded, with nothing to download or re-upload. Give the source channelId and messageId, then toChannelId or toUserId. An optional comment is posted right after it.", resultConverter = RawTextResult.class)
    public String forwardMessage(@ToolParam(description = "Channel the message is in") String channelId,
                                 @ToolParam(description = "Message to forward") String messageId,
                                 @ToolParam(description = "Destination channel ID", required = false) String toChannelId,
                                 @ToolParam(description = "Destination user ID, for a DM", required = false) String toUserId,
                                 @ToolParam(description = "A line of your own to post after the forwarded message", required = false) String comment) {
        if (channelId == null || channelId.isBlank() || messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("channelId and messageId are required");
        }
        MessageChannel source = channelOrDm(channelId, null);
        MessageChannel target = channelOrDm(toChannelId, toUserId);
        Message message = source.retrieveMessageById(messageId.trim()).complete();
        Message sent = message.forwardTo(target).complete();
        if (comment != null && !comment.isBlank()) {
            target.sendMessage(comment).complete();
        }
        return "Forwarded. Message link: " + sent.getJumpUrl();
    }

    @Tool(name = "list_threads", description = "List the threads of a channel or of a whole server: name, thread ID, parent channel, whether it is closed (archived) or locked, and how many messages it has. Active threads by default; archived=true lists a channel's closed public threads instead (needs channelId). Use a thread's ID as the channelId to read or post in it.", resultConverter = RawTextResult.class)
    public String listThreads(@ToolParam(description = "Only threads of this channel", required = false) String channelId,
                              @ToolParam(description = "All active threads of this server", required = false) String guildId,
                              @ToolParam(description = "true = the channel's closed (archived) public threads", required = false) String archived) {
        List<ThreadChannel> threads = new ArrayList<>();
        if ("true".equalsIgnoreCase(archived)) {
            if (channelId == null || channelId.isBlank()) {
                throw new IllegalArgumentException("archived=true needs channelId");
            }
            IThreadContainer parent = jda.getChannelById(IThreadContainer.class, channelId.trim());
            if (parent == null) {
                throw new IllegalArgumentException("That channel cannot hold threads, or was not found");
            }
            threads.addAll(parent.retrieveArchivedPublicThreadChannels().limit(50).complete());
        } else if (channelId != null && !channelId.isBlank()) {
            GuildChannel parent = jda.getGuildChannelById(channelId.trim());
            if (parent == null) {
                throw new IllegalArgumentException("Channel not found by channelId");
            }
            for (ThreadChannel t : parent.getGuild().getThreadChannels()) {
                if (t.getParentChannel().getId().equals(parent.getId())) {
                    threads.add(t);
                }
            }
        } else if (guildId != null && !guildId.isBlank()) {
            Guild guild = jda.getGuildById(guildId.trim());
            if (guild == null) {
                throw new IllegalArgumentException("Server not found by guildId");
            }
            threads.addAll(guild.getThreadChannels());
        } else {
            throw new IllegalArgumentException("Give channelId or guildId");
        }
        if (threads.isEmpty()) {
            return "No threads.";
        }
        StringBuilder out = new StringBuilder();
        for (ThreadChannel t : threads) {
            out.append("- ").append(t.getName()).append(" | id ").append(t.getId())
               .append(" | in #").append(t.getParentChannel().getName())
               .append(" | ").append(t.getMessageCount()).append(" message(s)")
               .append(t.isArchived() ? " | closed" : "").append(t.isLocked() ? " | locked" : "").append("\n");
        }
        return out.toString().stripTrailing();
    }

    @Tool(name = "manage_thread", description = "Manage a thread the way its owner or a moderator would. Give threadId and any of: name (rename it), archived=true to close it or archived=false to reopen it, locked=true so only moderators can reopen it or locked=false to undo that, addUserIds to bring people in, removeUserIds to take people out. A closed thread is not deleted: its messages stay and it reopens when someone posts or when you set archived=false. To reopen a closed thread also give channelId (its parent channel), since closed threads are looked up there.", resultConverter = RawTextResult.class)
    public String manageThread(@ToolParam(description = "Thread ID") String threadId,
                               @ToolParam(description = "New name", required = false) String name,
                               @ToolParam(description = "true = close (archive), false = reopen", required = false) String archived,
                               @ToolParam(description = "true = lock, false = unlock", required = false) String locked,
                               @ToolParam(description = "Comma-separated user IDs to add", required = false) String addUserIds,
                               @ToolParam(description = "Comma-separated user IDs to remove", required = false) String removeUserIds,
                               @ToolParam(description = "Parent channel ID, needed to find a closed thread", required = false) String channelId) {
        if (threadId == null || threadId.isBlank()) {
            throw new IllegalArgumentException("threadId cannot be empty");
        }
        ThreadChannel thread = jda.getThreadChannelById(threadId.trim());
        if (thread == null && channelId != null && !channelId.isBlank()) {
            IThreadContainer parent = jda.getChannelById(IThreadContainer.class, channelId.trim());
            if (parent != null) {
                for (ThreadChannel t : parent.retrieveArchivedPublicThreadChannels().limit(100).complete()) {
                    if (t.getId().equals(threadId.trim())) {
                        thread = t;
                        break;
                    }
                }
            }
        }
        if (thread == null) {
            throw new IllegalArgumentException("Thread not found. If it is closed, also give channelId (its parent channel).");
        }
        List<String> done = new ArrayList<>();
        boolean change = false;
        ThreadChannelManager manager = thread.getManager();
        if (name != null && !name.isBlank()) {
            manager = manager.setName(name.trim().length() > 100 ? name.trim().substring(0, 100) : name.trim());
            done.add("renamed");
            change = true;
        }
        if (archived != null && !archived.isBlank()) {
            boolean close = "true".equalsIgnoreCase(archived.trim());
            manager = manager.setArchived(close);
            done.add(close ? "closed" : "reopened");
            change = true;
        }
        if (locked != null && !locked.isBlank()) {
            boolean lock = "true".equalsIgnoreCase(locked.trim());
            manager = manager.setLocked(lock);
            done.add(lock ? "locked" : "unlocked");
            change = true;
        }
        // Members first: people cannot be added to a thread once it is closed.
        int added = 0;
        if (addUserIds != null && !addUserIds.isBlank()) {
            for (String id : addUserIds.split(",")) {
                if (!id.isBlank()) {
                    thread.addThreadMemberById(id.trim()).complete();
                    added++;
                }
            }
            done.add("added " + added);
        }
        int removed = 0;
        if (removeUserIds != null && !removeUserIds.isBlank()) {
            for (String id : removeUserIds.split(",")) {
                if (!id.isBlank()) {
                    thread.removeThreadMemberById(id.trim()).complete();
                    removed++;
                }
            }
            done.add("removed " + removed);
        }
        if (change) {
            manager.complete();
        }
        if (done.isEmpty()) {
            return "Nothing to change: give name, archived, locked, addUserIds or removeUserIds.";
        }
        return "Thread \"" + thread.getName() + "\": " + String.join(", ", done) + ".";
    }
}
