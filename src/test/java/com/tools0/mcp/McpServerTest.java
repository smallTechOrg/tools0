package com.tools0.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tools0.IntegrationTest;
import com.tools0.agent.LlmClient;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

@AutoConfigureMockMvc
@Import(McpServerTest.FakeModel.class)
class McpServerTest extends IntegrationTest {

    /** Every MCP tool call needs a Zer0 identity: these calls come from a smalltech admin, minted by the fake Zer0. */
    static final com.tools0.zer0.FakeZer0 ZER0 = com.tools0.zer0.FakeZer0.shared();

    @org.springframework.test.context.DynamicPropertySource
    static void zer0(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("tools0.zer0.issuer", () -> ZER0.issuer);
    }

    static String identity() {
        return ZER0.mint(ZER0.identityClaims("smalltech", "admin"));
    }

    /** A model that answers every question by citing the shared refund document. */
    @TestConfiguration
    static class FakeModel {
        static volatile long citedDocument;
        static final List<String> firstMessages = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Bean
        @Primary
        LlmClient fakeLlm() {
            return new LlmClient() {
                @Override
                public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                    return new LlmSession() {
                        @Override
                        public LlmTurn send(String userText) {
                            firstMessages.add(userText);
                            return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("c1", "submit_answer",
                                    Map.of("kind", "answer", "answer", "Monthly customers have 21 days [1].",
                                            "confidence", "high",
                                            "citations", List.of(Map.of("document_id", citedDocument,
                                                    "quote", "full refund within 21 days")),
                                            "follow_ups", List.of(), "suggested_people", List.of()))),
                                    100, 10, "tool_use");
                        }

                        @Override
                        public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                            return new LlmTurn(StopReason.END_TURN, "done", List.of(), 1, 1, "end_turn");
                        }
                    };
                }

                @Override
                public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                    throw new LlmException("unused", "unused", null);
                }

                @Override
                public Boolean ready() {
                    return true;
                }
            };
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    McpTokens tokens;

    String token;
    long shared;
    long restricted;

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM mcp_token").update();
        FakeModel.firstMessages.clear();
        token = tokens.create(tenant.id(), "Zer0", "test").secret();
        long source = jdbc.sql("INSERT INTO source (tenant_id, kind, name) VALUES (:t, 'GOOGLE_DRIVE', 'Drive') RETURNING id")
                .param("t", tenant.id()).query(Long.class).single();
        shared = doc(source, "d1", "Refund policy", "Customers on the monthly plan get a full refund within 21 days.", false);
        restricted = doc(source, "d2", "Salary bands", "Engineering salary bands for 2026 are confidential.", true);
        jdbc.sql("INSERT INTO document_principal (tenant_id, document_id, principal) VALUES (:t, :d, 'u1')")
                .param("t", tenant.id()).param("d", restricted).update();
        FakeModel.citedDocument = shared;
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

    private JsonObject rpc(String auth, String method, String params) throws Exception {
        var request = post("/mcp").contentType(MediaType.APPLICATION_JSON)
                .content("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"" + method + "\",\"params\":" + params + "}");
        if (auth != null) {
            request.header("Authorization", "Bearer " + auth);
        }
        request.header("X-Zer0-Identity", identity());
        String body = mvc.perform(request).andReturn().getResponse().getContentAsString();
        return JsonParser.parseString(body).getAsJsonObject();
    }

    private JsonObject call(String tool, String arguments) throws Exception {
        JsonObject response = rpc(token, "tools/call", "{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}");
        return response.getAsJsonObject("result");
    }

    @Test
    void rejectsMissingUnknownAndRevokedTokens() throws Exception {
        mvc.perform(post("/mcp").contentType(MediaType.APPLICATION_JSON).content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/mcp").header("Authorization", "Bearer d0-mcp-nope").contentType(MediaType.APPLICATION_JSON)
                .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}")).andExpect(status().isUnauthorized());
        long id = tokens.list(tenant.id()).get(0).id();
        tokens.revoke(tenant.id(), id);
        mvc.perform(post("/mcp").header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}")).andExpect(status().isUnauthorized());
        mvc.perform(get("/mcp")).andExpect(status().isMethodNotAllowed());
        assertThat(jdbc.sql("SELECT token_hash FROM mcp_token").query(String.class).single()).doesNotContain(token);
    }

    @Test
    void aTokenIssuedBeforeTheRenameStillWorks() throws Exception {
        String legacy = "d0-mcp-legacy-token-value";
        jdbc.sql("INSERT INTO mcp_token (tenant_id, name, token_hash, token_hint) VALUES (:t, 'old', :h, 'alue')")
                .param("t", tenant.id()).param("h", McpTokens.hash(legacy)).update();
        assertThat(tokens.tenantFor(legacy)).contains(tenant.id());
    }

    @Test
    void theConfiguredMcpTokenActsForTheConfiguredTenant() {
        McpTokens configured = new McpTokens(jdbc, tenants, "  zer0-calls-with-this  ", tenant.slug());
        assertThat(configured.tenantFor("zer0-calls-with-this")).contains(tenant.id());
        assertThat(configured.tenantFor("zer0-calls-with-thiS")).isEmpty();
        assertThat(configured.tenantFor("")).isEmpty();
        assertThat(configured.tenantFor(null)).isEmpty();
        // Database tokens keep working beside it.
        assertThat(configured.tenantFor(token)).contains(tenant.id());
        // Unset: only database tokens.
        assertThat(new McpTokens(jdbc, tenants, "", tenant.slug()).tenantFor("")).isEmpty();
        // A tenant that does not exist: refused, never created.
        assertThat(new McpTokens(jdbc, tenants, "x-token", "no-such-tenant").tenantFor("x-token")).isEmpty();
        assertThat(tenants.findBySlug("no-such-tenant")).isEmpty();
    }

    @Test
    void searchTakesLimitUpToFiftyAndSaysHowManyMatched() throws Exception {
        long source = jdbc.sql("INSERT INTO source (tenant_id, kind, name) VALUES (:t, 'GOOGLE_DRIVE', 'More') RETURNING id")
                .param("t", tenant.id()).query(Long.class).single();
        for (int i = 0; i < 60; i++) {
            doc(source, "w" + i, "Walrus note " + i, "The walrus count for week " + i + ".", false);
        }
        JsonObject defaults = call("search_docs", "{\"query\":\"walrus\"}").getAsJsonObject("structuredContent");
        assertThat(defaults.getAsJsonArray("hits")).hasSize(20);
        assertThat(defaults.get("total").getAsLong()).isEqualTo(60);
        assertThat(defaults.get("truncated").getAsBoolean()).isTrue();
        assertThat(defaults.getAsJsonArray("hits").get(0).getAsJsonObject().get("url").getAsString())
                .startsWith("https://docs.example/");

        JsonObject max = call("search_docs", "{\"query\":\"walrus\",\"limit\":500}").getAsJsonObject("structuredContent");
        assertThat(max.getAsJsonArray("hits")).hasSize(50);

        JsonObject all = call("search_docs", "{\"query\":\"refund\"}").getAsJsonObject("structuredContent");
        assertThat(all.get("total").getAsLong()).isEqualTo(1);
        assertThat(all.get("truncated").getAsBoolean()).isFalse();
    }

    @Test
    void initializesListsToolsAndAcceptsNotifications() throws Exception {
        JsonObject init = rpc(token, "initialize", "{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},"
                + "\"clientInfo\":{\"name\":\"zer0\",\"version\":\"0\"}}");
        assertThat(init.getAsJsonObject("result").get("protocolVersion").getAsString()).isEqualTo("2025-03-26");
        assertThat(init.getAsJsonObject("result").getAsJsonObject("capabilities").has("tools")).isTrue();
        assertThat(init.get("id").getAsInt()).isEqualTo(7);

        var tools = rpc(token, "tools/list", "{}").getAsJsonObject("result").getAsJsonArray("tools");
        assertThat(tools.asList().stream().map(t -> t.getAsJsonObject().get("name").getAsString()))
                .contains("ask_docs", "search_docs", "read_document", "record_feedback", "submit_correction",
                        "linear_create_issue", "trello_create_card");

        mvc.perform(post("/mcp").header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .content("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")).andExpect(status().isAccepted());
        assertThat(rpc(token, "no/such", "{}").getAsJsonObject("error").get("code").getAsInt()).isEqualTo(-32601);
    }

    @Test
    void restrictedDocumentsFollowTheAudienceTheCallerSends() throws Exception {
        String none = call("search_docs", "{\"query\":\"salary bands\"}").toString();
        assertThat(none).doesNotContain("Salary bands");

        String entitled = call("search_docs", "{\"query\":\"salary bands\",\"audience\":{\"members\":"
                + "[{\"slack_user_id\":\"U1\"}]}}").toString();
        assertThat(entitled).contains("Salary bands");

        String mixed = call("search_docs", "{\"query\":\"salary bands\",\"audience\":{\"members\":"
                + "[{\"slack_user_id\":\"U1\"},{\"slack_user_id\":\"U2\"}]}}").toString();
        assertThat(mixed).doesNotContain("Salary bands");

        JsonObject hidden = call("read_document", "{\"document_id\":" + restricted + "}");
        assertThat(hidden.get("isError").getAsBoolean()).isTrue();
        assertThat(hidden.toString()).doesNotContain("confidential");

        JsonObject read = call("read_document", "{\"document_id\":" + restricted
                + ",\"audience\":{\"members\":[{\"slack_user_id\":\"U1\"}]}}");
        assertThat(read.getAsJsonObject("structuredContent").get("text").getAsString()).contains("confidential");
    }

    @Test
    void askDocsAnswersLogsTheThreadAndTakesFeedbackAndCorrections() throws Exception {
        String args = "{\"question\":\"How long do monthly customers have for a refund?\",\"asker_slack_id\":\"U1\","
                + "\"conversation\":{\"channel_id\":\"C9\",\"thread_ts\":\"111.2\",\"is_dm\":false,\"channel_private\":false}}";
        JsonObject answer = call("ask_docs", args).getAsJsonObject("structuredContent");

        assertThat(answer.get("kind").getAsString()).isEqualTo("ANSWER");
        assertThat(answer.get("answer").getAsString()).contains("21 days");
        assertThat(answer.getAsJsonArray("citations").get(0).getAsJsonObject().get("title").getAsString())
                .isEqualTo("Refund policy");
        long interaction = answer.get("interaction_id").getAsLong();

        call("ask_docs", args.replace("How long", "And how long"));
        assertThat(jdbc.sql("SELECT count(*) FROM conversation WHERE channel_id = 'C9'").query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM interaction").query(Long.class).single()).isEqualTo(2);
        assertThat(FakeModel.firstMessages.get(1)).contains("How long do monthly customers have for a refund?");

        JsonObject fb = call("record_feedback", "{\"interaction_id\":" + interaction + ",\"slack_user_id\":\"U1\",\"rating\":\"down\"}");
        assertThat(fb.get("isError").getAsBoolean()).isFalse();
        JsonObject fix = call("submit_correction", "{\"interaction_id\":" + interaction
                + ",\"author_slack_id\":\"U1\",\"author_name\":\"Asha\",\"correction\":\"It is 30 days since November.\"}");
        assertThat(fix.getAsJsonObject("structuredContent").get("status").getAsString()).isEqualTo("pending");
        assertThat(jdbc.sql("SELECT correction_text FROM correction").query(String.class).single())
                .isEqualTo("It is 30 days since November.");

        JsonObject bad = call("record_feedback", "{\"interaction_id\":999999,\"slack_user_id\":\"U1\",\"rating\":\"up\"}");
        assertThat(bad.get("isError").getAsBoolean()).isTrue();
    }

    @Test
    void anAnswerFromALongUnchangedDocumentCarriesAnOutOfDateWarning() throws Exception {
        jdbc.sql("UPDATE document SET modified_at = now() - interval '800 days' WHERE id = :d").param("d", shared).update();

        JsonObject answer = call("ask_docs", "{\"question\":\"refund window?\"}").getAsJsonObject("structuredContent");

        assertThat(answer.get("stale_warning").getAsString()).contains("may be out of date");
        assertThat(answer.getAsJsonArray("citations").get(0).getAsJsonObject().get("stale").getAsBoolean()).isTrue();
    }

    @Test
    void theAgentsPageCreatesATokenShownOnceAndRevokesIt() throws Exception {
        MockHttpSession session = new MockHttpSession();
        String html = mvc.perform(get("/admin/agents").session(session)).andReturn().getResponse().getContentAsString();
        var m = java.util.regex.Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).isTrue();
        String csrf = m.group(1);

        var flash = mvc.perform(post("/admin/agents/create").session(session).param("_csrf", csrf).param("name", "Zer0 prod"))
                .andReturn().getFlashMap();
        String secret = String.valueOf(flash.get("secret"));
        assertThat(secret).startsWith(McpTokens.PREFIX);
        assertThat(tokens.tenantFor(secret)).contains(tenant.id());

        String once = mvc.perform(get("/admin/agents").session(session)).andReturn().getResponse().getContentAsString();
        assertThat(once).contains(secret).contains("Zer0 prod").contains("/mcp");
        String again = mvc.perform(get("/admin/agents").session(session)).andReturn().getResponse().getContentAsString();
        assertThat(again).contains("Zer0 prod").doesNotContain(secret);
    }
}
