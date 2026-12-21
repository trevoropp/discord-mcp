package dev.saseq.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebhookWakeFilterTest {

    @Test
    void memberJoinAndLeaveAreSuppressed() {
        assertTrue(WebhookWakeFilter.suppressDirectoryEvent("member_joined"));
        assertTrue(WebhookWakeFilter.suppressDirectoryEvent("member_left"));
    }

    @Test
    void reactionAndStructureEventsStillWake() {
        assertFalse(WebhookWakeFilter.suppressDirectoryEvent("reaction_added"));
        assertFalse(WebhookWakeFilter.suppressDirectoryEvent("channel_created"));
        assertFalse(WebhookWakeFilter.suppressDirectoryEvent("channel_renamed"));
        assertFalse(WebhookWakeFilter.suppressDirectoryEvent("channel_deleted"));
        assertFalse(WebhookWakeFilter.suppressDirectoryEvent("server_renamed"));
    }

    @Test
    void duplicateOriginalIsClaimedOnlyOnceUntilReleased() {
        WebhookWakeFilter filter = new WebhookWakeFilter(null);
        assertTrue(filter.claimOriginal("msg-1"));
        assertFalse(filter.claimOriginal("msg-1"));
        filter.releaseFailed(List.of("msg-1"));
        assertTrue(filter.claimOriginal("msg-1"));
    }

    @Test
    void handledOriginalStaysSkippedAfterRelease() {
        WebhookWakeFilter filter = new WebhookWakeFilter(null);
        assertTrue(filter.claimOriginal("msg-2"));
        filter.markHandled(List.of("msg-2"));
        filter.releaseFailed(List.of("msg-2"));
        assertTrue(filter.isHandled("msg-2"));
        assertFalse(filter.claimOriginal("msg-2"));
    }

    @Test
    void handledIdsSurviveReload(@TempDir Path dir) {
        Path file = dir.resolve("delivered-message-ids.txt");
        WebhookWakeFilter first = new WebhookWakeFilter(file);
        first.claimOriginal("msg-3");
        first.markHandled(List.of("msg-3"));

        WebhookWakeFilter reloaded = new WebhookWakeFilter(file);
        assertTrue(reloaded.isHandled("msg-3"));
        assertFalse(reloaded.claimOriginal("msg-3"));
        assertTrue(reloaded.claimOriginal("msg-4"));
    }

    @Test
    void identicalEditIsANoOpWhenPreviousVersionIsKnown() {
        WebhookWakeFilter filter = new WebhookWakeFilter(null);
        filter.remember("msg-5", "Need a spare van at 3pm", List.of("https://cdn.example/note.jpg"));
        assertTrue(filter.isNoOpEdit("msg-5", "Need a spare van at 3pm",
                List.of("https://cdn.example/note.jpg"), null));
    }

    @Test
    void changedCalloutTimeIsNotANoOp() {
        WebhookWakeFilter filter = new WebhookWakeFilter(null);
        filter.remember("msg-6", "Callout at 3pm", List.of());
        assertFalse(filter.isNoOpEdit("msg-6", "Callout at 4pm", List.of(), null));
    }

    @Test
    void addedDoctorsNoteAttachmentIsNotANoOp() {
        WebhookWakeFilter filter = new WebhookWakeFilter(null);
        filter.remember("msg-7", "Out sick", List.of());
        assertFalse(filter.isNoOpEdit("msg-7", "Out sick", List.of("https://cdn.example/note.pdf"), null));
    }

    @Test
    void unknownPreviousEditIsPushed() {
        WebhookWakeFilter filter = new WebhookWakeFilter(null);
        assertFalse(filter.isNoOpEdit("msg-8", "same text", List.of(), null));
    }

    @Test
    void inboxFallbackCanDetectANoOpAfterRestart() {
        WebhookWakeFilter filter = new WebhookWakeFilter(null);
        WebhookWakeFilter.Snapshot inbox = new WebhookWakeFilter.Snapshot("On my way", List.of());
        assertTrue(filter.isNoOpEdit("msg-9", "On my way", List.of(), inbox));
        assertFalse(filter.isNoOpEdit("msg-9", "On my way, 10 min late", List.of(), inbox));
    }

    @Test
    void trailingWhitespaceChangeIsStillPushed() {
        WebhookWakeFilter filter = new WebhookWakeFilter(null);
        filter.remember("msg-10", "ok", List.of());
        assertFalse(filter.isNoOpEdit("msg-10", "ok ", List.of(), null));
    }

    @Test
    void failedDeliveryForgetsSnapshotSoALaterEditIsPushed() {
        WebhookWakeFilter filter = new WebhookWakeFilter(null);
        filter.claimOriginal("msg-11");
        filter.remember("msg-11", "Need coverage", List.of());
        filter.releaseFailed(List.of("msg-11"));
        assertFalse(filter.isNoOpEdit("msg-11", "Need coverage", List.of(), null));
    }

    @Test
    void forgottenSnapshotMakesARepeatedEditPushAgain() {
        WebhookWakeFilter filter = new WebhookWakeFilter(null);
        filter.remember("msg-12", "Callout at 4pm", List.of());
        filter.forgetSnapshot("msg-12");
        assertFalse(filter.isNoOpEdit("msg-12", "Callout at 4pm", List.of(), null));
    }
}
