package dev.saseq.services;

import net.dv8tion.jda.api.entities.emoji.Emoji;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checks for the rules that decide who gets tagged, what counts as an acknowledgement, and when things run. */
class PureLogicTest {

    @Test
    void namesBecomeTagsOnlyWhenUnambiguous() {
        Map<String, String> people = new HashMap<>();
        people.put("madi zubatch", "<@1>");
        people.put("unwoundriver", "<@1>");
        people.put("christian romero", "<@2>");
        people.put("christian", ""); // two people share it
        people.put("leo", "<@3>");
        people.put("full access", "<@&9>");
        Map<String, String> channels = Map.of("shift-swap", "<#50>", "general", "<#51>");
        int longest = 16;
        assertEquals("Hey <@1> can you cover?", MessageService.applyMentions("Hey @Madi Zubatch can you cover?", people, longest, channels));
        assertEquals("<@2>, see <#50>.", MessageService.applyMentions("@christian romero, see #shift-swap.", people, longest, channels));
        assertEquals("@Christian please check", MessageService.applyMentions("@Christian please check", people, longest, channels));
        assertEquals("email me at bob@leo.com", MessageService.applyMentions("email me at bob@leo.com", people, longest, channels));
        assertEquals("<@3>'s van and @Leonard", MessageService.applyMentions("@Leo's van and @Leonard", people, longest, channels));
        assertEquals("cc <@&9> and @everyone", MessageService.applyMentions("cc @Full Access and @everyone", people, longest, channels));
        assertEquals("already <@123> and <#50> stay", MessageService.applyMentions("already <@123> and <#50> stay", people, longest, channels));
        assertEquals("ticket #12 in <#51>!", MessageService.applyMentions("ticket #12 in #general!", people, longest, channels));
    }

    @Test
    void acknowledgementsAreRecognisedAndAnswersAreNot() {
        for (String ack : List.of("Ok", "Okay.", "okay 👍", "Ty", "Got it", "Thanks for your help", "Copy thanks", "Will do", "👍", "", "Mahalo")) {
            assertTrue(DmInboxService.isAckOnly(ack, false), ack);
        }
        for (String real : List.of("Done ✅", "yes", "no", "Ok, thanks Megan", "I found it!", "Traffic in town is bad",
                "van 12 is making a noise again", "ok can you cover saturday", "Help")) {
            assertFalse(DmInboxService.isAckOnly(real, false), real);
        }
        assertFalse(DmInboxService.isAckOnly("ok", true));
    }

    @Test
    void emojiNamesAndCharactersBothWork() {
        List<Emoji> parsed = EmojiResolver.parse("eyes :salute: 🔥, thumbsup", null, null);
        assertEquals(4, parsed.size());
        assertEquals("👀", parsed.get(0).getFormatted());
        assertEquals("🔥", parsed.get(2).getFormatted());
        assertEquals("👍", parsed.get(3).getFormatted());
        assertThrows(IllegalArgumentException.class, () -> EmojiResolver.parse("", null, null));
    }

    @Test
    void placeholdersFillAndMissingOnesStay() {
        Map<String, String> values = Map.of("first", "Kristan", "route", "CX12");
        assertEquals("Hi Kristan, you are on CX12.", UserService.fill("Hi {first}, you are on {Route}.", values));
        assertEquals("Start at {time}", UserService.fill("Start at {time}", values));
    }

    @Test
    void rosterRefusesSensitiveFields() {
        assertEquals("A1B2", RosterService.parseFields("transporter_id=A1B2; position=Driver").get("transporter_id"));
        assertThrows(IllegalArgumentException.class, () -> RosterService.parseFields("ssn=123-45-6789"));
        assertThrows(IllegalArgumentException.class, () -> RosterService.parseFields("note=his number is 123-45-6789"));
        assertThrows(IllegalArgumentException.class, () -> RosterService.parseFields("pay_rate=22"));
        assertThrows(IllegalArgumentException.class, () -> RosterService.parseFields("home_address=1 Main St"));
        assertThrows(IllegalArgumentException.class, () -> RosterService.parseFields("Pay Rate=22"));
        assertThrows(IllegalArgumentException.class, () -> RosterService.parseFields("cell=555"));
        assertEquals("Kristan F", RosterService.parseFields("payroll_name=Kristan F").get("payroll_name"));
    }

    @Test
    void scheduleTimesAreReadInTheGivenZone() {
        ZoneId hst = ZoneId.of("Pacific/Honolulu");
        long now = ZonedDateTime.of(2026, 12, 23, 16, 0, 0, 0, hst).toInstant().toEpochMilli(); // Wed 4 PM
        assertEquals(ZonedDateTime.of(2026, 12, 24, 6, 30, 0, 0, hst).toInstant().toEpochMilli(), SchedulerService.parseWhen("06:30", hst, now));
        assertEquals(ZonedDateTime.of(2026, 12, 23, 17, 0, 0, 0, hst).toInstant().toEpochMilli(), SchedulerService.parseWhen("17:00", hst, now));
        assertEquals(now + 45 * 60_000, SchedulerService.parseWhen("+45", hst, now));
        assertEquals(ZonedDateTime.of(2026, 12, 25, 9, 0, 0, 0, hst).toInstant().toEpochMilli(), SchedulerService.parseWhen("2026-12-25T09:00", hst, now));
        assertEquals(Instant.parse("2026-12-25T19:00:00Z").toEpochMilli(), SchedulerService.parseWhen("2026-12-25T09:00:00-10:00", hst, now));
        assertThrows(IllegalArgumentException.class, () -> SchedulerService.parseWhen("tomorrow-ish", hst, now));

        Set<DayOfWeek> weekdays = SchedulerService.parseRepeat("weekdays");
        assertEquals(5, weekdays.size());
        assertTrue(SchedulerService.parseRepeat("none").isEmpty());
        assertEquals(Set.of(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY), SchedulerService.parseRepeat("mon, wed,fri"));
        // Wed 4 PM, weekdays at 6:30 -> Thursday 6:30; from Friday 7 AM -> Monday 6:30
        assertEquals(ZonedDateTime.of(2026, 12, 24, 6, 30, 0, 0, hst).toInstant().toEpochMilli(),
                SchedulerService.nextOccurrence(weekdays, LocalTime.of(6, 30), hst, now));
        long fridayMorning = ZonedDateTime.of(2026, 12, 25, 7, 0, 0, 0, hst).toInstant().toEpochMilli();
        assertEquals(ZonedDateTime.of(2026, 12, 28, 6, 30, 0, 0, hst).toInstant().toEpochMilli(),
                SchedulerService.nextOccurrence(weekdays, LocalTime.of(6, 30), hst, fridayMorning));
    }

    @Test
    void uploadsRoundTripAndBadReferencesAreRefused() throws Exception {
        Path dir = Files.createTempDirectory("uploads-test");
        UploadStore store = new UploadStore(dir.toString(), "", "120");
        byte[] data = {1, 2, 3, 4};
        String ref = store.save("../../my chart.png", data);
        assertTrue(ref.matches("upload:[0-9a-f]{16}"));
        UploadStore.Stored back = store.get(ref);
        assertArrayEquals(data, back.data());
        assertFalse(back.name().contains("/"));
        assertThrows(IllegalArgumentException.class, () -> store.get("upload:../../etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> store.get("upload:0000000000000000"));
        assertThrows(IllegalArgumentException.class, () -> store.save("x", new byte[0]));
    }
}
