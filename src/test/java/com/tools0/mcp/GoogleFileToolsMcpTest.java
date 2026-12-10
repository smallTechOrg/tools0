package com.tools0.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tools0.IntegrationTest;
import com.tools0.source.drive.DriveClient;
import com.tools0.source.drive.DriveText;
import com.tools0.source.drive.FakeDriveClient;
import com.tools0.source.gmail.FakeTokenSource;
import com.tools0.source.gmail.GmailConnection;
import com.tools0.source.gmail.GmailKey;
import com.tools0.source.gmail.GoogleTokenSource;
import com.tools0.source.gmail.TestKeys;
import com.tools0.web.admin.FakeGoogleConfig;
import com.tools0.zer0.FakeZer0;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

/** SMA-191: open_google_file, drive_list_folder and comment_google_doc, always as the person asking. */
@AutoConfigureMockMvc
@Import(FakeGoogleConfig.class)
@TestPropertySource(properties = {
        "tools0.google.oauth-client-id=client-id-1",
        "tools0.google.oauth-client-secret=client-secret-1",
        "tools0.encryption-key=dG9vbHMwLXRlc3Qta2V5LTMyLWJ5dGVzLWxvbmchISE="
})
class GoogleFileToolsMcpTest extends IntegrationTest {

    static final FakeZer0 ZER0 = FakeZer0.shared();
    /** The email FakeZer0's identity carries. */
    static final String CALLER = "ina@smalltech.in";
    static final Instant T0 = Instant.parse("2026-03-01T09:00:00Z");
    static final String DOC_LINK = "https://docs.google.com/document/d/doc-1/edit?usp=sharing";

    @DynamicPropertySource
    static void zer0(DynamicPropertyRegistry registry) {
        registry.add("tools0.zer0.issuer", () -> ZER0.issuer);
    }

    @Autowired MockMvc mvc;
    @Autowired McpTokens tokens;
    @Autowired FakeDriveClient drive;
    @Autowired FakeTokenSource tokenSource;
    @Autowired GmailConnection gmail;

