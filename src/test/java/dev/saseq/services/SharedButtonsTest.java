package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.MessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.MessageEditCallbackAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * One question sent to several people by DM: who gets a place, what each person's copy says
 * afterwards, and that the others are not told who took it unless that was asked for.
 */
class SharedButtonsTest {

    private JDA jda;
    private DmInboxService inbox;
    private InteractionService service;
    private final Map<String, User> users = new HashMap<>();
    private final Map<String, PrivateChannel> channels = new HashMap<>();
    private final Map<String, String> copyIds = new HashMap<>();

    /** A mock whose builder-style methods return itself, with the given methods answered by name. */
    private static <T> T fluent(Class<T> type, Map<String, Object> returns) {
        return mock(type, invocation -> {
            String name = invocation.getMethod().getName();
            if (returns.containsKey(name)) {
                return returns.get(name);
            }
            Class<?> result = invocation.getMethod().getReturnType();
            if (result != Object.class && result.isInstance(invocation.getMock())) {
                return invocation.getMock();
            }
            return RETURNS_DEFAULTS.answer(invocation);
        });
    }

    @BeforeEach
    void setUp() throws Exception {
        jda = mock(JDA.class);
        inbox = mock(DmInboxService.class);
        Path dir = Files.createTempDirectory("shared-buttons");
        service = new InteractionService(jda, new CompactFormatter("Pacific/Honolulu"), inbox, mock(ServerDirectoryService.class),
                mock(MessageService.class), mock(UserService.class), new ChannelFinder(jda, inbox), dir.resolve("dm-inbox.txt").toString());
        person("1", "Ana");
        person("2", "Ben");
        person("3", "Cy");
        person("4", "Dee");
        when(inbox.dmRouteGuildId(any())).thenReturn("100");
    }

    @SuppressWarnings("unchecked")
    private void person(String id, String name) {
        User user = mock(User.class);
        when(user.getId()).thenReturn(id);
        when(user.getName()).thenReturn(name.toLowerCase());
        when(user.getGlobalName()).thenReturn(name);
        Message sent = mock(Message.class);
        String messageId = "m" + id;
        when(sent.getId()).thenReturn(messageId);
        Map<String, Object> channelReturns = new HashMap<>();
        channelReturns.put("getId", "dm" + id);
        channelReturns.put("sendMessage", fluent(MessageCreateAction.class, Map.of("complete", sent)));
        channelReturns.put("editMessageById", fluent(MessageEditAction.class, Map.of()));
        PrivateChannel channel = fluent(PrivateChannel.class, channelReturns);
        CacheRestAction<PrivateChannel> open = fluent(CacheRestAction.class, Map.of("complete", channel));
        when(user.openPrivateChannel()).thenReturn(open);
        CacheRestAction<User> retrieve = fluent(CacheRestAction.class, Map.of("complete", user));
        when(jda.retrieveUserById(id)).thenReturn(retrieve);
        when(jda.getUserById(id)).thenReturn(user);
        users.put(id, user);
        channels.put(id, channel);
        copyIds.put(id, messageId);
    }

    private static String promptId(String result) {
        Matcher m = Pattern.compile("Prompt ID ([0-9a-f]+)").matcher(result);
        assertTrue(m.find(), result);
        return m.group(1);
    }

    /** One tap on this person's copy; returns the event so what the bot did with it can be checked. */
    private ButtonInteractionEvent tap(String promptId, String userId) {
        Message copy = mock(Message.class);
        when(copy.getContentRaw()).thenReturn("Who can cover Kapolei 5 to 9?");
        Map<String, Object> returns = new HashMap<>();
        returns.put("getComponentId", "ix:" + promptId + ":0");
        returns.put("getUser", users.get(userId));
        returns.put("getMember", null);
        returns.put("getMessage", copy);
        returns.put("getMessageId", copyIds.get(userId));
        returns.put("editMessage", fluent(MessageEditCallbackAction.class, Map.of()));
        returns.put("reply", fluent(ReplyCallbackAction.class, Map.of()));
        ButtonInteractionEvent event = fluent(ButtonInteractionEvent.class, returns);
        service.onButtonInteraction(event);
        return event;
    }

