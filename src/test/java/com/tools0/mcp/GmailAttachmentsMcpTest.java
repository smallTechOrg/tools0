package com.tools0.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tools0.IntegrationTest;
import com.tools0.source.SyncService;
import com.tools0.source.drive.DriveClient;
import com.tools0.source.drive.DriveConnection;
import com.tools0.source.drive.DriveText;
import com.tools0.source.drive.FakeDriveClient;
import com.tools0.source.gmail.FakeGmailClient;
import com.tools0.source.gmail.GmailClient.AttachmentInfo;
import com.tools0.source.gmail.GmailConnection;
import com.tools0.source.gmail.GmailKey;
import com.tools0.source.gmail.TestKeys;
import com.tools0.web.admin.FakeGoogleConfig;
import com.tools0.web.admin.FakeToolClientsConfig;
import com.tools0.zer0.FakeZer0;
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
import org.springframework.test.web.servlet.MockMvc;

/** SMA-186: save a Gmail attachment to a Drive folder, both steps as the caller. */
@AutoConfigureMockMvc
@Import({FakeGoogleConfig.class, FakeToolClientsConfig.class})
@TestPropertySource(properties = {
        "tools0.google.oauth-client-id=client-id-1",
        "tools0.google.oauth-client-secret=client-secret-1",
        "tools0.encryption-key=dG9vbHMwLXRlc3Qta2V5LTMyLWJ5dGVzLWxvbmchISE="
})
class GmailAttachmentsMcpTest extends IntegrationTest {