    String token;
    String role = "editor";

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM mcp_token").update();
        drive.reset();
        tokenSource.reset();
        role = "editor";
        drive.folder("copies", "Copies", DriveClient.MY_DRIVE);
        drive.folder("sub", "Archive", "copies");
        drive.putIn(FakeDriveClient.MAIN, "doc-1", "Pricing plan", DriveText.GOOGLE_DOC, T0,
                "\uFEFFPlans and prices for 2027");
        token = tokens.create(tenant.id(), "Zer0", "test").secret();
    }

    /** The tenant passed "Check access" for smalltech.in: tools0 may act as its people. */
    private void delegate() {
        gmail.connect(tenant.id(), GmailKey.parse(TestKeys.json()).orElseThrow(), TestKeys.json());
        gmail.setDomains(tenant.id(), List.of("smalltech.in"));
    }

    private JsonObject rpc(String method, String params) throws Exception {
        String body = mvc.perform(post("/mcp").header("Authorization", "Bearer " + token)
                        .header("X-Zer0-Identity", ZER0.mint(ZER0.identityClaims("smalltech", role)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}"))
                .andReturn().getResponse().getContentAsString();
        return JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("result");
    }

    private JsonObject call(String tool, Map<String, Object> args) throws Exception {
        return rpc("tools/call", "{\"name\":\"" + tool + "\",\"arguments\":" + new Gson().toJson(args) + "}");
    }

    private JsonObject ok(String tool, Map<String, Object> args) throws Exception {
        JsonObject result = call(tool, args);
        assertThat(result.get("isError").getAsBoolean()).as(result.toString()).isFalse();
        return result.getAsJsonObject("structuredContent");
    }

    /** The error's structuredContent: error (code) and message. */
    private JsonObject refused(String tool, Map<String, Object> args) throws Exception {
        JsonObject result = call(tool, args);
        assertThat(result.get("isError").getAsBoolean()).as(result.toString()).isTrue();
        return result.getAsJsonObject("structuredContent");
    }

    private String errorText(String tool, Map<String, Object> args) throws Exception {
        JsonObject result = call(tool, args);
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

    @Test
    void toolsListAnnouncesReadsAsReadOnlyAndTheCommentAsAWrite() throws Exception {
        Map<String, JsonObject> byName = new LinkedHashMap<>();
        rpc("tools/list", "{}").getAsJsonArray("tools")
                .forEach(t -> byName.put(t.getAsJsonObject().get("name").getAsString(), t.getAsJsonObject()));

        assertThat(byName.get("open_google_file").getAsJsonObject("annotations").get("readOnlyHint").getAsBoolean())
                .isTrue();
        assertThat(byName.get("drive_list_folder").getAsJsonObject("annotations").get("readOnlyHint").getAsBoolean())
                .isTrue();
        JsonObject comment = byName.get("comment_google_doc").getAsJsonObject("annotations");
        assertThat(comment.get("readOnlyHint").getAsBoolean()).isFalse();
        assertThat(comment.get("destructiveHint").getAsBoolean()).isFalse();
        JsonObject listSchema = byName.get("drive_list_folder").getAsJsonObject("inputSchema");
        assertThat(listSchema.getAsJsonObject("properties").getAsJsonObject("limit").get("default").getAsInt())
                .isEqualTo(20);
        assertThat(listSchema.getAsJsonObject("properties").getAsJsonObject("limit").get("maximum").getAsInt())
                .isEqualTo(50);
        assertThat(byName.get("open_google_file").getAsJsonObject("inputSchema").getAsJsonObject("properties")
                .getAsJsonObject("max_chars").get("default").getAsInt()).isEqualTo(40_000);
    }

    @Test
    void opensADocByItsLinkAsThePerson() throws Exception {
        delegate();

        JsonObject doc = ok("open_google_file", args("url", DOC_LINK));

        assertThat(doc.get("title").getAsString()).isEqualTo("Pricing plan");
        assertThat(doc.get("kind").getAsString()).isEqualTo("doc");
        assertThat(doc.get("mime_type").getAsString()).isEqualTo(DriveText.GOOGLE_DOC);
        assertThat(doc.get("url").getAsString()).isEqualTo("https://drive.example/doc-1");
        assertThat(doc.get("owner_email").getAsString()).isEqualTo("asha@example.com");
        assertThat(doc.get("modified_time").getAsString()).isEqualTo("2026-03-01T09:00:00Z");
        assertThat(doc.get("text").getAsString()).isEqualTo("Plans and prices for 2027");
        assertThat(doc.get("truncated").getAsBoolean()).isFalse();
        assertThat(drive.actors).containsOnly(CALLER);
        assertThat(drive.reads).containsExactly("describe:doc-1", "read:doc-1:text/plain");
    }

    @Test
    void longTextIsCutAtMaxChars() throws Exception {
        delegate();
        drive.putIn(FakeDriveClient.MAIN, "long", "Long", DriveText.GOOGLE_DOC, T0, "x".repeat(500));

        JsonObject doc = ok("open_google_file", args("url", "long", "max_chars", 120));

        assertThat(doc.get("text").getAsString()).hasSize(120);
        assertThat(doc.get("truncated").getAsBoolean()).isTrue();
    }

    @Test
    void aSheetComesAsEveryTabThenItsRows() throws Exception {
        delegate();
        drive.putIn(FakeDriveClient.MAIN, "sheet-1", "Pipeline", DriveText.GOOGLE_SHEET, T0, "first tab only");
        drive.exports.put("sheet-1", xlsx());

        JsonObject sheet = ok("open_google_file",
                args("url", "https://docs.google.com/spreadsheets/d/sheet-1/edit#gid=0"));

        assertThat(sheet.get("kind").getAsString()).isEqualTo("sheet");
        assertThat(sheet.get("text").getAsString())
                .isEqualTo("Tab: Leads\nCompany\tStage\nAcme\tWon\n\nTab: Notes\nCall back Monday");
        assertThat(drive.reads).contains("read:sheet-1:" + DriveText.XLSX);
    }

    @Test
    void aPdfIsDownloadedAndAFolderOrImageIsUnsupported() throws Exception {
        delegate();
        drive.putIn(FakeDriveClient.MAIN, "pdf-1", "Contract.pdf", DriveText.PDF, T0, pdf("Signed contract"),
                null);
        drive.putIn(FakeDriveClient.MAIN, "img-1", "Logo.png", "image/png", T0, "png");

        JsonObject pdf = ok("open_google_file", args("url", "https://drive.google.com/file/d/pdf-1/view"));
        assertThat(pdf.get("kind").getAsString()).isEqualTo("pdf");
        assertThat(pdf.get("text").getAsString()).contains("Signed contract");

        assertThat(refused("open_google_file", args("url", "https://drive.google.com/open?id=img-1"))
                .get("error").getAsString()).isEqualTo("unsupported");
        assertThat(refused("open_google_file", args("url", "https://drive.google.com/drive/folders/copies"))
                .get("error").getAsString()).isEqualTo("unsupported");
    }

    @Test
    void aFileTheCallerCannotSeeIsNotFoundAndATooLargeExportSaysSo() throws Exception {
        delegate();
        drive.sharedOnlyWith.put("doc-1", Set.of("someone@smalltech.in"));
        drive.putIn(FakeDriveClient.MAIN, "huge", "Huge", DriveText.GOOGLE_DOC, T0, "x");
        drive.tooLargeToExport.add("huge");

        JsonObject missing = refused("open_google_file", args("url", DOC_LINK));
        assertThat(missing.get("error").getAsString()).isEqualTo("not_found");
        assertThat(missing.get("message").getAsString()).contains("you cannot see it");
        assertThat(refused("open_google_file", args("url", "huge")).get("error").getAsString())
                .isEqualTo("too_large");
    }

    @Test
    void withoutDelegationThereIsNoFallbackToTheConnectedAccount() throws Exception {
        // Delegation is not set up: nothing is read, and never as the connected account instead.
        JsonObject notSetUp = refused("open_google_file", args("url", DOC_LINK));
        assertThat(notSetUp.get("error").getAsString()).isEqualTo("no_access");
        assertThat(notSetUp.get("message").getAsString()).isEqualTo(GoogleFileTools.NOT_SET_UP);

        gmail.connect(tenant.id(), GmailKey.parse(TestKeys.json()).orElseThrow(), TestKeys.json());
        gmail.setDomains(tenant.id(), List.of("other-company.com"));
        assertThat(refused("drive_list_folder", args("folder", "copies")).get("message").getAsString())
                .isEqualTo(GoogleFileTools.NOT_YOUR_DOMAIN);
        assertThat(drive.calls).isZero();
        assertThat(tokenSource.requests).isEmpty();
    }

    @Test
    void anUnapprovedDriveScopeNamesTheScopeToAdd() throws Exception {
        delegate();
        drive.delegationRefusal = new FakeDriveClient.DelegationRefusal(GoogleTokenSource.driveDelegation(CALLER));

        JsonObject refusal = refused("open_google_file", args("url", DOC_LINK));

        assertThat(refusal.get("error").getAsString()).isEqualTo("no_access");
        assertThat(refusal.get("message").getAsString()).contains("https://www.googleapis.com/auth/drive");
    }

    @Test
    void listsAFoldersDirectChildrenWithTotalAndTruncated() throws Exception {
        delegate();
        for (int i = 1; i <= 8; i++) {
            drive.putIn("copies", "copy-" + i, "Invoice " + i, DriveText.PDF, T0, "x");
        }
        drive.putIn("sub", "deep", "Deep file", DriveText.GOOGLE_DOC, T0, "not a direct child");

        JsonObject all = ok("drive_list_folder", args("folder", "https://drive.google.com/drive/u/0/folders/copies"));

        assertThat(all.get("folder").getAsString()).isEqualTo("Copies");
        assertThat(all.get("total").getAsInt()).isEqualTo(9); // 8 files and the Archive folder, not the deep file
        assertThat(all.get("truncated").getAsBoolean()).isFalse();
        JsonArray items = all.getAsJsonArray("items");
        assertThat(items).hasSize(9);
        JsonObject first = items.get(0).getAsJsonObject();
        assertThat(first.get("name").getAsString()).isEqualTo("Archive");
        assertThat(first.get("mime_type").getAsString()).isEqualTo(DriveText.FOLDER);
        JsonObject invoice = items.get(1).getAsJsonObject();
        assertThat(invoice.keySet()).contains("name", "url", "mime_type", "modified_time", "owner_email");
        assertThat(invoice.get("url").getAsString()).isEqualTo("https://drive.example/copy-1");

        JsonObject limited = ok("drive_list_folder", args("folder", "copies", "limit", 3, "name_contains", "invoice"));
        assertThat(limited.getAsJsonArray("items")).hasSize(3);
        assertThat(limited.get("total").getAsInt()).isEqualTo(8);
        assertThat(limited.get("truncated").getAsBoolean()).isTrue();

        // limit above the maximum is held at 50.
        ok("drive_list_folder", args("folder", "copies", "limit", 500));
        assertThat(drive.actors).containsOnly(CALLER);
    }

    @Test
    void listingAFileOrAnUnknownFolderIsRefused() throws Exception {
        delegate();

        assertThat(refused("drive_list_folder", args("folder", "doc-1")).get("error").getAsString())
                .isEqualTo("unsupported");
        assertThat(refused("drive_list_folder", args("folder", "nope")).get("error").getAsString())
                .isEqualTo("not_found");
    }

    @Test
    void commentsOnADocAsThePersonAndLinksToTheComment() throws Exception {
        delegate();

        JsonObject made = ok("comment_google_doc", args("url", DOC_LINK, "text", "Q3 numbers are out of date",
                "quote", "Q3 revenue"));

        assertThat(made.get("comment_id").getAsString()).isEqualTo("AAAA1");
        assertThat(made.get("url").getAsString()).isEqualTo("https://drive.example/doc-1?disco=AAAA1");
        assertThat(made.get("title").getAsString()).isEqualTo("Pricing plan");
        assertThat(drive.comments).containsExactly(
                new FakeDriveClient.AddedComment("doc-1", "Q3 numbers are out of date", "Q3 revenue", CALLER));
        assertThat(drive.writes).isEmpty(); // a comment never edits the file
    }

    @Test
    void aCommentTooLongOrWhereThePersonMayNotCommentIsRefused() throws Exception {
        delegate();
        drive.noComment.add("doc-1");

        assertThat(errorText("comment_google_doc", args("url", DOC_LINK, "text", "x".repeat(2001))))
                .contains("longer than 2000");
        assertThat(refused("comment_google_doc", args("url", DOC_LINK, "text", "hi")).get("error").getAsString())
                .isEqualTo("no_access");
        assertThat(drive.comments).isEmpty();
    }

    @Test
    void aViewerCanReadButNotComment() throws Exception {
        delegate();
        role = "viewer";

        ok("open_google_file", args("url", DOC_LINK));
        ok("drive_list_folder", args("folder", "copies"));
        assertThat(errorText("comment_google_doc", args("url", DOC_LINK, "text", "hi"))).contains("editor role");
        assertThat(drive.comments).isEmpty();
    }

    @Test
    void undeclaredArgumentsAndForeignLinksAreRefused() throws Exception {
        delegate();

        assertThat(errorText("open_google_file", args("url", DOC_LINK, "file_id", "doc-1")))
                .contains("does not take file_id");
        assertThat(errorText("drive_list_folder", args("folder", "copies", "since", "2026-01-01")))
                .contains("does not take since");
        assertThat(errorText("open_google_file", args("url", "https://evil.example/document/d/doc-1/edit")))
                .contains("must be a Google Docs, Sheets, Slides or Drive link");
        // The injected asker id is declared, so Zer0 can send it.
        ok("open_google_file", args("url", DOC_LINK, "asker_slack_id", "U123"));
        assertThat(drive.reads).containsExactly("describe:doc-1", "read:doc-1:text/plain");
    }

    @Test
    void linksGiveTheirFileIds() {
        assertThat(GoogleFileTools.fileId("https://docs.google.com/document/d/1AbC_-x/edit", "url")).isEqualTo("1AbC_-x");
        assertThat(GoogleFileTools.fileId("https://docs.google.com/presentation/d/p1/edit#slide=id.p", "url"))
                .isEqualTo("p1");
        assertThat(GoogleFileTools.fileId("https://docs.google.com/document/u/1/d/d2/edit", "url")).isEqualTo("d2");
        assertThat(GoogleFileTools.fileId("https://drive.google.com/file/d/f3/view?usp=drive_link", "url"))
                .isEqualTo("f3");
        assertThat(GoogleFileTools.fileId("https://drive.google.com/open?id=f4&authuser=0", "url")).isEqualTo("f4");
        assertThat(GoogleFileTools.fileId("https://drive.google.com/drive/folders/fold5?usp=sharing", "url"))
                .isEqualTo("fold5");
        assertThat(GoogleFileTools.fileId(" root ", "folder")).isEqualTo("root");
    }

    /** A two-tab workbook, as Drive exports a Google Sheet. */
    private static byte[] xlsx() throws IOException {
        return zip("xl/workbook.xml", "<workbook><sheets><sheet name='Leads' sheetId='1'/>"
                        + "<sheet name='Notes' sheetId='2'/></sheets></workbook>",
                "xl/sharedStrings.xml", "<sst><si><t>Company</t></si><si><t>Acme</t></si></sst>",
                "xl/worksheets/sheet1.xml", "<worksheet><sheetData>"
                        + "<row><c t='s'><v>0</v></c><c t='inlineStr'><is><t>Stage</t></is></c></row>"
                        + "<row><c t='s'><v>1</v></c><c t='inlineStr'><is><t>Won</t></is></c></row>"
                        + "</sheetData></worksheet>",
                "xl/worksheets/sheet2.xml", "<worksheet><sheetData>"
                        + "<row><c t='inlineStr'><is><t>Call back Monday</t></is></c></row></sheetData></worksheet>");
    }

    private static byte[] zip(String... namesAndContents) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            for (int i = 0; i < namesAndContents.length; i += 2) {
                zip.putNextEntry(new java.util.zip.ZipEntry(namesAndContents[i]));
                zip.write(namesAndContents[i + 1].getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    /** A one-page PDF with the text on it. */
    private static byte[] pdf(String text) throws IOException {
        try (org.apache.pdfbox.pdmodel.PDDocument doc = new org.apache.pdfbox.pdmodel.PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            org.apache.pdfbox.pdmodel.PDPage page = new org.apache.pdfbox.pdmodel.PDPage();
            doc.addPage(page);
            try (org.apache.pdfbox.pdmodel.PDPageContentStream content =
                         new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page)) {
                content.beginText();
                content.setFont(new org.apache.pdfbox.pdmodel.font.PDType1Font(
                        org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(72, 700);
                content.showText(text);
                content.endText();
            }
            doc.save(out);
            return out.toByteArray();
        }
    }
}
