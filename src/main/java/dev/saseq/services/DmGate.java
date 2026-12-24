package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.User;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * The one place every DM the bot sends on an agent's behalf passes through before it goes out.
 * It applies {@link OutreachRules} with what the bot knows: the roster (is this person marked as
 * gone), the contact ledger (is this a reply, how many times have they been contacted today), and
 * the server's DM quiet hours. Several agents share the bot, so these checks hold across all of
 * them without any agent keeping its own tally.
 */
@Service
public class DmGate {

    /** Queues a DM (or a bulk DM) to go out later; implemented by the scheduler. Returns the job ID. */
    public interface Holder {
        String hold(String userIds, String guildId, String text, String attachments, boolean silent, String rows,
                    long releaseAt, String owner, boolean countsAsContact, String overrideBlock, boolean bulk);
    }

    /** What the sender asked for. */
    public record Options(String guildId, boolean urgent, boolean countsAsContact, String overrideBlock,
                          Integer maxContacts, boolean ignoreQuiet) {
        public Options withGuild(String guild) {
            return new Options(guild, urgent, countsAsContact, overrideBlock, maxContacts, ignoreQuiet);
        }
    }

    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("EEE M/d h:mm a z", Locale.US);
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    private final JDA jda;
    private final DmInboxService inbox;
    private final RosterService roster;
    private volatile Holder holder;

    public DmGate(JDA jda, DmInboxService inbox, RosterService roster) {
        this.jda = jda;
        this.inbox = inbox;
        this.roster = roster;
    }

    public void setHolder(Holder holder) {
        this.holder = holder;
    }

    /** Reads the tool arguments. Blank means the default: not urgent, counts, no override, no cap. */
    public static Options options(String guildId, String urgent, String countsAsContact, String overrideBlock, String maxContacts) {
        Integer cap = null;
        if (maxContacts != null && !maxContacts.isBlank()) {
            try {
                cap = Integer.parseInt(maxContacts.trim());
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("maxContacts must be a whole number");
            }
            if (cap < 1 || cap > 50) {
                throw new IllegalArgumentException("maxContacts must be between 1 and 50");
            }
        }
        return new Options(guildId == null || guildId.isBlank() ? null : guildId.trim(),
                "true".equalsIgnoreCase(urgent == null ? "" : urgent.trim()),
                !"false".equalsIgnoreCase(countsAsContact == null ? "" : countsAsContact.trim()),
                overrideBlock == null || overrideBlock.isBlank() ? null : overrideBlock.trim(),
                cap, false);
    }

    /** The server whose clock and quiet hours apply to a DM to this person: the one given, or the one that handles their DMs. */
    public String guildFor(String userId, String hint) {
        if (hint != null && !hint.isBlank()) {
            return hint.trim();
        }
        try {
            User u = jda.getUserById(userId);
            if (u == null) {
                u = jda.retrieveUserById(userId).complete();
            }
            return inbox.dmRouteGuildId(u);
        } catch (Exception ex) {
            return null;
        }
    }

    public OutreachRules.Verdict check(String userId, Options o) {
        long now = System.currentTimeMillis();
        String guild = guildFor(userId, o.guildId());
        WakeSettings settings = inbox.settings();
        boolean reply = inbox.contacts().isReply(userId, now);
        String blockedBy = OutreachRules.blockedBy(roster.fieldsOf(userId));
        int today = inbox.contacts().countSince(userId, settings.startOfDay(guild, now));
        boolean inQuiet = !o.ignoreQuiet() && guild != null && settings.inDmQuietHours(guild, now);
        long quietEnd = inQuiet ? settings.dmQuietEnd(guild, now) : 0;
        return OutreachRules.decide(reply, blockedBy, o.overrideBlock() != null, o.urgent(), o.countsAsContact(),
                today, o.maxContacts(), inQuiet, quietEnd);
    }

    /**
     * Call after the DM went out. Counts it as a contact when the verdict said it counts, and
     * returns a short note for the tool result ("" for a reply or an uncounted message).
     */
    public String sent(String userId, OutreachRules.Verdict v, Options o, String owner) {
        if (o.overrideBlock() != null && v.blockedBy() == null && OutreachRules.blockedBy(roster.fieldsOf(userId)) != null) {
            System.out.println("DM to " + userId + " sent although the roster blocks them; reason given: " + o.overrideBlock());
        }
        if (!v.counts()) {
            return "";
        }
        boolean added = inbox.contacts().countContact(userId, System.currentTimeMillis(), owner);
        return " Unprompted DMs to them today: " + (v.contactsToday() + (added ? 1 : 0)) + ".";
    }

    public String blockedText(String who, OutreachRules.Verdict v) {
        return "Not sent: the roster marks " + who + " as " + v.blockedBy() + ", so DMs to them are blocked. "
                + "If this message is still needed (equipment return, final paperwork, answering their question), "
                + "send it alone with overrideBlock set to a short reason.";
    }

    public String capText(String who, OutreachRules.Verdict v, Options o) {
        return who + " has already had " + v.contactsToday() + " unprompted DM(s) today (maxContacts " + o.maxContacts() + ")";
    }

    public String quietText(String userId, Options o, OutreachRules.Verdict v) {
        String guild = guildFor(userId, o.guildId());
        ZonedDateTime now = ZonedDateTime.ofInstant(Instant.now(), inbox.settings().zone(guild));
        return "it is " + now.format(CLOCK) + " in " + inbox.liveName(guild) + ", inside its DM quiet hours ("
                + inbox.settings().of(guild).dmQuietHours + ", until " + showWhen(guild, v.releaseAt()) + ")";
    }

    public String showWhen(String guild, long at) {
        return ZonedDateTime.ofInstant(Instant.ofEpochMilli(at), inbox.settings().zone(guild)).format(SHOW);
    }

    /**
     * Queues an unprompted DM to go out when quiet hours end, and says so. {@code bulk} marks a
     * message from a bulk send, whose placeholders are filled in when it goes out, even for one person. Files that only exist
     * as a short-lived upload cannot wait, so those are refused with what to do instead.
     */
    public String hold(String userIds, Options o, OutreachRules.Verdict v, String text, String attachments, boolean silent,
                       String rows, String owner, boolean bulk) {
        String first = userIds.split(",")[0].trim();
        String why = quietText(first, o, v);
        Holder h = holder;
        if (h == null) {
            return "Not sent: " + why + ". Send it again after that, or pass urgent=true to send it now.";
        }
        if (attachments != null && attachments.contains(UploadStore.PREFIX)) {
            return "Not sent: " + why + ", and an uploaded file cannot wait that long. Keep the file with store_file and "
                    + "send again with its message link, or pass urgent=true to send it now.";
        }
        String guild = guildFor(first, o.guildId());
        String id = h.hold(userIds, guild, text, attachments, silent, rows, v.releaseAt(), owner, o.countsAsContact(), o.overrideBlock(), bulk);
        int people = userIds.split(",").length;
        return "Held, not sent yet: " + why + ". " + (people > 1 ? "The " + people + " DMs go" : "It goes") + " out at "
                + showWhen(guild, v.releaseAt()) + " as scheduled #" + id + " (cancel_scheduled " + id
                + " drops it). Pass urgent=true to send now instead.";
    }
}
