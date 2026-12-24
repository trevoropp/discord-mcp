package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import org.springframework.stereotype.Component;

/**
 * Finds the channel behind an ID for the tools that read or post messages, and, when there is
 * none, says what the ID actually is. "Channel not found" was the most common tool error, and
 * almost always the ID was real but of another kind (a person, a DM, a server, a category), so
 * the answer names it and the tool to use instead of leaving the caller to guess.
 */
@Component
public class ChannelFinder {

    private final JDA jda;
    private final DmInboxService inbox;

    public ChannelFinder(JDA jda, DmInboxService inbox) {
        this.jda = jda;
        this.inbox = inbox;
    }

    /** Any server channel that holds messages: text, announcement, thread, forum post, or the chat of a voice or stage channel. Null when there is none. */
    public MessageChannel find(String channelId) {
        if (channelId == null || !channelId.trim().matches("\\d{1,20}")) {
            return null;
        }
        MessageChannel channel = jda.getChannelById(MessageChannel.class, channelId.trim());
        // A DM is not a server channel: it has its own tools and its own rules, so it is never returned here.
        return channel == null || channel.getType() == ChannelType.PRIVATE ? null : channel;
    }

    /** The channel, or an error that says what the ID is. */
    public MessageChannel require(String channelId) {
        MessageChannel channel = find(channelId);
        if (channel == null) {
            throw notFound(channelId);
        }
        return channel;
    }

    public IllegalArgumentException notFound(String channelId) {
        return new IllegalArgumentException(explain(channelId));
    }

    /** Why there is no message channel with this ID, in words that point to the next step. */
    public String explain(String channelId) {
        if (channelId == null || channelId.isBlank()) {
            return "channelId cannot be empty";
        }
        String id = channelId.trim();
        if (!id.matches("\\d{15,20}")) {
            return "Channel not found: '" + (id.length() > 40 ? id.substring(0, 40) + "..." : id)
                    + "' is not a Discord ID (an ID is 17 to 20 digits). find_channel or list_channels gives channel IDs.";
        }
        try {
            Guild guild = jda.getGuildById(id);
            if (guild != null) {
                return "Channel not found: " + id + " is the server " + guild.getName() + ", not a channel. list_channels shows its channels.";
            }
            GuildChannel other = jda.getGuildChannelById(id);
            if (other != null) {
                String kind = other.getType().name().toLowerCase().replace('_', ' ');
                return "Channel not found: " + id + " is the " + kind + " '" + other.getName() + "' in " + other.getGuild().getName()
                        + ", which holds no messages itself."
                        + (other.getType() == ChannelType.FORUM || other.getType() == ChannelType.MEDIA
                                ? " list_forum_posts gives its posts; use a post's ID as the channelId."
                                : " Use the ID of a channel inside it.");
            }
            String dmUserId = inbox.userOfDmChannel(id);
            PrivateChannel dm = jda.getPrivateChannelById(id);
            if (dmUserId == null && dm != null && dm.getUser() != null) {
                dmUserId = dm.getUser().getId();
            }
            if (dmUserId != null) {
                return "Channel not found: " + id + " is the DM with user " + dmUserId
                        + ", not a server channel. Use the DM tools with userId=" + dmUserId
                        + " (read_private_messages, send_private_message; the reaction and file tools take userId too).";
            }
            User user = jda.getUserById(id);
            if (user != null) {
                return "Channel not found: " + id + " is the person " + user.getName()
                        + ", not a channel. For their DMs use read_private_messages or send_private_message with userId=" + id + ".";
            }
        } catch (Exception ex) {
            // fall through to the general answer
        }
        return "Channel not found by channelId " + id + ": no channel with that ID in the servers the bot is in. It may be a message ID, "
                + "a deleted channel, a closed thread (list_threads with archived=true lists those) or a channel the bot cannot see.";
    }
}
