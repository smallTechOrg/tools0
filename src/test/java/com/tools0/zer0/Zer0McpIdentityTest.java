package com.tools0.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tools0.mcp.McpTokens;
import com.tools0.source.drive.DriveConnection;
import com.tools0.source.drive.DriveText;
import com.tools0.source.drive.FakeDriveClient;
import com.tools0.tenant.Tenant;
import com.tools0.web.admin.FakeGoogleConfig;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

/**
 * Contract A: X-Zer0-Identity on /mcp tool calls, verified against the local fake Zer0. Every tool call needs it.
 */
@Import(FakeGoogleConfig.class)
@TestPropertySource(properties = "tools0.encryption-key=dG9vbHMwLXRlc3Qta2V5LTMyLWJ5dGVzLWxvbmchISE=")
class Zer0McpIdentityTest extends Zer0Test {

    @Autowired
    McpTokens mcpTokens;

    @Autowired
    Zer0Tokens zer0Tokens;

    @Autowired
    FakeDriveClient drive;

    @Autowired
    DriveConnection driveConnection;

    String token;
    String acmeToken;
    Tenant acme;

    @BeforeEach
    void setUp() {
        token = mcpTokens.create(tenant.id(), "Zer0", "test").secret();
        acme = tenants.create("acme", "Acme");
        acmeToken = mcpTokens.create(acme.id(), "Zer0", "test").secret();
        long source = jdbc.sql("INSERT INTO source (tenant_id, kind, name) VALUES (:t, 'GOOGLE_DRIVE', 'Drive') RETURNING id")
                .param("t", tenant.id()).query(Long.class).single();
        doc(source, "d1", "Refund policy", "Customers on the monthly plan get a full refund within 21 days.", false);
        long restricted = doc(source, "d2", "Salary bands", "Engineering salary bands for 2026 are confidential.", true);
        jdbc.sql("INSERT INTO document_principal (tenant_id, document_id, principal) VALUES (:t, :d, 'u1')")
                .param("t", tenant.id()).param("d", restricted).update();
    }

    private long doc(long source, String externalId, String title, String body, boolean isRestricted) {
        return jdbc.sql("""
                        INSERT INTO document (tenant_id, source_id, external_id, title, mime_type, url, owner_name,
                                              modified_at, body, body_chars, restricted)
                        VALUES (:t, :s, :e, :title, 'text/plain', :url, 'Meera', now(), :body, :chars, :r) RETURNING id
                        """)
                .param("t", tenant.id()).param("s", source).param("e", externalId).param("title", title)
                .param("url", "https://docs.example/" + externalId).param("body", body)
                .param("chars", body.length()).param("r", isRestricted).query(Long.class).single();
    }

    private JsonObject call(String bearer, String identity, String tool, String arguments) throws Exception {
        var request = post("/mcp").contentType(MediaType.APPLICATION_JSON).header("Authorization", "Bearer " + bearer)
                .content("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
                        + "\",\"arguments\":" + arguments + "}}");
        if (identity != null) {
            request.header("X-Zer0-Identity", identity);
        }
        var response = mvc.perform(request).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        JsonObject body = JsonParser.parseString(response.getContentAsString()).getAsJsonObject();
        assertThat(body.has("error")).as("refusals are tool results, not JSON-RPC errors").isFalse();
        return body.getAsJsonObject("result");
    }

    private static boolean isError(JsonObject result) {
        return result.get("isError").getAsBoolean();
    }

    private static String text(JsonObject result) {
        return result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
    }

    private String identity(String tenant, String... roles) {
        return ZER0.mint(ZER0.identityClaims(tenant, roles));
    }

    private static final String SEARCH = "{\"query\":\"refund\"}";

    @Test
    void aValidViewerIdentityMaySearch() throws Exception {
        JsonObject result = call(token, identity("smalltech-in", "viewer"), "search_docs", SEARCH);
        assertThat(isError(result)).isFalse();
        assertThat(text(result)).contains("Refund policy");
    }

    @Test
    void theTenantClaimIsMappedOrTakenAsTheSameSlug() throws Exception {
        assertThat(isError(call(token, identity("smalltech", "viewer"), "search_docs", SEARCH))).isFalse();
        assertThat(isError(call(acmeToken, identity("acme", "viewer"), "search_docs", SEARCH))).isFalse();
    }

    @Test
    void anIdentityForAnotherTenantThanTheMcpTokensIsRefused() throws Exception {
        // The smalltech person through acme's MCP token, and the other way round.
        JsonObject viaAcme = call(acmeToken, identity("smalltech-in", "admin"), "search_docs", SEARCH);
        assertThat(isError(viaAcme)).isTrue();
        assertThat(text(viaAcme)).contains("You don't have access to tools0");
        assertThat(isError(call(token, identity("acme", "admin"), "search_docs", SEARCH))).isTrue();
        // A Zer0 tenant tools0 knows nothing of.
        assertThat(isError(call(token, identity("globex", "admin"), "search_docs", SEARCH))).isTrue();
    }