    private String closedTextFor(String userId) {
        ArgumentCaptor<CharSequence> text = ArgumentCaptor.forClass(CharSequence.class);
        verify(channels.get(userId), timeout(3000)).editMessageById(eq(copyIds.get(userId)), text.capture());
        return text.getValue().toString();
    }

    @Test
    void twoSeatsGoToTheFirstTwoAndTheRestAreClosedWithoutNames() {
        String result = service.sendButtons("Who can cover Kapolei 5 to 9?", "Claim", null, null, null, "true",
                "1,2,3,4", "dd-dispatcher", "2", null, null, null);
        assertTrue(result.contains("Sent by DM to 4 of 4"), result);
        assertTrue(result.contains("without saying who took it"), result);
        String id = promptId(result);

        ButtonInteractionEvent ana = tap(id, "1");
        verify(ana).editMessage(contains("**Claim**: Ana"));
        verify(ana).editMessage(contains("(1 of 2)"));
        verify(channels.get("3"), never()).editMessageById(anyString(), any(CharSequence.class)); // a seat is still open

        ButtonInteractionEvent anaAgain = tap(id, "1");
        verify(anaAgain).reply(contains("already answered"));  // one person, one seat

        ButtonInteractionEvent ben = tap(id, "2");
        verify(ben).editMessage(contains("(2 of 2)"));

        // Both seats are gone: the two people still holding an open copy are told so, and not who took them.
        for (String other : new String[] {"3", "4"}) {
            String text = closedTextFor(other);
            assertTrue(text.contains("This has been filled."), text);
            assertFalse(text.contains("Ana"), text);
            assertFalse(text.contains("Ben"), text);
        }
        // The people who got a seat keep their own confirmation.
        verify(channels.get("1"), never()).editMessageById(anyString(), any(CharSequence.class));
        verify(channels.get("2"), never()).editMessageById(anyString(), any(CharSequence.class));

        ButtonInteractionEvent cy = tap(id, "3");
        verify(cy).reply(contains("This has been filled."));
        verify(cy, never()).editMessage(anyString());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> fields = ArgumentCaptor.forClass(Map.class);
        verify(inbox, times(2)).pushEvent(eq("100"), eq("button_clicked"), fields.capture());
        Map<String, Object> last = fields.getValue();
        assertEquals("dd-dispatcher", last.get("owner"));
        assertEquals(2, last.get("slots"));
        assertEquals(2, last.get("slotsFilled"));
        assertEquals(true, last.get("closed"));
        assertEquals("Ben", last.get("name"));
        assertEquals(false, fields.getAllValues().get(0).get("closed"));

        String responses = service.getResponses(id, null, null, "1,2,3,4");
        assertTrue(responses.contains("Ana: Claim"), responses);
        assertTrue(responses.contains("Ben: Claim"), responses);
        assertTrue(responses.contains("2 of 4 expected have answered"), responses);
        assertTrue(responses.contains("Places: 2 of 2 taken"), responses);
    }

    @Test
    void namesAreShownOnlyWhenAskedAndTheClosingTextCanBeSet() {
        String shown = promptId(service.sendButtons("Who wants the Saturday route?", "I'll take it", null, null, null, "true",
                "1,2", null, null, "true", null, null));
        tap(shown, "1");
        assertTrue(closedTextFor("2").contains("**I'll take it**: Ana"));

        String custom = promptId(service.sendButtons("Who can cover Ewa 2 to 6?", "Claim", null, null, null, "true",
                "3,4", null, null, null, "This shift is covered. Thank you!", null));
        tap(custom, "3");
        String text = closedTextFor("4");
        assertTrue(text.contains("This shift is covered. Thank you!"), text);
        assertFalse(text.contains("Cy"), text);
    }

    @Test
    void aDryRunListsWhoWouldGetItAndSendsNothing() {
        String result = service.sendButtons("Who can cover Kapolei 5 to 9?", "Claim", null, null, null, "true",
                "1,2,3", null, "2", null, null, "true");
        assertTrue(result.startsWith("Dry run, nothing sent. 3 recipient(s): Ana (1), Ben (2), Cy (3)."), result);
        assertTrue(result.contains("2 place(s)"), result);
        assertTrue(result.contains("This has been filled."), result);
        for (String id : new String[] {"1", "2", "3"}) {
            verify(channels.get(id), never()).sendMessage(anyString());
        }
    }
}
