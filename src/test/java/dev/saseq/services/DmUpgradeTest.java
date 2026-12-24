package dev.saseq.services;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The rules behind the DM upgrades: the typing hold, splitting long messages, contacts, the outgoing checks and command forms. */
class DmUpgradeTest {

    private static final long S = 1000;
    private static final long MIN = 60 * S;
    private static final long HOUR = 60 * MIN;

    // ---- typing hold ----

    @Test
    void aSingleDmStillGoesOutAfterThePlainHold() {
        assertEquals(45 * S, DmHold.fireAt(0, 0, 0, false, 45 * S, 120 * S));
    }

    @Test
    void typingKeepsTheHoldOpenUntilItStops() {
        // still typing at 40s: wait for 15 quiet seconds after the last typing signal
        assertEquals(55 * S, DmHold.fireAt(0, 0, 40 * S, false, 45 * S, 120 * S));
        // typing that stopped long before the plain hold ends changes nothing
        assertEquals(45 * S, DmHold.fireAt(0, 0, 10 * S, false, 45 * S, 120 * S));
    }

    @Test
    void theHoldNeverLastsLongerThanTheCap() {
        assertEquals(120 * S, DmHold.fireAt(0, 100 * S, 118 * S, false, 45 * S, 120 * S));
        assertEquals(90 * S, DmHold.fireAt(0, 0, 89 * S, false, 45 * S, 90 * S));
    }

    @Test
    void aSecondMessageGetsAShortWaitOfItsOwn() {
        // second part arrives at 44s: do not cut it off one second later
        assertEquals(59 * S, DmHold.fireAt(0, 44 * S, 0, false, 45 * S, 120 * S));
    }

    @Test
    void aPictureWithNoWordsWaitsForItsCaption() {
        // picture at 30s with no text: 40 seconds for the caption
        assertEquals(70 * S, DmHold.fireAt(0, 30 * S, 0, true, 45 * S, 120 * S));
        // a picture as the only message is covered by the plain hold
        assertEquals(45 * S, DmHold.fireAt(0, 0, 0, true, 45 * S, 120 * S));
    }

    @Test
    void theTypingHoldCanBeTurnedOff() {
        assertEquals(45 * S, DmHold.fireAt(0, 44 * S, 44 * S, true, 45 * S, 0));
    }

    // ---- long messages ----

    @Test
    void aShortMessageIsLeftAlone() {
        assertEquals(List.of("hello"), MessageSplitter.split("hello"));
        assertEquals(List.of(), MessageSplitter.split(""));
    }

