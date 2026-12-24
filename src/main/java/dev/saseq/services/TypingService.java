package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionAddEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Shows "Iris is typing..." the moment someone DMs the bot, @mentions it or replies to one of its
 * messages, so the person sees they were heard while the agent is still being woken. It costs no
 * tokens: the bot does it by itself.
 *
 * Discord shows typing for about 10 seconds per signal, so the signal is repeated until the bot
 * posts or reacts in that channel, or until {@code TYPING_MAX_SECONDS} (default 60) has passed.
 * A DM that only says thanks or ok is skipped, since it usually gets no written answer.
 * {@code TYPING_INDICATOR=off} turns the automatic behavior off; the {@code send_typing} tool
 * still works for an agent that wants to show it is working on something long.
 */
@Service
public class TypingService extends ListenerAdapter implements DisposableBean {

    private static final Pattern NO_REPLY_EXPECTED = Pattern.compile(
            "^[\\W_]*(ok|okay|k|kk|thanks|thank you|ty|thx|got it|gotcha|copy|will do|sounds good|np|mahalo|shoots)?[\\W_]*$",
            Pattern.CASE_INSENSITIVE);

    private final JDA jda;
    private final DmInboxService inbox;
    private final boolean automatic;
    private final long maxMillis;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "typing-indicator");
        t.setDaemon(true);
        return t;
    });
    /** channel ID -> the repeating signal for that channel. */
    private final Map<String, ScheduledFuture<?>> active = new ConcurrentHashMap<>();

    public TypingService(JDA jda,
                         DmInboxService inbox,
                         @Value("${TYPING_INDICATOR:on}") String setting,
                         @Value("${TYPING_MAX_SECONDS:60}") String maxSeconds) {
        this.jda = jda;
        this.inbox = inbox;
        this.automatic = setting == null || !setting.trim().equalsIgnoreCase("off");
        long seconds = 60;
        try {
            seconds = Math.max(5, Math.min(300, Long.parseLong(maxSeconds.trim())));
        } catch (Exception ex) {
            seconds = 60;
        }
        this.maxMillis = seconds * 1000;
        jda.addEventListener(this);
        System.out.println("Typing indicator: " + (automatic ? "on for DMs, mentions and replies to the bot, up to " + seconds + "s" : "automatic off"));
    }

    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        try {
            Message message = event.getMessage();
            User author = message.getAuthor();
            long self = jda.getSelfUser().getIdLong();
            if (author.getIdLong() == self) {
                stop(message.getChannel().getId()); // the bot answered
                return;
            }
            if (!automatic || author.isBot()) {
                return;
            }
            boolean wanted;
            if (event.getChannelType() == ChannelType.PRIVATE) {
                // Only for people whose DMs reach an agent, and not for a bare "thanks".
                wanted = inbox.dmRouteGuildId(author) != null
                        && !(message.getAttachments().isEmpty() && NO_REPLY_EXPECTED.matcher(message.getContentRaw().trim()).matches());
            } else if (message.isFromGuild()) {
                boolean reply = false;
                Message referenced = message.getReferencedMessage();
                if (referenced != null && referenced.getAuthor().getIdLong() == self) {
                    reply = true;
                }
                wanted = inbox.isRouted(message.getGuild().getId())
                        && (reply || message.getMentions().isMentioned(jda.getSelfUser(), Message.MentionType.USER));
            } else {
                wanted = false;
            }
            if (wanted) {
                start(message.getChannel(), maxMillis);
            }
        } catch (Exception ex) {
            // never let a cosmetic feature disturb message handling
        }
    }

    @Override
    public void onMessageReactionAdd(MessageReactionAddEvent event) {
        if (event.getUserIdLong() == jda.getSelfUser().getIdLong()) {
            stop(event.getChannel().getId()); // the bot acknowledged with a reaction instead of a reply
        }
    }

    private void start(MessageChannel channel, long forMillis) {
        String id = channel.getId();
        stop(id);
        long until = System.currentTimeMillis() + forMillis;
        ScheduledFuture<?> task = scheduler.scheduleAtFixedRate(() -> {
            if (System.currentTimeMillis() >= until) {
                stop(id);
                return;
            }
            try {
                channel.sendTyping().queue(null, err -> stop(id));
            } catch (Exception ex) {
                stop(id);
            }
        }, 0, 8, TimeUnit.SECONDS);
        active.put(id, task);
    }

    private void stop(String channelId) {
        ScheduledFuture<?> task = active.remove(channelId);
        if (task != null) {
            task.cancel(false);
        }
    }

    @Tool(name = "send_typing", description = "Show the typing indicator in a channel or DM while you work on something that takes a while, so people can see a reply is coming. Give channelId, or userId for a DM. It runs for seconds (default 20, max 120) and stops by itself as soon as the bot posts or reacts there. The bot already does this automatically when someone DMs it, mentions it or replies to it, so call this only for longer work.", resultConverter = RawTextResult.class)
    public String sendTyping(@ToolParam(description = "Channel ID", required = false) String channelId,
                             @ToolParam(description = "User ID, for a DM", required = false) String userId,
                             @ToolParam(description = "How long, 5-120 seconds (default 20)", required = false) String seconds) {
        MessageChannel channel;
        if (channelId != null && !channelId.isBlank()) {
            channel = jda.getChannelById(MessageChannel.class, channelId.trim());
            if (channel == null) {
                throw new IllegalArgumentException("Channel not found by channelId");
            }
        } else if (userId != null && !userId.isBlank()) {
            channel = jda.retrieveUserById(userId.trim()).complete().openPrivateChannel().complete();
        } else {
            throw new IllegalArgumentException("Give channelId, or userId for a DM");
        }
        long s = 20;
        if (seconds != null && !seconds.isBlank()) {
            try {
                s = Math.max(5, Math.min(120, Long.parseLong(seconds.trim())));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("seconds must be a number");
            }
        }
        start(channel, s * 1000);
        return "Typing shown for up to " + s + " seconds.";
    }

    @Override
    public void destroy() {
        scheduler.shutdownNow();
    }
}