    @Test
    void invalidTokensAreRefusedAsToolErrors() throws Exception {
        Map<String, Object> wrongAud = ZER0.identityClaims("smalltech-in", "viewer");
        wrongAud.put("aud", "sales0");
        Map<String, Object> wrongIss = ZER0.identityClaims("smalltech-in", "viewer");
        wrongIss.put("iss", "https://not-zer0.example");
        Map<String, Object> expired = ZER0.identityClaims("smalltech-in", "viewer");
        expired.put("iat", (Long) expired.get("iat") - 1000);
        expired.put("exp", (Long) expired.get("iat") + 300);
        String badSignature = FakeZer0.mint(ZER0.identityClaims("smalltech-in", "viewer"), "k1",
                FakeZer0.newKey().getPrivate());
        for (String bad : new String[] {ZER0.mint(wrongAud), ZER0.mint(wrongIss), ZER0.mint(expired), badSignature,
                "garbage"}) {
            JsonObject result = call(token, bad, "search_docs", SEARCH);
            assertThat(isError(result)).isTrue();
            assertThat(text(result)).contains("could not be verified").doesNotContain("Refund");
        }
    }

    @Test
    void aPersonWithNoRoleForTools0IsRefusedEverything() throws Exception {
        for (String tool : new String[] {"ask_docs", "search_docs", "read_document", "record_feedback",
                "submit_correction"}) {
            JsonObject result = call(token, identity("smalltech-in"), tool, "{\"query\":\"refund\",\"question\":\"x\"}");
            assertThat(isError(result)).as(tool).isTrue();
            assertThat(text(result)).isEqualTo("You don't have access to tools0. Ask a Zer0 admin.");
        }
    }

    @Test
    void creatingSomethingNeedsEditorAndViewerIsEnoughForTheRest() throws Exception {
        String args = "{\"team\":\"ENG\",\"title\":\"Bug\"}";
        JsonObject asViewer = call(token, identity("smalltech-in", "viewer"), "linear_create_issue", args);
        assertThat(isError(asViewer)).isTrue();
        assertThat(text(asViewer)).contains("editor role");

        // An editor gets past the identity check; Linear itself is not connected in this test.
        JsonObject asEditor = call(token, identity("smalltech-in", "editor"), "linear_create_issue", args);
        assertThat(text(asEditor)).contains("Linear is not connected");
        // Trello is borrowed from Zer0 (SMA-219): past the identity check, Zer0's own refusal is the answer.
        ZER0.trelloRefusal = "Trello is not connected in Zer0 for smalltech-in.";
        JsonObject asAdmin;
        try {
            asAdmin = call(token, identity("smalltech-in", "admin"), "trello_create_card",
                    "{\"board\":\"b\",\"list\":\"l\",\"title\":\"t\"}");
        } finally {
            ZER0.trelloRefusal = null;
        }
        assertThat(text(asAdmin)).isEqualTo("Trello is not connected in Zer0 for smalltech-in.");

        assertThat(text(call(token, identity("smalltech-in", "viewer"), "linear_list_teams", "{}")))
                .contains("Linear is not connected");
        // tools0 adds no role rule of its own for Trello: Zer0 decides who may borrow trello:write.
        for (String tool : new String[] {"trello_create_card", "trello_update_card", "trello_comment"}) {
            assertThat(McpIdentityGate.required(tool)).as(tool).isEqualTo(Zer0Tokens.Role.VIEWER);
        }
        assertThat(McpIdentityGate.required("record_feedback")).isEqualTo(Zer0Tokens.Role.VIEWER);
        assertThat(McpIdentityGate.required("submit_correction")).isEqualTo(Zer0Tokens.Role.VIEWER);
    }

