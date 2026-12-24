package dev.saseq.services;

import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.messages.MessagePoll;
import net.dv8tion.jda.api.entities.sticker.StickerItem;
import net.dv8tion.jda.api.entities.User;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Compact, token-light rendering of messages for AI agents.
 *
 * The verbose format used by the read tools spends almost half its characters on message IDs,
 * user IDs, UTC timestamps, code fences and mention legends. Agents rarely need those per
 * message, so the compact form is one line per message: local time, the sender's best name
 * (server nickname, else display name, else username), the text with mentions already resolved,
 * and attachment names. The first and last message IDs are given once per page so paging with
 * before/after still works.
 */
@Component
public class CompactFormatter {

    private final ZoneId zone;
    private final DateTimeFormatter time = DateTimeFormatter.ofPattern("M/d h:mm a");

    public CompactFormatter(@Value("${DISPLAY_TIMEZONE:${DM_LOG_TIMEZONE:Pacific/Honolulu}}") String timezone) {
        ZoneId z;
        try {
            z = ZoneId.of(timezone == null || timezone.isBlank() ? "Pacific/Honolulu" : timezone.trim());
        } catch (Exception ex) {
            z = ZoneId.of("Pacific/Honolulu");
        }
        this.zone = z;
    }

    public ZoneId zone() {
        return zone;
    }

    public String time(OffsetDateTime t) {
        return t.atZoneSameInstant(zone).format(time);
    }

    /** Server nickname, else global display name, else username. */
    public String bestName(User user, Guild guild) {
        if (guild != null) {
            Member m = guild.getMemberById(user.getId());
            if (m != null && m.getNickname() != null && !m.getNickname().isBlank()) {
                return m.getNickname();
            }
        }
        return user.getGlobalName() != null ? user.getGlobalName() : user.getName();
    }

    /** How much of one of the bot's own older posts a slim read keeps. */
    public static final int OWN_POST_LIMIT = 300;

    /**
     * The parts of a message a person would see besides its text: a poll with its answers and
     * votes, the labels of its buttons, and sticker names. Empty when there are none.
     */
    public static String extras(Message m) {
        StringBuilder sb = new StringBuilder();
        try {
            MessagePoll poll = m.getPoll();
            if (poll != null) {
                sb.append("[poll: ").append(poll.getQuestion().getText()).append(" | ");
                boolean first = true;
                for (MessagePoll.Answer a : poll.getAnswers()) {
                    sb.append(first ? "" : ", ").append(a.getText()).append(" ").append(a.getVotes());
                    first = false;
                }
                sb.append(poll.isExpired() ? " | closed]" : " | open]");
            }
            List<Button> buttons = m.getComponentTree().findAll(Button.class);
            if (!buttons.isEmpty()) {
                sb.append(sb.length() == 0 ? "" : " ").append("[buttons: ");
                boolean first = true;
                for (Button b : buttons) {
                    String label = b.getLabel();
                    if (label == null || label.isBlank()) {
                        continue;
                    }
                    sb.append(first ? "" : ", ").append(label);
                    first = false;
                }
                sb.append("]");
            }
            for (StickerItem sticker : m.getStickers()) {
                sb.append(sb.length() == 0 ? "" : " ").append("[sticker: ").append(sticker.getName()).append("]");
            }
        } catch (Exception ex) {
            // a message whose extras cannot be read is still shown by its text
        }
        return sb.toString();
    }

    /** One line: {@code - 10/23 2:16 PM  Name: text [📎 file.png]}. */
    public String line(Message m) {
        return line(m, false, false);
    }

