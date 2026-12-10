package com.tools0.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tools0.IntegrationTest;
import com.tools0.job.SyncNow;
import com.tools0.source.Folder;
import com.tools0.source.SourceAccessException;
import com.tools0.source.SyncRun;
import com.tools0.source.SyncService;
import com.tools0.source.drive.DriveClient;
import com.tools0.source.drive.DriveConnection;
import com.tools0.source.drive.DriveConnector;
import com.tools0.source.drive.DriveTestSetup;
import com.tools0.source.drive.DriveText;
import com.tools0.source.drive.FakeDriveClient;
import com.tools0.source.drive.GoogleDriveClient;
import com.tools0.web.admin.FakeGoogleConfig;
import com.tools0.zer0.FakeZer0;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

/** C13: Drive create, copy (clone) and move over /mcp, against the fake Drive. */
@AutoConfigureMockMvc
@Import(FakeGoogleConfig.class)
@TestPropertySource(properties = {
        "tools0.google.oauth-client-id=" + DriveTestSetup.CLIENT_ID,
        "tools0.google.oauth-client-secret=" + DriveTestSetup.CLIENT_SECRET,
        "tools0.encryption-key=dG9vbHMwLXRlc3Qta2V5LTMyLWJ5dGVzLWxvbmchISE="
})
class DriveActionsMcpTest extends IntegrationTest {

    static final FakeZer0 ZER0 = FakeZer0.shared();

    static final String NOT_CONNECTED =
            "Google Drive is not connected in tools0. An admin can connect it on tools0's Sources page.";
    static final String READ_ONLY = "Google Drive is connected read-only. An admin must reconnect Google on the "
            + "Sources page to enable Drive writes.";
    static final String RECONNECT = "Google access was revoked or expired. Reconnect Google Drive on the Sources page.";
    static final String NOT_FOUND =
            "Google Drive has no file or folder with that id, or the connected account cannot see it.";
    static final Instant T0 = Instant.parse("2026-03-01T09:00:00Z");

    @DynamicPropertySource
    static void zer0(DynamicPropertyRegistry registry) {
        registry.add("tools0.zer0.issuer", () -> ZER0.issuer);
    }

    @Autowired MockMvc mvc;
    @Autowired McpTokens tokens;
    @Autowired FakeDriveClient drive;
    @Autowired DriveConnection connection;
    @Autowired DriveConnector connector;
    @Autowired com.tools0.source.drive.DriveDelegation delegation;
    @Autowired SyncService syncService;
    @MockitoSpyBean SyncNow syncNow;

