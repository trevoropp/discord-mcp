package dev.saseq.services;

import com.sun.net.httpserver.HttpServer;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Mentions;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.SelfUser;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The whole wake path against a real local HTTP endpoint standing in for an agent: a Discord
 * message goes in, and what the agent would receive comes out and is checked. Every body must be
 * valid JSON (a strict reader parses it), which a hand-built payload could otherwise break.
 */
class WakePathTest {

    private static final String GUILD = "100";
    private static final String FAST_CHANNEL = "200";
    private static final String UNWATCHED_CHANNEL = "300";
    private static final String DIGEST_CHANNEL = "400";
    private static final String BATCHED_CHANNEL = "500";

    private HttpServer server;
    private final List<String> bodies = Collections.synchronizedList(new ArrayList<>());
    private final List<String> secrets = Collections.synchronizedList(new ArrayList<>());
    /** Status codes to answer with, in order; 200 once it is empty. */
    private final ConcurrentLinkedQueue<Integer> statuses = new ConcurrentLinkedQueue<>();
    private JDA jda;
    private Guild guild;
    private Path dir;
    private DmInboxService service;
    private int nextMessageId = 1000;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Integer status = statuses.poll();
            secrets.add(String.valueOf(exchange.getRequestHeaders().getFirst("X-Webhook-Secret")));
            bodies.add(body);
            byte[] reply = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status == null ? 200 : status, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        dir = Files.createTempDirectory("wake-path");
        jda = mock(JDA.class);
        guild = mock(Guild.class);
        when(guild.getId()).thenReturn(GUILD);
        when(guild.getName()).thenReturn("Test Server");
        when(jda.getGuilds()).thenReturn(List.of(guild));
        when(jda.getGuildById(GUILD)).thenReturn(guild);
        SelfUser self = mock(SelfUser.class);
        when(self.getIdLong()).thenReturn(999L);
        when(jda.getSelfUser()).thenReturn(self);
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.destroy();
        }
        server.stop(0);
    }

    private DmInboxService start() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("WEBHOOK_URL_" + GUILD, "http://127.0.0.1:" + server.getAddress().getPort() + "/hook")
                .withProperty("WEBHOOK_SECRET_" + GUILD, "s3cret");
        CompactFormatter compact = new CompactFormatter("Pacific/Honolulu");
        PersonNotesService notes = new PersonNotesService(jda, compact, "", "");
        service = new DmInboxService(jda, compact, notes, env, "X-Webhook-Secret", FAST_CHANNEL, "", "",
                "0", "1", "2", "600", "1800", "on", "off", "", "", "", dir.resolve("dm-inbox.txt").toString());
        service.setWatch(List.of(DIGEST_CHANNEL), DmInboxService.MODE_DIGEST);
        service.setWatch(List.of(BATCHED_CHANNEL), DmInboxService.MODE_BATCHED);
        return service;
    }

    private User person(String id, String name) {
        User user = mock(User.class);
        when(user.getId()).thenReturn(id);
        when(user.getIdLong()).thenReturn(Long.parseLong(id));
        when(user.getName()).thenReturn(name.toLowerCase());
        when(user.getGlobalName()).thenReturn(name);
        return user;
    }

    private Message channelMessage(String channelId, String channelName, User author, String text, boolean mentionsBot) {
        Message m = mock(Message.class);
        String id = String.valueOf(nextMessageId++);
        when(m.getId()).thenReturn(id);
        when(m.getAuthor()).thenReturn(author);
        when(m.getChannelType()).thenReturn(ChannelType.TEXT);
        when(m.isFromGuild()).thenReturn(true);
        when(m.getGuild()).thenReturn(guild);
        MessageChannelUnion channel = mock(MessageChannelUnion.class);
        when(channel.getId()).thenReturn(channelId);
        when(channel.getName()).thenReturn(channelName);
        when(m.getChannel()).thenReturn(channel);
        when(m.getContentRaw()).thenReturn(text);
        when(m.getTimeCreated()).thenReturn(OffsetDateTime.now());
        when(m.getJumpUrl()).thenReturn("https://discord.com/channels/" + GUILD + "/" + channelId + "/" + id);
        // isMentioned takes varargs, so answer it by name instead of matching its arguments
        Mentions mentions = mock(Mentions.class, invocation -> "isMentioned".equals(invocation.getMethod().getName())
                ? (Object) mentionsBot : org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation));
        when(m.getMentions()).thenReturn(mentions);
        return m;
    }

    private Message dm(User author, String text) {
        Message m = mock(Message.class);
        String id = String.valueOf(nextMessageId++);
        when(m.getId()).thenReturn(id);
        when(m.getAuthor()).thenReturn(author);
        when(m.getChannelType()).thenReturn(ChannelType.PRIVATE);
        when(m.isFromGuild()).thenReturn(false);
        String channelId = "dm-" + author.getId(); // read from the mock before stubbing another one
        MessageChannelUnion channel = mock(MessageChannelUnion.class);
        when(channel.getId()).thenReturn(channelId);
        when(m.getChannel()).thenReturn(channel);
        when(m.getContentRaw()).thenReturn(text);
        when(m.getTimeCreated()).thenReturn(OffsetDateTime.now());
        Mentions mentions = mock(Mentions.class);
        when(m.getMentions()).thenReturn(mentions);
        return m;
    }

    private void receive(Message m) {
        MessageReceivedEvent event = mock(MessageReceivedEvent.class);
        when(event.getMessage()).thenReturn(m);
        service.onMessageReceived(event);
    }

    /** Waits for the endpoint to have received this many requests and returns the body of the last of them, parsed. */
    private Map<String, Object> awaitBody(int count) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (bodies.size() < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertTrue(bodies.size() >= count, "expected " + count + " request(s), got " + bodies.size());
        return MiniJson.object(bodies.get(count - 1));
    }

    private void assertNoMoreRequests(int count) throws Exception {
        Thread.sleep(400);
        assertEquals(count, bodies.size(), "unexpected extra request: " + (bodies.size() > count ? bodies.get(count) : ""));
    }

    @Test
    void aFastChannelMessageWakesWithALabelANumberAndTheExtras() throws Exception {
        start();
        service.setJournalProvider((guildId, n) -> List.of("5:10 PM #shift-swap [amazon]: Ana's swap with Ben is approved"));
        service.setRosterProvider(userId -> Map.of("position", "Driver"));
        User ana = person("501", "Ana");
        receive(channelMessage(FAST_CHANNEL, "shift-swap", ana, "Can't make it tomorrow.\nHe said \"sure\" \\ and\ttabbed", false));
        Map<String, Object> body = awaitBody(1);
        assertEquals("s3cret", secrets.get(0));
        assertEquals("channel_message", body.get("type"));
        assertEquals(1L, body.get("wakeSeq"));
        assertEquals(GUILD + "-1", body.get("wakeId"));
        assertEquals(false, body.get("isRetry"));
        assertEquals("respond", body.get("attention"));
        assertEquals("fast_channel", body.get("attentionReason"));
        assertEquals(false, body.get("addressedToBot"));
        assertEquals(false, body.get("deliveredLate"));
        assertNull(body.get("lateReason"));
        assertEquals("Can't make it tomorrow.\nHe said \"sure\" \\ and\ttabbed", body.get("content"));
        assertEquals(FAST_CHANNEL, body.get("channelId"));
        assertEquals("shift-swap", body.get("channelName"));
        assertEquals(List.of(), body.get("recentMessages"));
        assertEquals(false, body.get("contextComplete"));
        assertEquals(List.of("5:10 PM #shift-swap [amazon]: Ana's swap with Ben is approved"), body.get("journalNotes"));
        assertEquals(Map.of("position", "Driver"), body.get("senderRoster"));
        assertEquals(List.of(), body.get("heldMessages"));

        receive(channelMessage(FAST_CHANNEL, "shift-swap", ana, "Actually I can cover Friday", false));
        assertEquals(2L, awaitBody(2).get("wakeSeq")); // numbers only go up, so a gap shows a missed wake
    }

    @Test
    void labelsSayWhyAWakeWasSent() throws Exception {
        start();
        User ben = person("502", "Ben");
        receive(channelMessage(UNWATCHED_CHANNEL, "general", ben, "@Iris what time do we start", true));
        Map<String, Object> mention = awaitBody(1);
        assertEquals("respond", mention.get("attention"));
        assertEquals("mention", mention.get("attentionReason"));
        assertEquals(true, mention.get("addressedToBot"));

        receive(channelMessage(UNWATCHED_CHANNEL, "general", ben, "there was an accident on H1", false));
        Map<String, Object> urgent = awaitBody(2);
        assertEquals("urgent", urgent.get("attention"));
        assertEquals("urgent_keyword", urgent.get("attentionReason"));
        assertEquals(true, urgent.get("urgent"));

        // ordinary talk in an unwatched channel wakes nobody
        receive(channelMessage(UNWATCHED_CHANNEL, "general", ben, "lunch was good", false));
        assertNoMoreRequests(2);

        // ordinary talk in a batched channel is fyi; it goes out once the channel is quiet (1s here)
        receive(channelMessage(BATCHED_CHANNEL, "team-chat", ben, "truck 12 is back", false));
        Map<String, Object> fyi = awaitBody(3);
        assertEquals("fyi", fyi.get("attention"));
        assertEquals("watched_channel", fyi.get("attentionReason"));
        assertEquals(true, fyi.get("batched"));
    }

    @Test
    void aDmIsRespondUnlessItOnlySaysThanks() throws Exception {
        start();
        service.settings().update(GUILD, null, null, null, 0, null); // no context fetch: there is no Discord here
        User cara = person("503", "Cara");
        Member member = mock(Member.class);
        when(guild.getMember(cara)).thenReturn(member);
        receive(dm(cara, "Can I swap my Tuesday?"));
        Map<String, Object> ask = awaitBody(1);
        assertEquals("dm_received", ask.get("type"));
        assertEquals("respond", ask.get("attention"));
        assertEquals("dm", ask.get("attentionReason"));
        assertEquals(true, ask.get("addressedToBot"));
        assertNull(ask.get("guildId"));
        assertEquals(GUILD, ask.get("routedGuildId"));

        receive(dm(cara, "ok thanks!"));
        Map<String, Object> thanks = awaitBody(2);
        assertEquals("fyi", thanks.get("attention"));
        assertEquals("acknowledgement", thanks.get("attentionReason"));
    }

    @Test
    void aClosingThanksInADmWaitsUnlessTheBotAskedSomething() throws Exception {
        start();
        service.settings().update(GUILD, null, null, null, 0, null); // no context fetch: there is no Discord here
        User cara = person("504", "Cara");
        Member member = mock(Member.class);
        when(guild.getMember(cara)).thenReturn(member);
        receive(dm(cara, "Can I swap my Tuesday?"));
        awaitBody(1);

        // The bot answers her with a plain reply, then she closes with thanks: nothing to act on.
        long now = System.currentTimeMillis();
        service.contacts().noteOutgoing("504", now, service.contacts().isReply("504", now), false);
        receive(dm(cara, "ok thanks!"));
        assertNoMoreRequests(1);

        // The bot then asks her something: now a short "ok" is an answer and must wake.
        service.contacts().noteOutgoing("504", System.currentTimeMillis(), true, true);
        receive(dm(cara, "ok"));
        Map<String, Object> answer = awaitBody(2);
        assertEquals("dm_received", answer.get("type"));
        assertEquals("ok", answer.get("content"));
        List<?> held = (List<?>) answer.get("heldMessages");
        assertEquals(1, held.size());
        assertEquals("ok thanks!", ((Map<?, ?>) held.get(0)).get("text"));
        assertEquals(true, ((Map<?, ?>) held.get(0)).get("dm"));
        assertNull(answer.get("replyTo"));
        assertNull(answer.get("campaign"));
    }

    @Test
    void theBotAskingIsRecognisedWithOrWithoutAQuestionMark() {
        assertTrue(DmInboxService.asksSomething("Which day do you mean?"));
        assertTrue(DmInboxService.asksSomething("Reply ok to confirm and I'll submit it."));
        assertTrue(DmInboxService.asksSomething("Let me know what works"));
        assertFalse(DmInboxService.asksSomething("Got it. I've put in the request for Wed 12/23."));
        assertFalse(DmInboxService.asksSomething(null));
    }

    @Test
    void aDmChannelIsRememberedAcrossARestart() throws Exception {
        start();
        service.settings().update(GUILD, null, null, null, 0, null); // no context fetch: there is no Discord here
        User dana = person("506", "Dana");
        Member member = mock(Member.class);
        when(guild.getMember(dana)).thenReturn(member);
        receive(dm(dana, "hello"));
        awaitBody(1);
        assertEquals("506", service.userOfDmChannel("dm-506"));
        assertNull(service.userOfDmChannel("dm-999"));
        service.destroy();
        start();
        assertEquals("506", service.userOfDmChannel("dm-506"));
    }

    @Test
    void aDigestChannelSendsOneWakeAtDigestTime() throws Exception {
        start();
        User dan = person("504", "Dan");
        receive(channelMessage(DIGEST_CHANNEL, "walker-chat", dan, "morning all", false));
        receive(channelMessage(DIGEST_CHANNEL, "walker-chat", dan, "route 4 was light today", false));
        assertNoMoreRequests(0);
        assertEquals(2, service.digestHeld(GUILD));

        // something that looks addressed to the bot is not held
        receive(channelMessage(DIGEST_CHANNEL, "walker-chat", dan, "Iris can you check my hours?", false));
        Map<String, Object> direct = awaitBody(1);
        assertEquals("channel_message", direct.get("type"));
        assertEquals("looks_addressed", direct.get("attentionReason"));

        service.releaseDueDigests(Long.MAX_VALUE);
        Map<String, Object> digest = awaitBody(2);
        assertEquals("channel_digest", digest.get("type"));
        assertEquals("fyi", digest.get("attention")); // ordinary talk in a digest channel
        assertEquals(2L, digest.get("messageCount"));
        assertEquals(0L, digest.get("needsHandlingCount"));
        assertEquals(List.of(), digest.get("needsHandling"));
        assertEquals(0L, digest.get("omitted"));
        List<?> lines = (List<?>) digest.get("messages");
        assertEquals(2, lines.size());
        assertTrue(String.valueOf(lines.get(0)).contains("Dan: morning all"));
        assertTrue(String.valueOf(lines.get(1)).contains("route 4 was light today"));
        assertEquals(List.of("#walker-chat (" + DIGEST_CHANNEL + "): 2"), digest.get("channels"));
        assertEquals(0, service.digestHeld(GUILD));
        service.releaseDueDigests(Long.MAX_VALUE);
        assertNoMoreRequests(2); // nothing held, nothing sent
    }

    @Test
    void quietHoursHoldOrdinaryMessagesButNotMentions() throws Exception {
        start();
        ZonedDateTime now = ZonedDateTime.now(ZoneId.of("Pacific/Honolulu"));
        DateTimeFormatter hm = DateTimeFormatter.ofPattern("HH:mm");
        service.settings().update(GUILD, null, now.minusHours(1).format(hm) + "-" + now.plusHours(1).format(hm), null, null, null);
        User eve = person("505", "Eve");
        receive(channelMessage(FAST_CHANNEL, "shift-swap", eve, "calling out for tomorrow", false));
        assertNoMoreRequests(0);
        assertEquals(1, service.digestHeld(GUILD));

        receive(channelMessage(FAST_CHANNEL, "shift-swap", eve, "@Iris please confirm", true));
        assertEquals("mention", awaitBody(1).get("attentionReason"));

        service.settings().update(GUILD, null, "off", null, null, null);
        receive(channelMessage(FAST_CHANNEL, "shift-swap", eve, "thanks, see you Friday then", false));
        assertEquals("channel_message", awaitBody(2).get("type")); // quiet hours off: wakes as before

        receive(channelMessage(BATCHED_CHANNEL, "team-chat", eve, "good night everyone", false));
        assertNoMoreRequests(2); // quiet hours are off again, so this one is just waiting out the batched hold

        service.settings().update(GUILD, null, now.minusHours(1).format(hm) + "-" + now.plusHours(1).format(hm), null, null, null);
        receive(channelMessage(BATCHED_CHANNEL, "team-chat", eve, "see you all tomorrow", false));
        service.releaseDueDigests(Long.MAX_VALUE);
        Map<String, Object> digest = null;
        for (int i = 3; i <= 5 && digest == null; i++) { // the batched message above may arrive before or after
            Map<String, Object> body = awaitBody(i);
            if ("channel_digest".equals(body.get("type"))) {
                digest = body;
            }
        }
        assertTrue(digest != null, "no channel_digest arrived");
        // A call-out held overnight still needs handling: the digest says so instead of calling it fyi.
        assertEquals("respond", digest.get("attention"));
        assertEquals(2L, digest.get("messageCount"));
        assertEquals(1L, digest.get("needsHandlingCount"));
        List<?> needs = (List<?>) digest.get("needsHandling");
        assertEquals(1, needs.size());
        assertTrue(String.valueOf(needs.get(0)).contains("calling out for tomorrow"));
        List<?> ordinary = (List<?>) digest.get("messages");
        assertEquals(1, ordinary.size());
        assertTrue(String.valueOf(ordinary.get(0)).contains("see you all tomorrow"));
    }

    @Test
    void aFailedDeliveryIsQueuedAndArrivesLate() throws Exception {
        start();
        statuses.add(503); // first attempt
        statuses.add(503); // the quick retry, 5 seconds later
        User fay = person("506", "Fay");
        receive(channelMessage(FAST_CHANNEL, "shift-swap", fay, "van 245 will not start", false));
        awaitBody(2);
        long deadline = System.currentTimeMillis() + 5_000;
        while (service.queuedWakes(GUILD) == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertEquals(1, service.queuedWakes(GUILD));

        service.drainOutbox(System.currentTimeMillis() + 10_000);
        assertNoMoreRequests(2); // not due yet: the first queued try waits 30 seconds

        service.drainOutbox(System.currentTimeMillis() + 31_000);
        Map<String, Object> late = awaitBody(3);
        assertEquals("van 245 will not start", late.get("content"));
        assertEquals(true, late.get("isRetry"));
        assertTrue(((Long) late.get("delayedSeconds")) >= 30);
        assertEquals(MiniJson.object(bodies.get(0)).get("wakeSeq"), late.get("wakeSeq")); // same wake, same number
        deadline = System.currentTimeMillis() + 5_000;
        while (service.queuedWakes(GUILD) > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertEquals(0, service.queuedWakes(GUILD));
    }

    @Test
    void aRejectedPayloadIsNotRetried() throws Exception {
        start();
        statuses.add(400);
        receive(channelMessage(FAST_CHANNEL, "shift-swap", person("507", "Gus"), "hello", false));
        awaitBody(1);
        Thread.sleep(600);
        assertEquals(1, bodies.size());
        assertEquals(0, service.queuedWakes(GUILD));
    }

    @Test
    void messagesMissedDuringARestartAreDeliveredLateOnce() throws Exception {
        // the previous run was last alive a minute ago
        Files.writeString(dir.resolve("heartbeat.txt"), String.valueOf(System.currentTimeMillis() - 60_000));
        start();
        assertTrue(service.previousAliveAt() > 0);
        User hal = person("508", "Hal");

        Message missed = channelMessage(FAST_CHANNEL, "shift-swap", hal, "posted while the bot was restarting", false);
        when(missed.getTimeCreated()).thenReturn(OffsetDateTime.now().minusSeconds(20));
        service.replayMissed(missed);
        Map<String, Object> body = awaitBody(1);
        assertEquals(true, body.get("deliveredLate"));
        assertEquals("bot_restart", body.get("lateReason"));
        assertEquals("posted while the bot was restarting", body.get("content"));

        service.replayMissed(missed); // already delivered: not a second wake
        Message old = channelMessage(FAST_CHANNEL, "shift-swap", hal, "from this morning", false);
        when(old.getTimeCreated()).thenReturn(OffsetDateTime.now().minusHours(3));
        service.replayMissed(old); // from before the bot went away: left alone
        assertNoMoreRequests(1);
    }

    @Test
    void theTestPingReportsWhatTheEndpointSaid() throws Exception {
        start();
        String ok = service.testWebhook(GUILD, "hello");
        assertTrue(ok.contains("accepted the test"), ok);
        Map<String, Object> ping = awaitBody(1);
        assertEquals("test_ping", ping.get("type"));
        assertEquals("fyi", ping.get("attention"));
        assertEquals("hello", ping.get("note"));
        statuses.add(500);
        String bad = service.testWebhook(GUILD, null);
        assertTrue(bad.contains("HTTP 500"), bad);
        assertEquals(0, service.queuedWakes(GUILD)); // a failed test is reported, not queued
    }

    @Test
    void aThanksWaitsForTheNextWakeAndAnEditIsFyi() throws Exception {
        start();
        User jo = person("510", "Jo");
        receive(channelMessage(BATCHED_CHANNEL, "team-chat", jo, "ok thanks", false));
        assertNoMoreRequests(0); // nothing to act on: it rides along with the next wake

        Message post = channelMessage(FAST_CHANNEL, "shift-swap", jo, "I can cover Saturday", false);
        receive(post);
        Map<String, Object> body = awaitBody(1);
        List<?> held = (List<?>) body.get("heldMessages");
        assertEquals(1, held.size());
        assertEquals("ok thanks", ((Map<?, ?>) held.get(0)).get("text"));
        assertEquals("team-chat", ((Map<?, ?>) held.get(0)).get("channelName"));

        // the same message edited: one more wake, labelled fyi, carrying the new text
        when(post.getContentRaw()).thenReturn("I can cover Saturday and Sunday");
        net.dv8tion.jda.api.events.message.MessageUpdateEvent edit = mock(net.dv8tion.jda.api.events.message.MessageUpdateEvent.class);
        when(edit.getMessage()).thenReturn(post);
        service.onMessageUpdate(edit);
        Map<String, Object> edited = awaitBody(2);
        assertEquals("message_edited", edited.get("type"));
        assertEquals("fyi", edited.get("attention"));
        assertEquals("edit", edited.get("attentionReason"));
        assertEquals("I can cover Saturday and Sunday", edited.get("content"));
        assertEquals(List.of(), edited.get("heldMessages"));

        // an edit that changes nothing (Discord adding a link preview) wakes nobody
        service.onMessageUpdate(edit);
        assertNoMoreRequests(2);
    }

    @Test
    void anEditInADigestChannelUpdatesTheDigestInsteadOfWaking() throws Exception {
        start();
        User kai = person("511", "Kai");
        Message post = channelMessage(DIGEST_CHANNEL, "walker-chat", kai, "route 7 done", false);
        receive(post);
        when(post.getContentRaw()).thenReturn("route 7 and 8 done");
        net.dv8tion.jda.api.events.message.MessageUpdateEvent edit = mock(net.dv8tion.jda.api.events.message.MessageUpdateEvent.class);
        when(edit.getMessage()).thenReturn(post);
        service.onMessageUpdate(edit);
        assertNoMoreRequests(0);
        assertEquals(1, service.digestHeld(GUILD));
        service.releaseDueDigests(Long.MAX_VALUE);
        Map<String, Object> digest = awaitBody(1);
        List<?> lines = (List<?>) digest.get("messages");
        assertEquals(1, lines.size());
        assertTrue(String.valueOf(lines.get(0)).contains("route 7 and 8 done"));
        assertTrue(String.valueOf(lines.get(0)).contains("(edited)"));
    }

    @Test
    void wakeNumbersContinueAfterARestart() throws Exception {
        start();
        User ivy = person("509", "Ivy");
        receive(channelMessage(FAST_CHANNEL, "shift-swap", ivy, "one", false));
        assertEquals(1L, awaitBody(1).get("wakeSeq"));
        service.destroy();
        start();
        receive(channelMessage(FAST_CHANNEL, "shift-swap", ivy, "two", false));
        assertEquals(2L, awaitBody(2).get("wakeSeq"));
        assertFalse(bodies.get(1).contains("\"wakeSeq\":1,"));
    }
}
