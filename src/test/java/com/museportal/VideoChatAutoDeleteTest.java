package com.museportal;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Unit tests for video chat auto-delete configuration, Google Flow path/URL helpers,
 * and chat cleanup telemetry propagation.
 */
public final class VideoChatAutoDeleteTest {
    private static int passed = 0;
    private static int failed = 0;

    private static void assertTrue(boolean cond, String msg) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + msg);
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if ((expected == null && actual == null) || (expected != null && expected.equals(actual))) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + msg + " | expected=" + expected + " actual=" + actual);
        }
    }

    public static void main(String[] args) throws Exception {
        testAccountServiceSettingPersistence();
        testFlowChatPathAndCleanUrlHelpers();
        testFlowResultAndVideoGenResultMetadata();

        System.out.println("VideoChatAutoDeleteTest: passed=" + passed + ", failed=" + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void testAccountServiceSettingPersistence() throws Exception {
        Path tmp = Files.createTempDirectory("vchat_setting_test_");
        Path stateFile = tmp.resolve("google_flow_accounts.json");

        GoogleFlowAccountService svc1 = new GoogleFlowAccountService(stateFile);
        assertTrue(svc1.isAutoDeleteVideoChat(), "Default autoDeleteVideoChat must be true");
        assertEquals(true, svc1.listStateForUi().get("auto_delete_video_chat"), "listStateForUi exposes true by default");

        svc1.setAutoDeleteVideoChat(false);
        assertTrue(!svc1.isAutoDeleteVideoChat(), "setAutoDeleteVideoChat(false) updates in-memory state");
        assertEquals(false, svc1.listStateForUi().get("auto_delete_video_chat"), "listStateForUi reflects false");

        GoogleFlowAccountService svc2 = new GoogleFlowAccountService(stateFile);
        assertTrue(!svc2.isAutoDeleteVideoChat(), "Reloaded service preserves persisted false value");

        svc2.setAutoDeleteVideoChat(true);
        GoogleFlowAccountService svc3 = new GoogleFlowAccountService(stateFile);
        assertTrue(svc3.isAutoDeleteVideoChat(), "Reloaded service preserves persisted true value");
    }

    private static void testFlowChatPathAndCleanUrlHelpers() {
        assertEquals("b8435b0e-d8c0", GoogleFlowCdpService.extractFlowChatId("/project/221e0674/chat/b8435b0e-d8c0"),
                "Extract UUID from /project/<id>/chat/<uuid>");
        assertEquals("abc123", GoogleFlowCdpService.extractFlowChatId("/chat/abc123?tab=video#top"),
                "Extract chat ID stripping query and hash");
        assertEquals("sess-99", GoogleFlowCdpService.extractFlowChatId("/sessions/sess-99/"),
                "Extract session ID from /sessions/<id>/");
        assertEquals("", GoogleFlowCdpService.extractFlowChatId("/project/221e0674/chat/new"),
                "/chat/new yields empty ID");
        assertEquals("", GoogleFlowCdpService.extractFlowChatId("/project/221e0674"),
                "Project root yields empty ID");
        assertEquals("", GoogleFlowCdpService.extractFlowChatId("/"),
                "Home root yields empty ID");

        assertTrue(GoogleFlowCdpService.isDeletableFlowChatPath("/project/221e0674/chat/b8435b0e-d8c0"),
                "Project chat path is deletable");
        assertTrue(GoogleFlowCdpService.isDeletableFlowChatPath("/chat/7788-aabb?x=1"),
                "Root chat path with query is deletable");
        assertTrue(!GoogleFlowCdpService.isDeletableFlowChatPath("/project/221e0674/chat/new"),
                "/chat/new is NOT deletable");
        assertTrue(!GoogleFlowCdpService.isDeletableFlowChatPath("/project/221e0674"),
                "Project root is NOT deletable");

        assertEquals("https://flow.google.com/project/221e0674/chat/new",
                GoogleFlowCdpService.buildCleanNewChatUrl("https://flow.google.com/project/221e0674/chat/b8435b0e"),
                "Clean URL preserves project scope with /chat/new");
        assertEquals("https://flow.google.com/",
                GoogleFlowCdpService.buildCleanNewChatUrl("https://flow.google.com/chat/b8435b0e"),
                "Clean URL for non-project chat returns FLOW_URL");
        assertEquals("https://flow.google.com/",
                GoogleFlowCdpService.buildCleanNewChatUrl(""),
                "Blank href returns FLOW_URL");

        assertEquals("Từ Tiểu Thụ Candlelight Awakening",
                GoogleFlowCdpService.extractSwitchChatTitle("Switch chat, current: Từ Tiểu Thụ Candlelight Awakening"),
                "Extract active project chat title from Switch chat aria-label");
        assertEquals("",
                GoogleFlowCdpService.extractSwitchChatTitle("Switch chat, current: New chat"),
                "Ignore generic New chat title");
        assertEquals("",
                GoogleFlowCdpService.extractSwitchChatTitle("Switch chat"),
                "No colon yields empty title");
    }

    private static void testFlowResultAndVideoGenResultMetadata() {
        GoogleFlowCdpService.FlowResult frCompat = new GoogleFlowCdpService.FlowResult(
                new byte[]{1, 2, 3}, "video/mp4", "omni-1.2-flash", "frames", "https://flow.google.com/v.mp4");
        assertEquals(null, frCompat.chatDeleted(), "5-arg FlowResult defaults chatDeleted=null");
        assertEquals("", frCompat.chatDeleteNote(), "5-arg FlowResult defaults chatDeleteNote=''");

        GoogleFlowCdpService.FlowResult frDel = new GoogleFlowCdpService.FlowResult(
                new byte[]{1, 2, 3}, "video/mp4", "omni-1.2-flash", "frames", "https://flow.google.com/v.mp4",
                Boolean.TRUE, "deleted");
        assertEquals(Boolean.TRUE, frDel.chatDeleted(), "7-arg FlowResult preserves chatDeleted=true");
        assertEquals("deleted", frDel.chatDeleteNote(), "7-arg FlowResult preserves note");

        GoogleVideoTaskService.VideoGenResult vr = new GoogleVideoTaskService.VideoGenResult(
                true, "/google-media/gvid_1.mp4", "gvid_1.mp4", null, "google_flow",
                "omni-1.2-flash", "frames", "gflow_1", "Google Flow · Main", 1200L, "", false,
                Boolean.FALSE, "session_item_not_found (đã chuyển về chat mới)");
        assertEquals(Boolean.FALSE, vr.chatDeleted(), "VideoGenResult preserves chatDeleted=false");
        assertTrue(vr.chatDeleteNote().contains("session_item_not_found"), "VideoGenResult preserves failure note");
    }
}
