package dev.saseq.services;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The rules behind wake labels, context, quiet hours, digests, the retry queue and the no-action figures. */
class WakeLogicTest {

    private static final ZoneId HST = ZoneId.of("Pacific/Honolulu");

    private static long at(int day, int hour, int minute) {
        return ZonedDateTime.of(2026, 12, day, hour, minute, 0, 0, HST).toInstant().toEpochMilli();
    }

    // ---- labels ----

    @Test
    void labelsFollowWhyTheMessageWasPushed() {
        assertEquals("urgent", WakeLabels.attention(WakeLabels.URGENT_KEYWORD, false));
        assertEquals("urgent", WakeLabels.attention(WakeLabels.URGENT_KEYWORD, true));
        for (String reason : List.of(WakeLabels.MENTION, WakeLabels.REPLY_TO_BOT, WakeLabels.DM, WakeLabels.LOOKS_ADDRESSED,
                WakeLabels.FAST_CHANNEL)) {
            assertEquals("respond", WakeLabels.attention(reason, false), reason);
        }
        assertEquals("fyi", WakeLabels.attention(WakeLabels.WATCHED_CHANNEL, false));
        assertEquals("fyi", WakeLabels.attention(WakeLabels.EDIT, false));
        assertEquals("fyi", WakeLabels.attention(WakeLabels.DM, true)); // a DM that only says thanks
        assertEquals("fyi", WakeLabels.attention(null, false));
    }

    @Test
    void channelReasonPicksTheStrongest() {
        assertEquals(WakeLabels.URGENT_KEYWORD, WakeLabels.channelReason(true, true, true, true, true));
        assertEquals(WakeLabels.MENTION, WakeLabels.channelReason(false, true, true, true, true));
        assertEquals(WakeLabels.REPLY_TO_BOT, WakeLabels.channelReason(false, false, true, true, true));
        assertEquals(WakeLabels.LOOKS_ADDRESSED, WakeLabels.channelReason(false, false, false, true, true));
        assertEquals(WakeLabels.FAST_CHANNEL, WakeLabels.channelReason(false, false, false, false, true));
        assertEquals(WakeLabels.WATCHED_CHANNEL, WakeLabels.channelReason(false, false, false, false, false));
        // a batch keeps the strongest reason among its messages, whatever order they came in
        assertEquals(WakeLabels.MENTION, WakeLabels.stronger(WakeLabels.WATCHED_CHANNEL, WakeLabels.MENTION));
        assertEquals(WakeLabels.MENTION, WakeLabels.stronger(WakeLabels.MENTION, WakeLabels.WATCHED_CHANNEL));
        assertEquals(WakeLabels.FAST_CHANNEL, WakeLabels.stronger(null, WakeLabels.FAST_CHANNEL));
        assertTrue(WakeLabels.addressedToBot(WakeLabels.DM));
        assertTrue(WakeLabels.addressedToBot(WakeLabels.LOOKS_ADDRESSED));
        assertFalse(WakeLabels.addressedToBot(WakeLabels.FAST_CHANNEL));
        assertFalse(WakeLabels.addressedToBot(WakeLabels.URGENT_KEYWORD));
    }

    @Test
    void eventsAreRespondUnlessKnownToNeedNothing() {
        assertEquals("fyi", WakeLabels.eventAttention("approval_resolved"));
        assertEquals("fyi", WakeLabels.eventAttention("channel_digest"));
        assertEquals("fyi", WakeLabels.eventAttention("test_ping"));
        assertEquals("respond", WakeLabels.eventAttention("button_clicked"));
        assertEquals("respond", WakeLabels.eventAttention("no_reply"));
        assertEquals("respond", WakeLabels.eventAttention("something_new"));
    }

    // ---- context ----

