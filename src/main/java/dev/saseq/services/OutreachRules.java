package dev.saseq.services;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * The checks a DM passes before the bot sends it, as pure rules:
 * <ol>
 * <li>a person the roster marks as gone (terminated, resigned and the like), as do-not-contact,
 * or with do_not_dm is not messaged unless the sender gives a reason;</li>
 * <li>with a contact cap, a person who has already had that many unprompted DMs today is skipped;</li>
 * <li>during a server's DM quiet hours an unprompted DM waits until they end.</li>
 * </ol>
 * A reply is never capped or held. {@code urgent} skips the cap and the quiet hours.
 */
public final class OutreachRules {

    public enum Action { SEND, BLOCKED, SKIP_CAP, HOLD_QUIET }

    /**
     * @param action        what to do with the message
     * @param reply         the message answers the person
     * @param counts        the message counts as an unprompted contact once sent
     * @param contactsToday unprompted contacts the person has already had today
     * @param releaseAt     for HOLD_QUIET, when the quiet hours end
     * @param blockedBy     for BLOCKED, the roster value that blocks, e.g. "status: terminated"
     */
    public record Verdict(Action action, boolean reply, boolean counts, int contactsToday, long releaseAt, String blockedBy) {}

    private static final Pattern GONE = Pattern.compile(
            "^(terminated|termed|term|resigned|separated|offboarded|former|fired|quit|no longer employed"
                    + "|do[ _-]?not[ _-]?(contact|dm|message)|dnc)\\b.*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern YES = Pattern.compile("^(yes|y|true|1|on)$", Pattern.CASE_INSENSITIVE);

    private OutreachRules() {
    }

    /**
     * The roster value that says this person should not be messaged, such as "status: terminated"
     * or "do_not_dm: yes", or null when nothing does.
     */
    public static String blockedBy(Map<String, String> roster) {
        if (roster == null || roster.isEmpty()) {
            return null;
        }
        for (String key : new String[] {"status", "employment_status", "employment"}) {
            String v = roster.get(key);
            if (v != null && GONE.matcher(v.trim()).matches()) {
                return key + ": " + v.trim();
            }
        }
        String dnd = roster.get("do_not_dm");
        if (dnd != null && YES.matcher(dnd.trim()).matches()) {
            return "do_not_dm: " + dnd.trim();
        }
        return null;
    }

    /**
     * @param reply          what {@link ContactLedger#isReply} says for this person now
     * @param blockedBy      {@link #blockedBy} for this person
     * @param hasOverride    the sender gave a reason for messaging a blocked person
     * @param urgent         the sender marked the message urgent
     * @param countsAsContact false when the sender says this message should not count as a contact
     * @param contactsToday  unprompted contacts the person has had today
     * @param maxContacts    the sender's cap, or null for none
     * @param inQuiet        the server's DM quiet hours cover this moment
     * @param quietEnd       when they end
     */
    public static Verdict decide(boolean reply, String blockedBy, boolean hasOverride, boolean urgent, boolean countsAsContact,
                                 int contactsToday, Integer maxContacts, boolean inQuiet, long quietEnd) {
        if (blockedBy != null && !hasOverride) {
            return new Verdict(Action.BLOCKED, reply, false, contactsToday, 0, blockedBy);
        }
        boolean counts = !reply && !urgent && countsAsContact;
        if (counts && maxContacts != null && contactsToday >= maxContacts) {
            return new Verdict(Action.SKIP_CAP, reply, true, contactsToday, 0, null);
        }
        if (inQuiet && !reply && !urgent) {
            return new Verdict(Action.HOLD_QUIET, reply, counts, contactsToday, quietEnd, null);
        }
        return new Verdict(Action.SEND, reply, counts, contactsToday, 0, null);
    }
}