    @Test
    void aLongListIsSplitAtLineBreaksAndNothingIsLost() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 120; i++) {
            sb.append("Van ").append(i).append(": oil change due, tires at 5/32, wipers replaced\n");
        }
        String text = sb.toString().strip();
        List<String> parts = MessageSplitter.split(text);
        assertTrue(parts.size() >= 3, "expected several parts, got " + parts.size());
        for (String p : parts) {
            assertTrue(p.length() <= 2000, "part too long: " + p.length());
            assertTrue(p.startsWith("Van "), "a part should start at a line: " + p.substring(0, 20));
            assertTrue(p.endsWith("replaced"), "a part should end at a line");
        }
        assertEquals(text, String.join("\n", parts));
    }

    @Test
    void paragraphsStayTogetherWhenTheyFit() {
        String a = "A".repeat(900);
        String b = "B".repeat(900);
        String c = "C".repeat(900);
        List<String> parts = MessageSplitter.split(a + "\n\n" + b + "\n\n" + c);
        assertEquals(List.of(a + "\n\n" + b, c), parts);
    }

    @Test
    void textWithNoBreaksIsStillSplit() {
        List<String> parts = MessageSplitter.split("x".repeat(4500));
        assertEquals(4500, parts.stream().mapToInt(String::length).sum());
        assertTrue(parts.stream().allMatch(p -> p.length() <= 2000));
    }

    @Test
    void aCodeBlockThatIsCutIsClosedAndReopened() {
        StringBuilder sb = new StringBuilder("Schedule:\n```\n");
        for (int i = 0; i < 80; i++) {
            sb.append("Mon 12/").append(i % 28 + 1).append("  11:00 AM - 9:00 PM  Honolulu\n");
        }
        sb.append("```");
        List<String> parts = MessageSplitter.split(sb.toString());
        assertTrue(parts.size() >= 2);
        for (String p : parts) {
            assertTrue(p.length() <= 2000);
            int fences = p.split("```", -1).length - 1;
            assertEquals(0, fences % 2, "each part must close the code blocks it opens");
        }
    }

    // ---- contacts ----

    @Test
    void aDmIsAReplyWhenThePersonJustWroteOrIsStillWaiting() throws Exception {
        ContactLedger ledger = new ContactLedger(null);
        long t = 1_000_000_000L;
        assertFalse(ledger.isReply("1", t)); // never wrote
        ledger.noteIncoming("1", t);
        assertTrue(ledger.isReply("1", t + 5 * MIN)); // they just wrote
        assertTrue(ledger.isReply("1", t + 10 * HOUR)); // unanswered, under a day old
        assertFalse(ledger.isReply("1", t + 25 * HOUR)); // unanswered but stale
        ledger.noteOutgoing("1", t + 2 * MIN, true, false);
        assertTrue(ledger.isReply("1", t + 30 * MIN)); // still the same conversation
        assertFalse(ledger.isReply("1", t + 3 * HOUR)); // answered long ago: a new DM is reaching out
    }

    @Test
    void contactsAreCountedPerDayAndABurstIsOne() throws Exception {
        Path dir = Files.createTempDirectory("contacts");
        ContactLedger ledger = new ContactLedger(dir.resolve("dm-contacts.txt"));
        long day = 1_700_000_000_000L;
        assertTrue(ledger.countContact("7", day + 9 * HOUR, "Dispatcher"));
        assertFalse(ledger.countContact("7", day + 9 * HOUR + 30 * S, "Dispatcher")); // second part of the same message
        assertTrue(ledger.countContact("7", day + 14 * HOUR, "DoorDash Discord"));
        assertEquals(2, ledger.countSince("7", day));
        assertEquals(1, ledger.countSince("7", day + 12 * HOUR));
        assertEquals(0, ledger.countSince("8", day));
        // survives a restart, with who made each contact
        ContactLedger again = new ContactLedger(dir.resolve("dm-contacts.txt"));
        assertEquals(2, again.countSince("7", day));
        assertEquals("DoorDash Discord", again.contactsSince("7", day).get(1).owner());
    }

    @Test
    void aClosingThanksIsHeldOnlyAfterAPlainReply() {
        ContactLedger ledger = new ContactLedger(null);
        long t = 2_000_000_000L;
        assertFalse(ledger.thanksMayHold("1", t)); // the bot has said nothing yet

        ledger.noteIncoming("1", t);
        ledger.noteOutgoing("1", t + MIN, ledger.isReply("1", t + MIN), false); // "Got it, I've put in the request."
        assertTrue(ledger.thanksMayHold("1", t + 2 * MIN));

        ledger.noteOutgoing("1", t + 3 * MIN, true, true); // "Which day do you mean?"
        assertFalse(ledger.thanksMayHold("1", t + 4 * MIN)); // "ok" may be the answer

        ledger.noteIncoming("1", t + 5 * MIN);
        ledger.noteOutgoing("1", t + 6 * MIN, true, false); // a plain reply again
        assertFalse(ledger.thanksMayHold("1", t + 7 * MIN)); // the question was minutes ago: stay careful
        assertTrue(ledger.thanksMayHold("1", t + 13 * HOUR));
    }

    @Test
    void anAnswerToOutreachIsNeverHeld() {
        ContactLedger ledger = new ContactLedger(null);
        long t = 3_000_000_000L;
        // 2:50 PM coaching DM, sent unprompted: the driver's "yup" must wake the agent
        ledger.noteOutgoing("9", t, ledger.isReply("9", t), false);
        assertFalse(ledger.thanksMayHold("9", t + 10 * MIN));
        // even after a plain reply in between, a short answer within 12 hours of the outreach wakes
        ledger.noteIncoming("9", t + 11 * MIN);
        ledger.noteOutgoing("9", t + 12 * MIN, true, false);
        assertFalse(ledger.thanksMayHold("9", t + 20 * MIN));
    }

    // ---- outgoing checks ----

    @Test
    void theRosterBlocksPeopleWhoHaveLeft() {
        assertEquals("status: terminated", OutreachRules.blockedBy(Map.of("status", "terminated")));
        assertEquals("status: Resigned 12/1", OutreachRules.blockedBy(Map.of("status", "Resigned 12/1")));
        assertEquals("employment_status: Termed", OutreachRules.blockedBy(Map.of("employment_status", "Termed")));
        assertEquals("do_not_dm: yes", OutreachRules.blockedBy(Map.of("do_not_dm", "yes")));
        assertEquals("status: DoNotContact", OutreachRules.blockedBy(Map.of("status", "DoNotContact")));
        assertEquals("status: do not contact", OutreachRules.blockedBy(Map.of("status", "do not contact")));
        assertEquals("status: DNC", OutreachRules.blockedBy(Map.of("status", "DNC")));
        assertEquals("status: do_not_dm (asked 12/1)", OutreachRules.blockedBy(Map.of("status", "do_not_dm (asked 12/1)")));
        assertNull(OutreachRules.blockedBy(Map.of("status", "donor")));
        assertNull(OutreachRules.blockedBy(Map.of("status", "do not schedule Mondays")));
        assertNull(OutreachRules.blockedBy(Map.of("status", "active")));
        assertNull(OutreachRules.blockedBy(Map.of("status", "on leave", "do_not_dm", "no")));
        assertNull(OutreachRules.blockedBy(Map.of("route", "terminal 4")));
        assertNull(OutreachRules.blockedBy(Map.of()));
    }

    @Test
    void aBlockedPersonNeedsAReasonEvenForAReply() {
        var blocked = OutreachRules.decide(true, "status: terminated", false, false, true, 0, null, false, 0);
        assertEquals(OutreachRules.Action.BLOCKED, blocked.action());
        var allowed = OutreachRules.decide(true, "status: terminated", true, false, true, 0, null, false, 0);
        assertEquals(OutreachRules.Action.SEND, allowed.action());
    }

    @Test
    void theCapSkipsOnlyUnpromptedContacts() {
        assertEquals(OutreachRules.Action.SKIP_CAP, OutreachRules.decide(false, null, false, false, true, 2, 2, false, 0).action());
        assertEquals(OutreachRules.Action.SEND, OutreachRules.decide(false, null, false, false, true, 1, 2, false, 0).action());
        // a reply, an urgent message and one marked as not counting all go through, and none of them counts
        for (var v : List.of(OutreachRules.decide(true, null, false, false, true, 5, 2, false, 0),
                OutreachRules.decide(false, null, false, true, true, 5, 2, false, 0),
                OutreachRules.decide(false, null, false, false, false, 5, 2, false, 0))) {
            assertEquals(OutreachRules.Action.SEND, v.action());
            assertFalse(v.counts());
        }
        assertTrue(OutreachRules.decide(false, null, false, false, true, 0, null, false, 0).counts());
    }

    @Test
    void quietHoursHoldUnpromptedDmsButNotRepliesOrUrgentOnes() {
        var held = OutreachRules.decide(false, null, false, false, true, 0, null, true, 12345L);
        assertEquals(OutreachRules.Action.HOLD_QUIET, held.action());
        assertEquals(12345L, held.releaseAt());
        assertEquals(OutreachRules.Action.SEND, OutreachRules.decide(true, null, false, false, true, 0, null, true, 12345L).action());
        assertEquals(OutreachRules.Action.SEND, OutreachRules.decide(false, null, false, true, true, 0, null, true, 12345L).action());
        // at the cap it is skipped, not queued for the morning
        assertEquals(OutreachRules.Action.SKIP_CAP, OutreachRules.decide(false, null, false, false, true, 2, 2, true, 12345L).action());
    }

    @Test
    void dmOptionsAreCheckedSavedAndKeptApartFromTheOtherOptions() throws Exception {
        Path dir = Files.createTempDirectory("dmopts");
        WakeSettings settings = new WakeSettings(dir.resolve("wake-options.txt"), ZoneId.of("Pacific/Honolulu"));
        assertEquals(120, settings.of("1").typingHoldSeconds);
        assertTrue(settings.of("1").holdDmThanks);
        assertEquals("", settings.of("1").dmQuietHours);

        settings.update("1", "America/Chicago", "22:00-05:00", null, 6, null);
        settings.updateDm("1", "21:00 - 7:00", 90, false);
        assertThrows(IllegalArgumentException.class, () -> settings.updateDm("1", null, 20, null));
        assertThrows(IllegalArgumentException.class, () -> settings.updateDm("1", "nine to five-ish", null, null));

        WakeSettings again = new WakeSettings(dir.resolve("wake-options.txt"), ZoneId.of("Pacific/Honolulu"));
        assertEquals("21:00-07:00", again.of("1").dmQuietHours);
        assertEquals(90, again.of("1").typingHoldSeconds);
        assertFalse(again.of("1").holdDmThanks);
        assertEquals("22:00-05:00", again.of("1").quietHours); // untouched
        assertEquals(6, again.of("1").contextMessages);

        long tenPm = ZonedDateTime.of(2026, 12, 23, 22, 0, 0, 0, ZoneId.of("America/Chicago")).toInstant().toEpochMilli();
        assertTrue(again.inDmQuietHours("1", tenPm));
        assertFalse(again.inDmQuietHours("1", tenPm + 10 * HOUR)); // 8 AM
        assertEquals(tenPm + 9 * HOUR, again.dmQuietEnd("1", tenPm)); // 7 AM the next morning
        assertEquals(tenPm - 22 * HOUR, again.startOfDay("1", tenPm)); // midnight on the server's clock
        again.updateDm("1", "off", 0, true);
        assertFalse(again.inDmQuietHours("1", tenPm));

        // a file written before these options existed still loads, with the defaults
        Files.writeString(dir.resolve("old.txt"), "9\tPacific/Honolulu\t\t08:00,12:00\t20\t3000\n");
        WakeSettings old = new WakeSettings(dir.resolve("old.txt"), ZoneId.of("UTC"));
        assertEquals(120, old.of("9").typingHoldSeconds);
        assertEquals("08:00,12:00", old.of("9").digestTimes);
    }

    // ---- command forms ----

    @Test
    void commandNamesAreTidiedAndChecked() {
        assertEquals("callout", CommandForms.commandName("/Callout"));
        assertEquals("shift-change", CommandForms.commandName(" Shift Change "));
        assertThrows(IllegalArgumentException.class, () -> CommandForms.commandName("call out!"));
        assertThrows(IllegalArgumentException.class, () -> CommandForms.commandName(""));
        assertThrows(IllegalArgumentException.class, () -> CommandForms.commandName("x".repeat(33)));
    }

    @Test
    void fieldsCanBeTextChoicesOrFiles() {
        List<CommandForms.Field> fields = CommandForms.parse(
                "Request | | required | choice: Add a shift, Drop a shift, Swap a shift\n"
                + "Date | e.g. Sat 12/27 | required | short\n"
                + "Reason | | optional | long\n"
                + "Doctor's note | a photo is fine | optional | file\n"
                + "Zone");
        assertEquals(5, fields.size());
        assertEquals(CommandForms.Kind.CHOICE, fields.get(0).kind());
        assertEquals(List.of("Add a shift", "Drop a shift", "Swap a shift"), fields.get(0).choices());
        assertEquals("e.g. Sat 12/27", fields.get(1).hint());
        assertEquals(CommandForms.Kind.LONG, fields.get(2).kind());
        assertFalse(fields.get(2).required());
        assertEquals(CommandForms.Kind.FILE, fields.get(3).kind());
        assertEquals(CommandForms.Kind.SHORT, fields.get(4).kind());
        assertTrue(fields.get(4).required());

        assertThrows(IllegalArgumentException.class, () -> CommandForms.parse("Request | | required | choice: Only one"));
        assertThrows(IllegalArgumentException.class, () -> CommandForms.parse(""));
        assertThrows(IllegalArgumentException.class, () -> CommandForms.parse("A\nB\nC\nD\nE\nF"));
    }

    @Test
    void theReceiptShowsTheAnswersAndTheClosingLine() {
        CommandForms.Field date = CommandForms.parse("Date").get(0);
        assertEquals("Date: Sat 12/27", CommandForms.answerLine(date, " Sat 12/27 "));
        assertNull(CommandForms.answerLine(date, "  "));
        String receipt = CommandForms.receipt("Drop a shift", List.of("Date: Sat 12/27", "Reason: sick"), "Scheduling will confirm by DM.");
        assertTrue(receipt.startsWith("**Drop a shift** received:"));
        assertTrue(receipt.contains("> Date: Sat 12/27"));
        assertTrue(receipt.endsWith("Scheduling will confirm by DM."));
        assertTrue(CommandForms.receipt("T", List.of(), null).endsWith("Thanks, this has been passed along."));
    }
}