    /**
     * One line, optionally slimmed. {@code slim} shows files by name with the message ID instead
     * of their long signed links (the ID opens them with view_attachment or get_attachment).
     * {@code shorten} cuts the text to {@link #OWN_POST_LIMIT} characters and says how much was
     * left out; it is used for the bot's own older posts, which the reader usually wrote itself.
     */
    public String line(Message m, boolean slim, boolean shorten) {
        Guild guild = m.isFromGuild() ? m.getGuild() : null;
        String text = m.getContentDisplay();
        String extras = extras(m);
        if (text.isBlank()) {
            text = !extras.isEmpty() ? "" : m.getAttachments().isEmpty() ? "(no text)" : "(attachment)";
        }
        if (!extras.isEmpty()) {
            text = text.isBlank() ? extras : text + " " + extras;
        }
        if (shorten && text.length() > OWN_POST_LIMIT) {
            text = text.substring(0, OWN_POST_LIMIT) + " ...(+" + (text.length() - OWN_POST_LIMIT) + " chars)";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("- ").append(time(m.getTimeCreated())).append("  ")
          .append(bestName(m.getAuthor(), guild)).append(": ").append(text.replace("\n", "\n    "));
        if (m.isEdited()) {
            sb.append(" (edited)");
        }
        for (Message.Attachment a : m.getAttachments()) {
            if (slim) {
                sb.append(" [file: ").append(a.getFileName()).append("]");
            } else {
                sb.append(" [📎 ").append(a.getFileName()).append(" ").append(a.getUrl()).append("]");
            }
        }
        if (slim && !m.getAttachments().isEmpty()) {
            sb.append(" (id ").append(m.getId()).append(")");
        }
        return sb.toString();
    }

    /**
     * A page of messages, oldest first, optionally slimmed and held under a size limit.
     * With {@code slim}, files are shown by name and the bot's own posts are shortened, except
     * its three most recent ones on the page, which stay whole so it can see exactly what it last
     * said. With {@code maxChars} above 0 the oldest messages are left off once the page would
     * pass the limit, and the footer says how many and how to get them.
     */
    public String page(List<Message> messagesAnyOrder, boolean slim, int maxChars, long selfId) {
        List<Message> messages = messagesAnyOrder.stream()
                .sorted((a, b) -> a.getTimeCreated().compareTo(b.getTimeCreated()))
                .toList();
        if (messages.isEmpty()) {
            return "No messages.";
        }
        java.util.LinkedList<String> lines = new java.util.LinkedList<>();
        int ownSeen = 0;
        int size = 0;
        int shown = 0;
        Message oldestShown = null;
        for (int i = messages.size() - 1; i >= 0; i--) { // newest to oldest, so the limit drops the oldest
            Message m = messages.get(i);
            boolean own = m.getAuthor().getIdLong() == selfId;
            if (own) {
                ownSeen++;
            }
            String line = line(m, slim, slim && own && ownSeen > 3);
            if (maxChars > 0 && shown > 0 && size + line.length() > maxChars) {
                break;
            }
            lines.addFirst(line);
            size += line.length() + 1;
            shown++;
            oldestShown = m;
        }
        Message last = messages.get(messages.size() - 1);
        StringBuilder out = new StringBuilder(String.join("\n", lines));
        out.append("\n(").append(shown).append(" message(s), times ").append(zone.getId())
           .append("; oldest ID ").append(oldestShown.getId()).append(", newest ID ").append(last.getId());
        if (shown < messages.size()) {
            out.append("; ").append(messages.size() - shown).append(" older message(s) left off to stay under ")
               .append(maxChars).append(" characters: read them with before=").append(oldestShown.getId());
        }
        if (slim) {
            out.append("; slim: files shown by name, open one with view_attachment and its id; older bot posts shortened; slim=false for everything");
        } else {
            out.append("; pass verbose=true for IDs, usernames and mention details");
        }
        return out.append(")").toString();
    }

    /**
     * A page of messages, oldest first, with a one-line footer carrying the IDs needed to page.
     */
    public String page(List<Message> messagesAnyOrder) {
        List<Message> messages = messagesAnyOrder.stream()
                .sorted((a, b) -> a.getTimeCreated().compareTo(b.getTimeCreated()))
                .toList();
        if (messages.isEmpty()) {
            return "No messages.";
        }
        String body = messages.stream().map(this::line).collect(Collectors.joining("\n"));
        Message first = messages.get(0);
        Message last = messages.get(messages.size() - 1);
        return body + "\n(" + messages.size() + " message(s), times " + zone.getId()
                + "; oldest ID " + first.getId() + ", newest ID " + last.getId()
                + "; pass verbose=true for IDs, usernames and mention details)";
    }
}