    @Test
    void contextStartsAtTheBotsLastPost() {
        // 10 earlier messages, the bot spoke at index 7: keep at least 6, so start at 4
        boolean[] bot = new boolean[10];
        bot[7] = true;
        int[] len = {100, 100, 100, 100, 100, 100, 100, 100, 100, 100};
        assertArrayEquals(new int[] {4, 1}, WakeLabels.contextWindow(bot, len, 6, 3000));
        // the bot spoke long ago (index 1): everything since rides along
        boolean[] early = new boolean[10];
        early[1] = true;
        assertArrayEquals(new int[] {1, 1}, WakeLabels.contextWindow(early, len, 6, 3000));
        // the bot is not in the window at all: everything fetched, and the context is not complete
        assertArrayEquals(new int[] {0, 0}, WakeLabels.contextWindow(new boolean[10], len, 6, 3000));
        // over the size limit: the oldest are dropped, and the context no longer reaches the bot's post
        assertArrayEquals(new int[] {5, 0}, WakeLabels.contextWindow(early, len, 6, 500));
        // one huge message still goes out alone
        assertArrayEquals(new int[] {2, 0}, WakeLabels.contextWindow(new boolean[3], new int[] {10, 10, 9000}, 6, 500));
        // nothing earlier at all
        assertArrayEquals(new int[] {0, 0}, WakeLabels.contextWindow(new boolean[0], new int[0], 6, 3000));
    }

    // ---- quiet hours and digest times ----

    @Test
    void quietHoursCrossMidnight() {
        assertTrue(WakeSettings.inQuiet("22:00-05:00", HST, at(23, 23, 0)));
        assertTrue(WakeSettings.inQuiet("22:00-05:00", HST, at(24, 4, 59)));
        assertFalse(WakeSettings.inQuiet("22:00-05:00", HST, at(24, 5, 0)));
        assertFalse(WakeSettings.inQuiet("22:00-05:00", HST, at(23, 21, 59)));
        assertTrue(WakeSettings.inQuiet("13:00-14:00", HST, at(23, 13, 30)));
        assertFalse(WakeSettings.inQuiet("", HST, at(23, 23, 0)));
        assertEquals(at(24, 5, 0), WakeSettings.quietEnd("22:00-05:00", HST, at(23, 23, 0)));
        assertEquals(at(24, 5, 0), WakeSettings.quietEnd("22:00-05:00", HST, at(24, 1, 0)));
        // the same instant is not quiet in Texas, four hours ahead: 3 AM Honolulu is 7 AM Chicago
        assertFalse(WakeSettings.inQuiet("22:00-05:00", ZoneId.of("America/Chicago"), at(24, 3, 0)));
        assertThrows(IllegalArgumentException.class, () -> WakeSettings.parseRange("22:00"));
        assertThrows(IllegalArgumentException.class, () -> WakeSettings.parseRange("22:00-22:00"));
        assertThrows(IllegalArgumentException.class, () -> WakeSettings.parseRange("25:00-05:00"));
    }

    @Test
    void heldMessagesGoOutAtTheNextDigestOrWhenQuietHoursEnd() {
        String times = "08:00,12:00,16:00,20:00";
        assertEquals(at(23, 12, 0), WakeSettings.nextRelease("", times, HST, at(23, 9, 15)));
        assertEquals(at(24, 8, 0), WakeSettings.nextRelease("", times, HST, at(23, 20, 0))); // exactly at a time: the next one
        // during quiet hours: when they end
        assertEquals(at(24, 5, 0), WakeSettings.nextRelease("22:00-05:00", times, HST, at(23, 23, 30)));
        // a digest time that falls inside quiet hours waits for their end
        assertEquals(at(24, 5, 0), WakeSettings.nextRelease("19:00-05:00", times, HST, at(23, 18, 0)));
        assertEquals("08:00,12:00", String.join(",", WakeSettings.parseTimes("12:00, 8:00,12:00").stream().map(Object::toString).toList()));
    }