    static final FakeZer0 ZER0 = FakeZer0.shared();
    static final String CALLER = "ina@smalltech.in";
    static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) {
        registry.add("tools0.zer0.issuer", () -> ZER0.issuer);
        // tools0's own keyless service account
        registry.add("tools0.google.delegation-service-account", () -> TestKeys.EMAIL);
        registry.add("tools0.google.delegation-client-id", () -> TestKeys.CLIENT_ID);
    }

    @Autowired MockMvc mvc;
    @Autowired McpTokens tokens;
    @Autowired FakeDriveClient drive;
    @Autowired FakeGmailClient gmailApi;
    @Autowired DriveConnection driveConnection;
    @Autowired GmailConnection gmail;
    @Autowired SyncService syncService;

    String token;

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM mcp_token").update();
        drive.reset();
        gmailApi.reset();
        drive.folder("invoices", "Invoices", DriveClient.MY_DRIVE);
        token = tokens.create(tenant.id(), "Zer0", "test").secret();
        gmail.setDomains(tenant.id(), List.of("smalltech.in")); // Check access passed
        gmailApi.addAttachments(CALLER, "m1", "March invoices",
                new AttachmentInfo("att-pdf", "invoice-march.pdf", "application/pdf", 12),
                new AttachmentInfo("att-docx", "Proposal.docx", DOCX, 9),
                new AttachmentInfo("att-xlsx", "Budget.xlsx", "application/octet-stream", 6));
        gmailApi.attachmentBytes.put("att-pdf", "%PDF-1.4 hi".getBytes());
        gmailApi.attachmentBytes.put("att-docx", "docx-body".getBytes());
        gmailApi.attachmentBytes.put("att-xlsx", "xlsx".getBytes());
    }

    @AfterEach
    void letSyncFinish() {
        await().atMost(15, TimeUnit.SECONDS).until(() -> driveConnection.source(tenant.id())
                .map(s -> !syncService.isRunning(tenant.id(), s.id())).orElse(true));
    }

    private JsonObject call(String role, String tool, Map<String, Object> args) throws Exception {
        String body = mvc.perform(post("/mcp").header("Authorization", "Bearer " + token)
                        .header("X-Zer0-Identity", ZER0.mint(ZER0.identityClaims("smalltech", role)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                                + tool + "\",\"arguments\":" + new Gson().toJson(args) + "}}"))
                .andReturn().getResponse().getContentAsString();
        return JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("result");
    }

    private JsonObject ok(String tool, Map<String, Object> args) throws Exception {
        JsonObject result = call("editor", tool, args);
        assertThat(result.get("isError").getAsBoolean()).as(result.toString()).isFalse();
        return result.getAsJsonObject("structuredContent");
    }

    private String error(String role, String tool, Map<String, Object> args) throws Exception {
        JsonObject result = call(role, tool, args);
        assertThat(result.get("isError").getAsBoolean()).as(result.toString()).isTrue();
        return result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
    }

    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    // --- discovery ---------------------------------------------------------------------------

    @Test
    void listingAMessageShowsEachAttachmentsIdNameAndSize() throws Exception {
        JsonObject listed = ok("gmail_list_attachments", args("message_id", "m1"));

        JsonArray messages = listed.getAsJsonArray("messages");
        assertThat(messages).hasSize(1);
        JsonObject m = messages.get(0).getAsJsonObject();
        assertThat(m.get("subject").getAsString()).isEqualTo("March invoices");
        JsonArray files = m.getAsJsonArray("attachments");
        assertThat(files).hasSize(3);
        JsonObject pdf = files.get(0).getAsJsonObject();
        assertThat(pdf.get("attachment_id").getAsString()).isEqualTo("att-pdf");
        assertThat(pdf.get("filename").getAsString()).isEqualTo("invoice-march.pdf");
        assertThat(pdf.get("size_bytes").getAsLong()).isEqualTo(12);
    }

    @Test
    void aSearchOnlyEverReadsTheCallersOwnMailbox() throws Exception {
        gmailApi.addAttachments("bob@smalltech.in", "b1", "Bob's payroll",
                new AttachmentInfo("att-secret", "payroll.xlsx", "application/vnd.ms-excel", 5));

        JsonObject listed = ok("gmail_list_attachments", args("query", "from:ana newer_than:7d",
                "mailbox", "bob@smalltech.in"));

        assertThat(listed.getAsJsonArray("messages")).hasSize(1);
        assertThat(listed.toString()).doesNotContain("payroll");
        assertThat(gmailApi.messageQueries).containsExactly(CALLER + "|has:attachment from:ana newer_than:7d");
        // A message id of someone else's mailbox is simply not found in the caller's.
        assertThat(error("editor", "gmail_list_attachments", args("message_id", "b1"))).isEqualTo(GmailActions.NO_MESSAGE);
        assertThat(error("editor", "gmail_save_attachment_to_drive", args("message_id", "b1",
                "attachment_id", "att-secret", "folder_id", "invoices"))).isEqualTo(GmailActions.NO_MESSAGE);
        assertThat(gmailApi.attachmentReads).isEmpty();
    }

    @Test
    void listingNeedsAMessageIdOrAQuery() throws Exception {
        assertThat(error("viewer", "gmail_list_attachments", args())).contains("message_id or query is required");
    }

    // --- saving ------------------------------------------------------------------------------

    @Test
    void anAttachmentIsDownloadedAndUploadedAsTheCallerKeepingItsNameAndFormat() throws Exception {
        JsonObject saved = ok("gmail_save_attachment_to_drive", args("message_id", "m1", "attachment_id", "att-pdf",
                "folder_id", "invoices"));

        String id = saved.get("file_id").getAsString();
        assertThat(saved.get("name").getAsString()).isEqualTo("invoice-march.pdf");
        assertThat(saved.get("mime_type").getAsString()).isEqualTo("application/pdf");
        assertThat(saved.get("web_view_link").getAsString()).isEqualTo("https://drive.example/" + id);
        assertThat(saved.getAsJsonArray("parent_ids").get(0).getAsString()).isEqualTo("invoices");
        assertThat(drive.uploads.get(id)).isEqualTo("%PDF-1.4 hi".getBytes());
        assertThat(drive.uploadTypes.get(id)).isEqualTo("application/pdf");
        assertThat(gmailApi.attachmentReads).containsExactly(CALLER + ":m1:att-pdf");
        assertThat(drive.actors).containsExactly(CALLER);
        assertThat(drive.owners.get(id)).isEqualTo(CALLER);
    }

    @Test
    void anOptionalNewNameAndAFilenameInsteadOfAnId() throws Exception {
        JsonObject saved = ok("gmail_save_attachment_to_drive", args("message_id", "m1",
                "filename", "INVOICE-MARCH.PDF", "folder_id", "invoices", "name", "March invoice"));

        assertThat(saved.get("name").getAsString()).isEqualTo("March invoice");
        assertThat(gmailApi.attachmentReads).containsExactly(CALLER + ":m1:att-pdf");
    }

    @Test
    void anAttachmentIdThatChangedIsFoundAgainByFilename() throws Exception {
        ok("gmail_save_attachment_to_drive", args("message_id", "m1", "attachment_id", "stale-id",
                "filename", "Proposal.docx", "folder_id", "invoices"));

        assertThat(gmailApi.attachmentReads).containsExactly(CALLER + ":m1:att-docx");
    }

    @Test
    void officeFilesCanBeConvertedToGoogleFormatsAndOnlyOnRequest() throws Exception {
        JsonObject doc = ok("gmail_save_attachment_to_drive", args("message_id", "m1", "attachment_id", "att-docx",
                "folder_id", "invoices", "convert", true));
        JsonObject sheet = ok("gmail_save_attachment_to_drive", args("message_id", "m1", "attachment_id", "att-xlsx",
                "folder_id", "invoices", "convert", true));
        JsonObject kept = ok("gmail_save_attachment_to_drive", args("message_id", "m1", "attachment_id", "att-docx",
                "folder_id", "invoices"));

        assertThat(doc.get("mime_type").getAsString()).isEqualTo(DriveText.GOOGLE_DOC);
        assertThat(doc.get("name").getAsString()).isEqualTo("Proposal");
        assertThat(drive.uploadTypes.get(doc.get("file_id").getAsString())).isEqualTo(DOCX);
        assertThat(sheet.get("mime_type").getAsString()).isEqualTo(DriveText.GOOGLE_SHEET);
        assertThat(kept.get("mime_type").getAsString()).isEqualTo(DOCX);
        assertThat(kept.get("name").getAsString()).isEqualTo("Proposal.docx");
    }

    @Test
    void aFileThatCannotBeConvertedIsRefusedWithoutDownloadingIt() throws Exception {
        assertThat(error("editor", "gmail_save_attachment_to_drive", args("message_id", "m1",
                "attachment_id", "att-pdf", "folder_id", "invoices", "convert", true)))
                .contains("invoice-march.pdf can't be converted");
        assertThat(gmailApi.attachmentReads).isEmpty();
    }

    @Test
    void overTheSizeLimitIsRefusedWithAClearMessageBeforeAnyDownload() throws Exception {
        gmailApi.addAttachments(CALLER, "big", "Video",
                new AttachmentInfo("att-big", "demo.mov", "video/quicktime", 26L * 1024 * 1024));

        String message = error("editor", "gmail_save_attachment_to_drive", args("message_id", "big",
                "attachment_id", "att-big", "folder_id", "invoices"));

        assertThat(message).isEqualTo("demo.mov is 26.0 MB; tools0 saves attachments up to 25 MB. "
                + "Download it from Gmail and upload it to Drive yourself.");
        assertThat(gmailApi.attachmentReads).isEmpty();
        assertThat(drive.writes).isEmpty();
    }

    @Test
    void aFileThatTurnsOutBiggerThanGmailSaidIsRefusedToo() throws Exception {
        gmailApi.addAttachments(CALLER, "liar", "Big",
                new AttachmentInfo("att-liar", "data.bin", "application/octet-stream", 100));
        gmailApi.attachmentBytes.put("att-liar", new byte[(int) GmailActions.MAX_BYTES + 1]);

        assertThat(error("editor", "gmail_save_attachment_to_drive", args("message_id", "liar",
                "attachment_id", "att-liar", "folder_id", "invoices"))).contains("saves attachments up to 25 MB");
        assertThat(drive.writes).isEmpty();
    }

    @Test
    void badAndUnknownAttachmentsGetPlainMessages() throws Exception {
        assertThat(error("editor", "gmail_save_attachment_to_drive", args("message_id", "m1", "folder_id", "invoices")))
                .contains("attachment_id or filename is required");
        assertThat(error("editor", "gmail_save_attachment_to_drive", args("message_id", "m1",
                "filename", "nope.txt", "folder_id", "invoices")))
                .contains("No attachment on that message matches").contains("invoice-march.pdf");
        assertThat(error("editor", "gmail_save_attachment_to_drive", args("attachment_id", "att-pdf",
                "folder_id", "invoices"))).contains("message_id is required");
        assertThat(error("editor", "gmail_save_attachment_to_drive", args("message_id", "m1",
                "attachment_id", "att-pdf"))).contains("folder_id is required");
        assertThat(error("editor", "gmail_save_attachment_to_drive", args("message_id", "m1",
                "attachment_id", "att-pdf", "folder_id", "no-such-folder"))).contains("has no file or folder");
        assertThat(drive.writes).isEmpty();
    }

    // --- who, and as whom ----------------------------------------------------------------------

    @Test
    void savingNeedsTheEditorRoleButListingDoesNot() throws Exception {
        assertThat(error("viewer", "gmail_save_attachment_to_drive", args("message_id", "m1",
                "attachment_id", "att-pdf", "folder_id", "invoices")))
                .isEqualTo("You need the editor role for tools0 to do that. Ask a Zer0 admin.");
        assertThat(drive.writes).isEmpty();
        assertThat(call("viewer", "gmail_list_attachments", args("message_id", "m1")).get("isError").getAsBoolean())
                .isFalse();
    }

    @Test
    void theToolsAreListedWithTheRightHints() throws Exception {
        String body = mvc.perform(post("/mcp").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .andReturn().getResponse().getContentAsString();
        Map<String, JsonObject> byName = new HashMap<>();
        JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("result").getAsJsonArray("tools")
                .forEach(t -> byName.put(t.getAsJsonObject().get("name").getAsString(), t.getAsJsonObject()));

        assertThat(byName.get("gmail_list_attachments").getAsJsonObject("annotations").get("readOnlyHint")
                .getAsBoolean()).isTrue();
        JsonObject save = byName.get("gmail_save_attachment_to_drive");
        assertThat(save.getAsJsonObject("annotations").get("readOnlyHint").getAsBoolean()).isFalse();
        assertThat(save.getAsJsonObject("inputSchema").get("required").toString()).contains("message_id", "folder_id");
    }

    @Test
    void aCallerOutsideTheVerifiedDomainCannotReadAnyMailboxWithToolsZerosKey() throws Exception {
        gmail.setDomains(tenant.id(), List.of("other-company.com"));

        assertThat(error("editor", "gmail_list_attachments", args("message_id", "m1")))
                .isEqualTo(GmailActions.NOT_YOUR_DOMAIN);
        assertThat(error("editor", "gmail_save_attachment_to_drive", args("message_id", "m1",
                "attachment_id", "att-pdf", "folder_id", "invoices"))).isEqualTo(GmailActions.NOT_YOUR_DOMAIN);
        assertThat(gmailApi.attachmentReads).isEmpty();
        assertThat(gmailApi.keysSeen).isEmpty();
    }

    @Test
    void withNoWorkspaceAccessSetUpTheToolsSayWhatAnAdminMustDo() throws Exception {
        gmail.setDomains(tenant.id(), List.of());

        assertThat(error("editor", "gmail_list_attachments", args("message_id", "m1"))).isEqualTo(GmailActions.NO_ACCESS);
    }

    @Test
    void aTenantWithItsOwnKeyAndNoDelegationReadsAsTheCallerButUploadsWithTheOauthGrant() throws Exception {
        gmail.setDomains(tenant.id(), List.of());
        gmail.connect(tenant.id(), GmailKey.parse(TestKeys.json()).orElseThrow(), TestKeys.json());
        driveConnection.connect(tenant.id(), "asha@example.com", "refresh-token-1");

        JsonObject saved = ok("gmail_save_attachment_to_drive", args("message_id", "m1", "attachment_id", "att-pdf",
                "folder_id", "invoices"));

        assertThat(gmailApi.attachmentReads).containsExactly(CALLER + ":m1:att-pdf");
        assertThat(drive.actors).containsExactly("oauth");
        assertThat(drive.owners.get(saved.get("file_id").getAsString())).isEqualTo("oauth");
    }

    @Test
    void withNeitherDelegationNorADriveGrantTheUploadSaysDriveIsNotConnected() throws Exception {
        gmail.setDomains(tenant.id(), List.of());
        gmail.connect(tenant.id(), GmailKey.parse(TestKeys.json()).orElseThrow(), TestKeys.json());

        assertThat(error("editor", "gmail_save_attachment_to_drive", args("message_id", "m1",
                "attachment_id", "att-pdf", "folder_id", "invoices"))).contains("Google Drive is not connected");
        assertThat(gmailApi.attachmentReads).isEmpty();
    }
}