    @Test
    void driveWritesNeedEditorAndEditorAndAdminAreAllowed() throws Exception {
        Map<String, String> calls = Map.of(
                "drive_create_file", "{\"kind\":\"doc\",\"name\":\"Plan\"}",
                "drive_copy_file", "{\"file_id\":\"abc123\"}",
                "drive_move_file", "{\"file_id\":\"abc123\",\"folder_id\":\"root\"}");
        for (var c : calls.entrySet()) {
            String tool = c.getKey();
            assertThat(McpIdentityGate.required(tool)).as(tool).isEqualTo(Zer0Tokens.Role.EDITOR);

            JsonObject asViewer = call(token, identity("smalltech-in", "viewer"), tool, c.getValue());
            assertThat(isError(asViewer)).as(tool).isTrue();
            assertThat(text(asViewer)).as(tool)
                    .isEqualTo("You need the editor role for tools0 to do that. Ask a Zer0 admin.");

            // Editor and admin get past the identity check; Drive itself is not connected yet.
            for (String role : new String[] {"editor", "admin"}) {
                JsonObject allowed = call(token, identity("smalltech-in", role), tool, c.getValue());
                assertThat(text(allowed)).as(tool + " as " + role).isEqualTo(
                        "Google Drive is not connected in tools0. An admin can connect it on tools0's Sources page.");
            }
        }

        // With Drive connected a viewer is still refused, and the refusal never reaches Drive.
        driveConnection.connect(tenant.id(), "asha@example.com", "refresh-token-1");
        drive.reset();
        drive.put("abc123", "Plan v1", DriveText.GOOGLE_DOC, Instant.parse("2026-03-01T09:00:00Z"), "Plan");
        for (var c : calls.entrySet()) {
            JsonObject asViewer = call(token, identity("smalltech-in", "viewer"), c.getKey(), c.getValue());
            assertThat(isError(asViewer)).as(c.getKey()).isTrue();
            assertThat(text(asViewer)).as(c.getKey())
                    .isEqualTo("You need the editor role for tools0 to do that. Ask a Zer0 admin.");
        }
        assertThat(drive.writes).isEmpty();
        assertThat(drive.calls).isZero();

        // The same call as an editor does write, so the empty record above means something.
        JsonObject asEditor = call(token, identity("smalltech-in", "editor"), "drive_copy_file",
                calls.get("drive_copy_file"));
        assertThat(isError(asEditor)).as(asEditor.toString()).isFalse();
        assertThat(drive.writes).containsExactly("copy:abc123");
    }

    @Test
    void withoutTheHeaderEveryToolCallIsRefused() throws Exception {
        for (String tool : new String[] {"ask_docs", "search_docs", "read_document", "record_feedback",
                "submit_correction", "linear_create_issue", "drive_create_file"}) {
            JsonObject result = call(token, null, tool, SEARCH);
            assertThat(isError(result)).as(tool).isTrue();
            assertThat(text(result)).contains("no Zer0 identity").doesNotContain("Refund");
        }
        assertThat(isError(call(token, "  ", "search_docs", SEARCH))).isTrue();
    }

    @Test
    void theGateRefusesAMissingHeaderAndAcceptsAValidOne() {
        McpIdentityGate gate = new McpIdentityGate(new Zer0Properties(ZER0.issuer, FakeZer0.CLIENT_ID,
                FakeZer0.CLIENT_SECRET, "", "smalltech-in:smalltech"), zer0Tokens, tenants);

        McpIdentityGate.Decision missing = gate.check(tenant.id(), "search_docs", null);
        assertThat(missing.allowed()).isFalse();
        assertThat(missing.reason()).contains("no Zer0 identity");
        assertThat(gate.check(tenant.id(), "search_docs", "  ").allowed()).isFalse();
        assertThat(gate.check(tenant.id(), "search_docs", "garbage").allowed()).isFalse();

        McpIdentityGate.Decision ok = gate.check(tenant.id(), "search_docs", identity("smalltech-in", "viewer"));
        assertThat(ok.allowed()).isTrue();
        assertThat(ok.identity().sub()).isEqualTo("u_8f3a");
    }

    @Test
    void withoutZer0ConfiguredEveryToolCallIsRefused() {
        McpIdentityGate gate = new McpIdentityGate(new Zer0Properties("", "", "", "", ""), zer0Tokens, tenants);
        assertThat(gate.check(tenant.id(), "search_docs", null).allowed()).isFalse();
    }

    @Test
    void identityDoesNotChangeWhichDocumentsTheAudienceAllows() throws Exception {
        String admin = identity("smalltech-in", "admin");
        // An admin identity with no audience still gets shared knowledge only.
        String none = text(call(token, admin, "search_docs", "{\"query\":\"salary bands\"}"));
        assertThat(none).doesNotContain("Salary bands");
        String entitled = text(call(token, admin, "search_docs",
                "{\"query\":\"salary bands\",\"audience\":{\"members\":[{\"slack_user_id\":\"u1\"}]}}"));
        assertThat(entitled).contains("Salary bands");
    }

    @Test
    void toolsListStaysUnfiltered() throws Exception {
        var response = mvc.perform(post("/mcp").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + token).header("X-Zer0-Identity", identity("smalltech-in"))
                .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).andReturn().getResponse();
        assertThat(response.getContentAsString()).contains("ask_docs", "linear_create_issue", "drive_create_file",
                "drive_copy_file", "drive_move_file");
    }
}