    @Test
    void optionsAreCheckedSavedAndReloaded() throws Exception {
        Path file = Files.createTempDirectory("wake-options").resolve("wake-options.txt");
        WakeSettings settings = new WakeSettings(file, HST);
        assertEquals("", settings.of("1").quietHours);
        assertEquals(20, settings.of("1").contextMessages);
        assertFalse(settings.inQuietHours("1", at(23, 23, 0)));
        settings.update("1", "America/Chicago", "22:00 - 5:00", null, 6, null);
        assertThrows(IllegalArgumentException.class, () -> settings.update("1", "Mars/Olympus", null, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> settings.update("1", null, null, null, 99, null));
        WakeSettings reloaded = new WakeSettings(file, HST);
        assertEquals("22:00-05:00", reloaded.of("1").quietHours);
        assertEquals("America/Chicago", reloaded.zone("1").getId());
        assertEquals(6, reloaded.of("1").contextMessages);
        assertEquals(WakeSettings.DEFAULT_DIGEST_TIMES, reloaded.of("1").digestTimes);
        assertEquals(HST, reloaded.zone("2"));
        reloaded.update("1", null, "off", null, null, null);
        assertEquals("", reloaded.of("1").quietHours);
        assertEquals(6, reloaded.of("1").contextMessages); // other options untouched
    }

    @Test
    void onlyOrdinaryMessagesWaitForTheDigest() {
        // digest channel: held unless it looks addressed to the bot
        assertTrue(WakePolicy.holdForDigest(true, false, false, false));
        assertFalse(WakePolicy.holdForDigest(true, false, false, true));
        // quiet hours: held even if it looks addressed, in any watched channel
        assertTrue(WakePolicy.holdForDigest(false, true, false, true));
        // a mention, a reply to the bot or a safety keyword is never held
        assertFalse(WakePolicy.holdForDigest(true, true, true, false));
        // neither digest channel nor quiet hours: the normal modes apply
        assertFalse(WakePolicy.holdForDigest(false, false, false, false));
    }

    @Test
    void digestBufferSurvivesARestartAndReplacesEdits() throws Exception {
        Path file = Files.createTempDirectory("wake-digest").resolve("wake-digest.txt");
        WakeDigest digest = new WakeDigest(file);
        digest.add("g1", new WakeDigest.Line("c1", "attendance", "m1", "u1", "Ana", 1000, "first\tdraft\nline two", 0, false, true), 9000);
        digest.add("g1", new WakeDigest.Line("c2", "team-chat", "m2", "u2", "Ben", 2000, "second", 2, false, false), 5000);
        // an edit replaces the text but keeps that the original needed handling
        assertTrue(digest.replaceIfHeld("g1", new WakeDigest.Line("c1", "attendance", "m1", "u1", "Ana", 5555, "first, corrected", 0, true, false)));
        assertFalse(digest.replaceIfHeld("g1", new WakeDigest.Line("c1", "attendance", "m9", "u1", "Ana", 1000, "x", 0, true, false)));
        assertTrue(digest.dueGuilds(4999).isEmpty());
        assertEquals(List.of("g1"), digest.dueGuilds(5000)); // the earliest due time wins

        WakeDigest reloaded = new WakeDigest(file);
        assertEquals(2, reloaded.size("g1"));
        assertEquals(List.of("g1"), reloaded.dueGuilds(5000));
        List<WakeDigest.Line> lines = reloaded.take("g1");
        assertEquals("first, corrected", lines.get(0).text());
        assertTrue(lines.get(0).edited());
        assertTrue(lines.get(0).respond());
        assertEquals(1000L, lines.get(0).at());
        assertFalse(lines.get(1).respond());
        assertEquals(2, lines.get(1).files());
        assertEquals(0, reloaded.size("g1"));
        assertTrue(new WakeDigest(file).dueGuilds(Long.MAX_VALUE).isEmpty());
    }

    // ---- first-come questions with places ----

    @Test
    void placesGoToTheFirstTapsAndOnePersonHoldsOne() {
        assertEquals(ClaimRules.Result.CLAIMED_AND_FULL, ClaimRules.decide(List.of(), "a", 1, false));
        assertEquals(ClaimRules.Result.ALREADY_FULL, ClaimRules.decide(List.of("a"), "b", 1, true));
        // three seats: two taps leave one, the third closes it, the fourth is too late
        assertEquals(ClaimRules.Result.CLAIMED, ClaimRules.decide(List.of(), "a", 3, false));
        assertEquals(ClaimRules.Result.CLAIMED, ClaimRules.decide(List.of("a"), "b", 3, false));
        assertEquals(ClaimRules.Result.CLAIMED_AND_FULL, ClaimRules.decide(List.of("a", "b"), "c", 3, false));
        assertEquals(ClaimRules.Result.ALREADY_FULL, ClaimRules.decide(List.of("a", "b", "c"), "d", 3, true));
        // the same person cannot take two seats, even while seats remain
        assertEquals(ClaimRules.Result.ALREADY_CLAIMED, ClaimRules.decide(List.of("a"), "a", 3, false));
        assertEquals(1, ClaimRules.slots(null));
        assertEquals(3, ClaimRules.slots(" 3 "));
        assertThrows(IllegalArgumentException.class, () -> ClaimRules.slots("0"));
        assertThrows(IllegalArgumentException.class, () -> ClaimRules.slots("26"));
        assertThrows(IllegalArgumentException.class, () -> ClaimRules.slots("three"));
    }

    @Test
    void theOthersAreNotToldWhoTookItUnlessAsked() {
        assertEquals("This has been filled.", ClaimRules.closedLine(false, "Claim", List.of("Ana"), null, "5:41 PM"));
        assertEquals("This shift is covered. Thanks!", ClaimRules.closedLine(false, "Claim", List.of("Ana"), " This shift is covered. Thanks! ", "5:41 PM"));
        assertEquals("**Claim**: Ana, Ben, 5:41 PM", ClaimRules.closedLine(true, "Claim", List.of("Ana", "Ben"), null, "5:41 PM"));
        assertEquals("**Claim**: Ana, 5:41 PM", ClaimRules.ownLine("Claim", "Ana", "5:41 PM", 1, 1));
        assertEquals("**Claim**: Ben, 5:42 PM (2 of 3)", ClaimRules.ownLine("Claim", "Ben", "5:42 PM", 2, 3));
    }

    // ---- monthly schedules ----

    @Test
    void monthlyRepeatsAreReadFromPlainWording() {
        assertEquals("monthly:15", MonthlyRule.parse("monthly:15"));
        assertEquals("monthly:1", MonthlyRule.parse("Monthly on the 1st"));
        assertEquals("monthly:last", MonthlyRule.parse("monthly:last"));
        assertEquals("monthly:last", MonthlyRule.parse("monthly last day"));
        assertEquals("monthly:last-tue", MonthlyRule.parse("monthly: last Tuesday"));
        assertEquals("monthly:2nd-last-tue", MonthlyRule.parse("monthly:2nd-last-tue"));
        assertEquals("monthly:2nd-last-tue", MonthlyRule.parse("monthly second to last tuesday"));
        assertEquals("monthly:1st-mon", MonthlyRule.parse("monthly:first monday"));
        assertEquals("monthly:3rd-fri", MonthlyRule.parse("monthly:3rd-fri"));
        assertTrue(MonthlyRule.isMonthly(" Monthly:15"));
        assertFalse(MonthlyRule.isMonthly("weekdays"));
        assertFalse(MonthlyRule.isMonthly(null));
        assertThrows(IllegalArgumentException.class, () -> MonthlyRule.parse("monthly"));
        assertThrows(IllegalArgumentException.class, () -> MonthlyRule.parse("monthly:32"));
        assertThrows(IllegalArgumentException.class, () -> MonthlyRule.parse("monthly:sometimes"));
        assertThrows(IllegalArgumentException.class, () -> MonthlyRule.parse("monthly:3rd-last-tue"));
    }

    @Test
    void monthlyRepeatsLandOnTheRightDay() {
        java.time.LocalTime nine = java.time.LocalTime.of(9, 0);
        // December 2026: the 1st is a Tuesday, the last Tuesday is the 29th, the second-to-last the 22nd
        assertEquals(at(29, 9, 0), MonthlyRule.next("monthly:last-tue", nine, HST, at(23, 10, 0)));
        assertEquals(at(22, 9, 0), MonthlyRule.next("monthly:2nd-last-tue", nine, HST, at(1, 0, 0)));
        assertEquals(at(7, 9, 0), MonthlyRule.next("monthly:1st-mon", nine, HST, at(1, 0, 0)));
        assertEquals(at(31, 9, 0), MonthlyRule.next("monthly:last", nine, HST, at(23, 10, 0)));
        assertEquals(at(15, 9, 0), MonthlyRule.next("monthly:15", nine, HST, at(15, 8, 59)));
        // already past this month's: January 2027 (the last Tuesday is the 26th; the 15th is the 15th)
        long jan26 = ZonedDateTime.of(2027, 1, 26, 9, 0, 0, 0, HST).toInstant().toEpochMilli();
        assertEquals(jan26, MonthlyRule.next("monthly:last-tue", nine, HST, at(29, 9, 0)));
        long jan15 = ZonedDateTime.of(2027, 1, 15, 9, 0, 0, 0, HST).toInstant().toEpochMilli();
        assertEquals(jan15, MonthlyRule.next("monthly:15", nine, HST, at(15, 9, 0)));
        // the 31st in a 28-day month is its last day
        long feb28 = ZonedDateTime.of(2027, 2, 28, 9, 0, 0, 0, HST).toInstant().toEpochMilli();
        long jan31 = ZonedDateTime.of(2027, 1, 31, 9, 0, 0, 0, HST).toInstant().toEpochMilli();
        assertEquals(feb28, MonthlyRule.next("monthly:31", nine, HST, jan31));
        // a 5th Monday: December 2026 has none (Mondays are 7, 14, 21, 28), so it waits for March 2027
        long mar29 = ZonedDateTime.of(2027, 3, 29, 9, 0, 0, 0, HST).toInstant().toEpochMilli();
        assertEquals(mar29, MonthlyRule.next("monthly:5th-mon", nine, HST, at(1, 0, 0)));
    }

    // ---- tool usage ----

    @Test
    void toolUsageSurvivesARestartAndAddsUpByDay() throws Exception {
        Path file = Files.createTempDirectory("tool-usage").resolve("tool-usage.txt");
        UsageLedger ledger = new UsageLedger(file);
        ledger.add("2026-12-22", "read_messages", 4000, 200, false);
        ledger.add("2026-12-23", "read_messages", 6000, 300, false);
        ledger.add("2026-12-23", "read_messages", 0, 50, true);
        ledger.add("2026-12-23", "search_all", 900, 20, false);
        ledger.save(null);

        UsageLedger reloaded = new UsageLedger(file);
        assertEquals("2026-12-22", reloaded.firstDay());
        long[] reads = reloaded.totals("2026-12-22").get("read_messages");
        assertEquals(3L, reads[0]);      // calls
        assertEquals(10000L, reads[1]);  // bytes
        assertEquals(1L, reads[3]);      // errors
        assertEquals(6000L, reads[4]);   // largest single response
        assertEquals(2L, reloaded.totals("2026-12-23").get("read_messages")[0]); // today only
        assertEquals(6900L, reloaded.byDay("2026-12-22").get("2026-12-23")[1]);
        reloaded.save("2026-12-23"); // older days are dropped
        assertEquals("2026-12-23", new UsageLedger(file).firstDay());
        reloaded.clear();
        assertNull(new UsageLedger(file).firstDay());
    }

    // ---- retry queue ----

    @Test
    void undeliveredWakesAreRetriedWithLongerWaitsThenGivenUp() throws Exception {
        Path file = Files.createTempDirectory("wake-queue").resolve("wake-queue.txt");
        WakeOutbox outbox = new WakeOutbox(file);
        long t0 = 1_000_000;
        assertTrue(outbox.add("g1", "channel_message", "label one", "{\"a\":1,\"isRetry\":true}", List.of(), List.of("m1"), t0));
        assertTrue(outbox.carries("m1"));
        assertFalse(outbox.carries("m2"));
        assertTrue(outbox.takeDue(t0 + 29_000, 5).isEmpty()); // first try after 30 seconds
        List<WakeOutbox.Item> due = outbox.takeDue(t0 + 30_000, 5);
        assertEquals(1, due.size());
        assertTrue(outbox.takeDue(t0 + 30_000, 5).isEmpty()); // being sent: not handed out twice
        outbox.failed(due.get(0), t0 + 31_000);
        assertEquals(t0 + 31_000 + 120_000, due.get(0).nextAt()); // then 2 minutes
        assertEquals(30_000, WakeOutbox.delayAfter(0));
        assertEquals(300_000, WakeOutbox.delayAfter(2));
        assertEquals(900_000, WakeOutbox.delayAfter(50)); // capped at 15 minutes
        assertFalse(WakeOutbox.expired(due.get(0), t0 + WakeOutbox.MAX_AGE_MILLIS));
        assertTrue(WakeOutbox.expired(due.get(0), t0 + WakeOutbox.MAX_AGE_MILLIS + 1));

        // a restart keeps the queue and tries everything at once
        WakeOutbox reloaded = new WakeOutbox(file);
        assertEquals(1, reloaded.size("g1"));
        List<WakeOutbox.Item> again = reloaded.takeDue(t0 + 32_000, 5);
        assertEquals(1, again.size());
        assertEquals("{\"a\":1,\"isRetry\":true}", again.get(0).body);
        assertEquals(List.of("m1"), again.get(0).messageIds);
        reloaded.delivered(again.get(0));
        assertEquals(0, new WakeOutbox(file).size());

        assertEquals("{\"a\":1,\"isRetry\":true,\"delayedSeconds\":95}", WakeOutbox.lateBody("{\"a\":1,\"isRetry\":true}", 95));
        assertFalse(outbox.add("g1", "x", "too big", "x".repeat(WakeOutbox.MAX_BODY_CHARS + 1), List.of(), List.of(), t0));
    }

    @Test
    void aBusyServerDoesNotStarveTheOthers() {
        WakeOutbox outbox = new WakeOutbox(null);
        for (int i = 0; i < 8; i++) {
            outbox.add("g1", "channel_message", "g1-" + i, "{}", List.of(), List.of(), 0);
        }
        outbox.add("g2", "channel_message", "g2-0", "{}", List.of(), List.of(), 0);
        List<WakeOutbox.Item> due = outbox.takeDue(60_000, 5);
        assertEquals(6, due.size()); // five for g1, one for g2
        assertEquals(1, due.stream().filter(i -> i.guildId.equals("g2")).count());
    }

    @Test
    void retriableFailuresAreOutagesNotRejections() {
        assertTrue(DmInboxService.retriable(500));
        assertTrue(DmInboxService.retriable(503));
        assertTrue(DmInboxService.retriable(429));
        assertTrue(DmInboxService.retriable(408));
        assertFalse(DmInboxService.retriable(400));
        assertFalse(DmInboxService.retriable(401));
        assertFalse(DmInboxService.retriable(404));
    }

    // ---- no-action tracking ----

    @Test
    void aWakeCountsAsActedOnlyIfTheBotActsThereAfterwards() {
        WakeOutcomes outcomes = new WakeOutcomes();
        long t0 = 10_000_000;
        outcomes.noteBotAction("chan-a", t0 - 1000);       // before the wake: does not count
        outcomes.noteWake("g1", "amzn-leads", "chan-a", t0);
        outcomes.noteWake("g1", "shift-swap", "chan-b", t0);
        outcomes.noteWake("g1", "DM", "dm-1", t0);
        outcomes.noteBotAction("chan-b", t0 + 60_000);     // replied a minute later
        outcomes.noteBotAction("dm-2", t0 + 60_000);       // acted in a different DM
        assertTrue(outcomes.settle(t0 + WakeOutcomes.WINDOW_MILLIS - 1).isEmpty()); // not judged before ten minutes
        List<WakeOutcomes.Result> results = outcomes.settle(t0 + WakeOutcomes.WINDOW_MILLIS);
        assertEquals(3, results.size());
        assertFalse(results.get(0).acted());
        assertTrue(results.get(1).acted());
        assertFalse(results.get(2).acted());
        assertTrue(outcomes.settle(t0 + 2 * WakeOutcomes.WINDOW_MILLIS).isEmpty()); // each wake is judged once
    }
}
