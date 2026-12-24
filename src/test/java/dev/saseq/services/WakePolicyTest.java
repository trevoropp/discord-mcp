package dev.saseq.services;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WakePolicyTest {

    @Test
    void ordinaryWatchedMessagesAreHeld() {
        assertTrue(WakePolicy.holdOrdinaryWatchedMessage(true, false, false, false));
        assertTrue(WakePolicy.shouldForwardChannelMessage(true, false, false, false));
        assertFalse(WakePolicy.immediateChannelWake(false, false, false));
    }

    @Test
    void mentionsRepliesAndUrgentAreImmediate() {
        assertTrue(WakePolicy.immediateChannelWake(true, false, false));
        assertTrue(WakePolicy.immediateChannelWake(false, true, false));
        assertTrue(WakePolicy.immediateChannelWake(false, false, true));
        assertFalse(WakePolicy.holdOrdinaryWatchedMessage(true, true, false, false));
        assertFalse(WakePolicy.holdOrdinaryWatchedMessage(true, false, true, false));
        assertFalse(WakePolicy.holdOrdinaryWatchedMessage(true, false, false, true));
    }

    @Test
    void unwatchedOrdinaryMessagesAreNotForwarded() {
        assertFalse(WakePolicy.shouldForwardChannelMessage(false, false, false, false));
        assertTrue(WakePolicy.shouldForwardChannelMessage(false, true, false, false));
        assertTrue(WakePolicy.shouldForwardChannelMessage(false, false, true, false));
        assertTrue(WakePolicy.shouldForwardChannelMessage(false, false, false, true));
    }

    @Test
    void memberJoinAndLeaveAreHeldNotDropped() {
        assertTrue(WakePolicy.holdMemberEvent("member_joined"));
        assertTrue(WakePolicy.holdMemberEvent("member_left"));
        assertFalse(WakePolicy.immediateDirectoryEvent("member_joined"));
        assertFalse(WakePolicy.immediateDirectoryEvent("member_left"));
    }

    @Test
    void reactionsAndStructureEventsStayImmediate() {
        assertTrue(WakePolicy.immediateDirectoryEvent("reaction_added"));
        assertTrue(WakePolicy.immediateDirectoryEvent("channel_created"));
        assertTrue(WakePolicy.immediateDirectoryEvent("channel_renamed"));
        assertTrue(WakePolicy.immediateDirectoryEvent("channel_deleted"));
        assertTrue(WakePolicy.immediateDirectoryEvent("server_renamed"));
    }

    @Test
    void thanksOkAndEmojiAreNotDroppedByWording() {
        assertFalse(WakePolicy.dropForWording("thanks"));
        assertFalse(WakePolicy.dropForWording("ok"));
        assertFalse(WakePolicy.dropForWording("👍"));
        assertFalse(WakePolicy.dropForWording(""));
    }

    @Test
    void heldMemberEventsWaitForTheNextDrain() {
        HeldMemberEvents held = new HeldMemberEvents();
        held.hold("guild-1", "member_joined", Map.of("userId", "u1"));
        held.hold("guild-1", "member_left", Map.of("userId", "u2"));
        held.hold("guild-1", "reaction_added", Map.of("userId", "u3"));
        assertTrue(held.hasHeld("guild-1"));

        List<HeldMemberEvents.Event> drained = held.drain("guild-1");
        assertEquals(2, drained.size());
        assertEquals("member_joined", drained.get(0).type());
        assertEquals("member_left", drained.get(1).type());
        assertFalse(held.hasHeld("guild-1"));
        assertTrue(held.drain("guild-1").isEmpty());
    }
}