    String token;

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM mcp_token").update();
        drive.reset();
        drive.folder("projects", "Projects", DriveClient.MY_DRIVE);
        drive.folder("archive", "Archive", DriveClient.MY_DRIVE);
        drive.putIn(FakeDriveClient.MAIN, "orig-1", "Pricing plan", DriveText.GOOGLE_DOC, T0, "Plans and prices");
        token = tokens.create(tenant.id(), "Zer0", "test").secret();
    }

    /** A background sync must not outlive its test and write into the next one's tables. */
    @AfterEach
    void letSyncFinish() {
        await().atMost(15, TimeUnit.SECONDS).until(() -> connection.source(tenant.id())
                .map(s -> !syncService.isRunning(tenant.id(), s.id())).orElse(true));
    }

    private void connect() {
        connection.connect(tenant.id(), "asha@example.com", "refresh-token-1");
    }

    private JsonObject rpc(String method, String params) throws Exception {
        String body = mvc.perform(post("/mcp").header("Authorization", "Bearer " + token)
                        .header("X-Zer0-Identity", ZER0.mint(ZER0.identityClaims("smalltech", "editor")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}"))
                .andReturn().getResponse().getContentAsString();
        return JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("result");
    }

    private JsonObject call(String tool, Map<String, Object> args) throws Exception {
        return rpc("tools/call", "{\"name\":\"" + tool + "\",\"arguments\":" + new Gson().toJson(args) + "}");
    }

    /** A successful call's structured result. */
    private JsonObject ok(String tool, Map<String, Object> args) throws Exception {
        JsonObject result = call(tool, args);
        assertThat(result.get("isError").getAsBoolean()).as(result.toString()).isFalse();
        return result.getAsJsonObject("structuredContent");
    }

    /** A failed call's message. */
    private String error(String tool, Map<String, Object> args) throws Exception {
        JsonObject result = call(tool, args);
        assertThat(result.get("isError").getAsBoolean()).as(result.toString()).isTrue();
        return result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
    }

    private static List<String> parents(JsonObject made) {
        JsonArray ids = made.getAsJsonArray("parent_ids");
        return ids.asList().stream().map(e -> e.getAsString()).toList();
    }

    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    // --- tools/list --------------------------------------------------------------------------

    @Test
    void theThreeToolsAreListedAsChangingButNotDestructive() throws Exception {
        Map<String, JsonObject> byName = new HashMap<>();
        rpc("tools/list", "{}").getAsJsonArray("tools")
                .forEach(t -> byName.put(t.getAsJsonObject().get("name").getAsString(), t.getAsJsonObject()));

        for (String tool : List.of("drive_create_file", "drive_copy_file", "drive_move_file")) {
            assertThat(byName).containsKey(tool);
            JsonObject hints = byName.get(tool).getAsJsonObject("annotations");
            assertThat(hints.get("readOnlyHint").getAsBoolean()).as(tool).isFalse();
            assertThat(hints.get("destructiveHint").getAsBoolean()).as(tool).isFalse();
        }
        assertThat(byName.get("drive_copy_file").get("description").getAsString().toLowerCase())
                .contains("copy", "clone", "duplicate");
        assertThat(byName.get("drive_move_file").getAsJsonObject("inputSchema").get("required").toString())
                .contains("file_id", "folder_id");
    }

    // --- create ------------------------------------------------------------------------------

    @Test
    void anEditorCreatesADocFromMarkdownInAFolder() throws Exception {
        connect();
        String markdown = "# Hello\n\n- one\n- two\n\n[tools0](https://example.com)";

        JsonObject made = ok("drive_create_file", args("kind", "doc", "name", "SMA-180 smoke",
                "folder_id", "projects", "text", markdown, "text_format", "markdown"));

        String id = made.get("file_id").getAsString();
        assertThat(id).isNotBlank().isNotEqualTo("orig-1");
        assertThat(made.get("name").getAsString()).isEqualTo("SMA-180 smoke");
        assertThat(made.get("mime_type").getAsString()).isEqualTo(DriveText.GOOGLE_DOC);
        assertThat(made.get("web_view_link").getAsString()).isEqualTo("https://drive.example/" + id);
        assertThat(parents(made)).containsExactly("projects");
        assertThat(drive.writes).containsExactly("create:" + DriveText.GOOGLE_DOC + ":SMA-180 smoke");
        assertThat(drive.docTexts.get(id)).isEqualTo(new DriveClient.DocText(DriveClient.MARKDOWN, markdown));
        assertThat(drive.parentOf(id)).isEqualTo("projects");
        // No folder is chosen for indexing: no sync is asked for.
        assertThat(made.get("index").getAsString()).isEqualTo("not_indexed");
        verify(syncNow, never()).request(anyLong(), any());
    }

    @Test
    void docTextIsPlainUnlessSaidOtherwise() throws Exception {
        connect();
        String id = ok("drive_create_file", args("kind", "doc", "name", "Notes", "text", "just words"))
                .get("file_id").getAsString();
        assertThat(drive.docTexts.get(id)).isEqualTo(new DriveClient.DocText(DriveClient.PLAIN_TEXT, "just words"));

        String empty = ok("drive_create_file", args("kind", "doc", "name", "Empty")).get("file_id").getAsString();
        assertThat(drive.docTexts).doesNotContainKey(empty);
    }

    @Test
    void sheetSlidesAndFolderKindsCreateTheMatchingGoogleTypes() throws Exception {
        connect();
        Map<String, String> expected = Map.of("sheet", DriveText.GOOGLE_SHEET, "slides", DriveText.GOOGLE_SLIDES,
                "folder", DriveText.FOLDER);
        for (var kind : expected.entrySet()) {
            JsonObject made = ok("drive_create_file",
                    args("kind", kind.getKey(), "name", "A " + kind.getKey(), "folder_id", "projects"));
            assertThat(made.get("mime_type").getAsString()).as(kind.getKey()).isEqualTo(kind.getValue());
            assertThat(drive.docTexts).doesNotContainKey(made.get("file_id").getAsString());
        }
        assertThat(drive.writes).containsExactlyInAnyOrder("create:" + DriveText.GOOGLE_SHEET + ":A sheet",
                "create:" + DriveText.GOOGLE_SLIDES + ":A slides", "create:" + DriveText.FOLDER + ":A folder");
    }

    @Test
    void withoutAFolderIdTheFileGoesToTheTopOfMyDrive() throws Exception {
        connect();
        JsonObject made = ok("drive_create_file", args("kind", "sheet", "name", "Budget"));
        assertThat(drive.parentOf(made.get("file_id").getAsString())).isEqualTo(DriveClient.MY_DRIVE);
        assertThat(parents(made)).containsExactly(DriveClient.MY_DRIVE);

        // "root" may also be named explicitly.
        JsonObject explicit = ok("drive_create_file", args("kind", "folder", "name", "Top", "folder_id", "root"));
        assertThat(drive.parentOf(explicit.get("file_id").getAsString())).isEqualTo(DriveClient.MY_DRIVE);
    }

    @Test
    void theLimitsAreInclusive() throws Exception {
        connect();
        String name = "n".repeat(DriveActions.MAX_NAME);
        String text = "t".repeat(DriveActions.MAX_TEXT);
        JsonObject made = ok("drive_create_file", args("kind", "doc", "name", name, "text", text));
        assertThat(made.get("name").getAsString()).isEqualTo(name);
        assertThat(drive.docTexts.get(made.get("file_id").getAsString()).text()).hasSize(DriveActions.MAX_TEXT);
    }

    // --- copy --------------------------------------------------------------------------------

    @Test
    void copyWithANewNameAndFolderLeavesTheOriginalUnchanged() throws Exception {
        connect();
        JsonObject copy = ok("drive_copy_file", args("file_id", "orig-1", "name", "Pricing plan 2027",
                "folder_id", "archive"));

        String id = copy.get("file_id").getAsString();
        assertThat(id).isNotEqualTo("orig-1");
        assertThat(copy.get("name").getAsString()).isEqualTo("Pricing plan 2027");
        assertThat(parents(copy)).containsExactly("archive");
        assertThat(copy.get("web_view_link").getAsString()).isEqualTo("https://drive.example/" + id);
        assertThat(drive.writes).containsExactly("copy:orig-1");
        assertThat(drive.files.get("orig-1").name()).isEqualTo("Pricing plan");
        assertThat(drive.parentOf("orig-1")).isEqualTo(FakeDriveClient.MAIN);
    }

    @Test
    void copyWithOnlyAFileIdLandsInTheOriginalsFolder() throws Exception {
        connect();
        JsonObject copy = ok("drive_copy_file", args("file_id", "orig-1"));
        assertThat(parents(copy)).containsExactly(FakeDriveClient.MAIN);
        assertThat(drive.parentOf(copy.get("file_id").getAsString())).isEqualTo(FakeDriveClient.MAIN);
        assertThat(copy.get("name").getAsString()).isEqualTo("Copy of Pricing plan");
    }

    @Test
    void aFolderCannotBeCopiedAndDrivesRefusalIsPassedOn() throws Exception {
        connect();
        assertThat(error("drive_copy_file", args("file_id", "projects")))
                .isEqualTo("Google Drive did not accept the request: fileNotCopyable");
        assertThat(drive.writes).isEmpty();
    }

    // --- move --------------------------------------------------------------------------------

    @Test
    void moveGivesTheFileExactlyTheNewFolderAndKeepsItsIdAndName() throws Exception {
        connect();
        JsonObject moved = ok("drive_move_file", args("file_id", "orig-1", "folder_id", "archive"));

        assertThat(moved.get("file_id").getAsString()).isEqualTo("orig-1");
        assertThat(moved.get("name").getAsString()).isEqualTo("Pricing plan");
        assertThat(parents(moved)).containsExactly("archive");
        assertThat(drive.parentOf("orig-1")).isEqualTo("archive");
        assertThat(drive.writes).containsExactly("move:orig-1:archive");
    }

    @Test
    void movingAFolderOrIntoTheSameFolderWorks() throws Exception {
        connect();
        assertThat(parents(ok("drive_move_file", args("file_id", "archive", "folder_id", "projects"))))
                .containsExactly("projects");
        assertThat(drive.parentOf("archive")).isEqualTo("projects");
        assertThat(parents(ok("drive_move_file", args("file_id", "orig-1", "folder_id", FakeDriveClient.MAIN))))
                .containsExactly(FakeDriveClient.MAIN);
    }

    // --- index -------------------------------------------------------------------------------

    @Test
    void aWriteInAChosenFolderAsksForASyncAndTheNewDocBecomesSearchable() throws Exception {
        connect();
        connection.addFolder(tenant.id(), new Folder("projects", "Projects"));

        JsonObject made = ok("drive_create_file", args("kind", "doc", "name", "Zebra migration plan",
                "folder_id", "projects", "text", "We move the zebra herd to the new pasture in May."));

        assertThat(made.get("index").getAsString()).isEqualTo("sync_started");
        verify(syncNow).request(eq(tenant.id()), any(DriveConnector.class));
        letSyncFinish();
        JsonObject found = ok("search_docs", args("query", "zebra"));
        assertThat(found.toString()).contains("Zebra migration plan");
    }

    @Test
    void aMoveOutOfEveryChosenFolderDropsTheFileFromSearch() throws Exception {
        connect();
        drive.putIn("projects", "plan-1", "Walrus roadmap", DriveText.GOOGLE_DOC, T0, "The walrus roadmap for 2027.");
        // A chosen folder that comes back empty keeps its documents (C2 safety rule), so the folder keeps one file.
        drive.putIn("projects", "keep-1", "Team list", DriveText.GOOGLE_DOC, T0, "Who is on the team.");
        connection.addFolder(tenant.id(), new Folder("projects", "Projects"));
        assertThat(syncService.run(tenant.id(), connector)).map(SyncRun::status).contains(SyncRun.OK);
        assertThat(ok("search_docs", args("query", "walrus")).toString()).contains("Walrus roadmap");

        JsonObject moved = ok("drive_move_file", args("file_id", "plan-1", "folder_id", "archive"));

        assertThat(moved.get("index").getAsString()).isEqualTo("sync_started");
        letSyncFinish();
        assertThat(ok("search_docs", args("query", "walrus")).toString()).doesNotContain("Walrus roadmap");
    }

    @Test
    void aSyncThatCannotStartNeverTurnsTheWriteIntoAnError() throws Exception {
        connect();
        connection.addFolder(tenant.id(), new Folder("projects", "Projects"));
        doThrow(new IllegalStateException("job launcher down")).when(syncNow).request(anyLong(), any());

        JsonObject made = ok("drive_create_file", args("kind", "sheet", "name", "Q3", "folder_id", "projects"));

        assertThat(made.get("index").getAsString()).isEqualTo("sync_failed");
        assertThat(drive.writes).hasSize(1);
    }

    // --- failures ----------------------------------------------------------------------------

    @Test
    void driveNotConnectedSaysSoForEachTool() throws Exception {
        assertThat(error("drive_create_file", args("kind", "doc", "name", "x"))).isEqualTo(NOT_CONNECTED);
        assertThat(error("drive_copy_file", args("file_id", "orig-1"))).isEqualTo(NOT_CONNECTED);
        assertThat(error("drive_move_file", args("file_id", "orig-1", "folder_id", "archive")))
                .isEqualTo(NOT_CONNECTED);
        assertThat(drive.writes).isEmpty();
    }

    /**
     * The grant is removed after DriveActions' own check but before Drive is called: the Drive client's own
     * "not connected" refusal is given in the same words as that check, for each tool.
     */
    @Test
    void aGrantRemovedMidCallGivesTheSameNotConnectedMessage() throws Exception {
        connect();
        DriveClient racing = mock(DriveClient.class);
        SourceAccessException gone = new SourceAccessException(GoogleDriveClient.NOT_CONNECTED_MESSAGE);
        when(racing.createFile(anyLong(), any(), any(), any(), any(), any())).thenThrow(gone);
        when(racing.copyFile(anyLong(), any(), any(), any(), any())).thenThrow(gone);
        when(racing.moveFile(anyLong(), any(), any(), any())).thenThrow(gone);
        DriveActions actions = new DriveActions(connection, racing, connector, syncNow, delegation);

        Map<String, JsonObject> calls = Map.of(
                "drive_create_file", JsonParser.parseString("{\"kind\":\"doc\",\"name\":\"x\"}").getAsJsonObject(),
                "drive_copy_file", JsonParser.parseString("{\"file_id\":\"orig-1\"}").getAsJsonObject(),
                "drive_move_file", JsonParser.parseString("{\"file_id\":\"orig-1\",\"folder_id\":\"archive\"}")
                        .getAsJsonObject());
        for (var c : calls.entrySet()) {
            DocsTools.Outcome outcome = actions.call(tenant.id(), c.getKey(), c.getValue(), null);
            assertThat(outcome.result()).as(c.getKey()).isNull();
            assertThat(outcome.error()).as(c.getKey()).isEqualTo(NOT_CONNECTED);
        }
        verify(syncNow, never()).request(anyLong(), any());
    }

    @Test
    void aReadOnlyGrantAsksForAReconnectAndReadsKeepWorking() throws Exception {
        connect();
        drive.readOnlyGrant = true;

        assertThat(error("drive_create_file", args("kind", "doc", "name", "x"))).isEqualTo(READ_ONLY);
        assertThat(error("drive_copy_file", args("file_id", "orig-1"))).isEqualTo(READ_ONLY);
        assertThat(error("drive_move_file", args("file_id", "orig-1", "folder_id", "archive")))
                .isEqualTo(READ_ONLY);
        assertThat(drive.writes).isEmpty();

        // Syncs and search still work with the read-only grant.
        connection.addFolder(tenant.id(), new Folder(FakeDriveClient.MAIN, "Main"));
        assertThat(syncService.run(tenant.id(), connector)).map(SyncRun::status).contains(SyncRun.OK);
        assertThat(ok("search_docs", args("query", "prices")).toString()).contains("Pricing plan");
    }

    @Test
    void aRevokedGrantGivesTheReconnectMessage() throws Exception {
        connect();
        drive.revoked = true;
        assertThat(error("drive_copy_file", args("file_id", "orig-1"))).isEqualTo(RECONNECT);
        assertThat(drive.writes).isEmpty();
    }

    @Test
    void anUnknownIdGetsTheNoSuchFileMessage() throws Exception {
        connect();
        assertThat(error("drive_copy_file", args("file_id", "does-not-exist"))).isEqualTo(NOT_FOUND);
        assertThat(error("drive_move_file", args("file_id", "does-not-exist", "folder_id", "archive")))
                .isEqualTo(NOT_FOUND);
        assertThat(error("drive_move_file", args("file_id", "orig-1", "folder_id", "no-such-folder")))
                .isEqualTo(NOT_FOUND);
        assertThat(error("drive_create_file", args("kind", "doc", "name", "x", "folder_id", "no-such-folder")))
                .isEqualTo(NOT_FOUND);
        assertThat(drive.writes).isEmpty();
        assertThat(drive.parentOf("orig-1")).isEqualTo(FakeDriveClient.MAIN);
    }

    @Test
    void badArgumentsNameTheFieldAndDriveIsNotCalled() throws Exception {
        connect();
        record Bad(String tool, Map<String, Object> args, String field) {}
        List<Bad> cases = List.of(
                new Bad("drive_create_file", args("name", "x"), "kind"),
                new Bad("drive_create_file", args("kind", "doc"), "name"),
                new Bad("drive_create_file", args("kind", "doc", "name", "   "), "name"),
                new Bad("drive_create_file", args("kind", "spreadsheet", "name", "x"), "kind"),
                new Bad("drive_create_file", args("kind", "sheet", "name", "x", "text", "a,b"), "text"),
                new Bad("drive_create_file", args("kind", "folder", "name", "x", "text", "hi"), "text"),
                new Bad("drive_create_file", args("kind", "doc", "name", "x", "text", "hi", "text_format", "html"),
                        "text_format"),
                new Bad("drive_create_file", args("kind", "doc", "name", "n".repeat(251)), "name"),
                new Bad("drive_create_file", args("kind", "doc", "name", "x", "text", "t".repeat(200_001)), "text"),
                new Bad("drive_create_file", args("kind", "doc", "name", "x", "folder_id", "a/b"), "folder_id"),
                new Bad("drive_copy_file", args("name", "x"), "file_id"),
                new Bad("drive_copy_file", args("file_id", "orig-1?alt=media"), "file_id"),
                new Bad("drive_copy_file", args("file_id", "orig-1", "name", "n".repeat(251)), "name"),
                new Bad("drive_copy_file", args("file_id", "orig-1", "folder_id", "../root"), "folder_id"),
                new Bad("drive_move_file", args("file_id", "orig-1"), "folder_id"),
                new Bad("drive_move_file", args("folder_id", "archive"), "file_id"),
                new Bad("drive_move_file", args("file_id", "orig 1", "folder_id", "archive"), "file_id"),
                new Bad("drive_move_file", args("file_id", "orig-1", "folder_id", "arch%69ve"), "folder_id"));
        for (Bad bad : cases) {
            int callsBefore = drive.calls;
            assertThat(error(bad.tool(), bad.args())).as(bad.tool() + " " + bad.field()).contains(bad.field());
            assertThat(drive.calls).as(bad.tool() + " " + bad.field()).isEqualTo(callsBefore);
        }
        assertThat(drive.writes).isEmpty();
        assertThat(drive.parentOf("orig-1")).isEqualTo(FakeDriveClient.MAIN);
    }

    @Test
    void anErrorNeverContainsATokenOrAUrl() throws Exception {
        connect();
        String message = error("drive_copy_file", args("file_id", "does-not-exist"));
        assertThat(message).doesNotContain("http").doesNotContain("refresh-token-1");
    }
}
