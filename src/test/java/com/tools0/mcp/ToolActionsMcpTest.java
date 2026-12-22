package com.tools0.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tools0.IntegrationTest;
import com.tools0.source.linear.FakeLinearClient;
import com.tools0.source.linear.LinearConnection;
import com.tools0.source.trello.FakeTrelloClient;
import com.tools0.source.trello.TrelloAccess;
import com.tools0.web.admin.FakeToolClientsConfig;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** Linear and Trello over MCP: lookups are read-only, creates are announced as changing the tool. */
@AutoConfigureMockMvc
@Import(FakeToolClientsConfig.class)
@TestPropertySource(properties = "tools0.encryption-key=dG9vbHMwLXRlc3Qta2V5LTMyLWJ5dGVzLWxvbmchISE=")
class ToolActionsMcpTest extends IntegrationTest {

    /** Every MCP tool call needs a Zer0 identity: these calls come from a smalltech admin, minted by the fake Zer0. */
    static final com.tools0.zer0.FakeZer0 ZER0 = com.tools0.zer0.FakeZer0.shared();

    @org.springframework.test.context.DynamicPropertySource
    static void zer0(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("tools0.zer0.issuer", () -> ZER0.issuer);
        registry.add("tools0.zer0.client-id", () -> com.tools0.zer0.FakeZer0.CLIENT_ID);
        registry.add("tools0.zer0.client-secret", () -> com.tools0.zer0.FakeZer0.CLIENT_SECRET);
    }

    static String identity() {
        return ZER0.mint(ZER0.identityClaims("smalltech", "admin"));
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    McpTokens tokens;

    @Autowired
    FakeLinearClient linear;

    @Autowired
    FakeTrelloClient trello;

    @Autowired
    LinearConnection linearConnection;

    @Autowired
    TrelloAccess trelloAccess;

    String token;

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM mcp_token").update();
        linear.reset();
        trello.reset();
        ZER0.reset();
        trelloAccess.forgetAll();
        trello.acceptedKey = com.tools0.zer0.FakeZer0.TRELLO_KEY;
        trello.acceptedToken = com.tools0.zer0.FakeZer0.TRELLO_TOKEN;
        trello.content.put("b1", FakeTrelloClient.board("b1", "Roadmap", Instant.now(), List.of()));
        token = tokens.create(tenant.id(), "Zer0", "test").secret();
    }

    private JsonObject rpc(String method, String params) throws Exception {
        String body = mvc.perform(post("/mcp").header("Authorization", "Bearer " + token)
                        .header("X-Zer0-Identity", identity())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}"))
                .andReturn().getResponse().getContentAsString();
        return JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("result");
    }

    private JsonObject call(String tool, String args) throws Exception {
        return rpc("tools/call", "{\"name\":\"" + tool + "\",\"arguments\":" + args + "}");
    }

    @Test
    void everyToolSaysWhetherItChangesSomething() throws Exception {
        var tools = rpc("tools/list", "{}").getAsJsonArray("tools");
        java.util.Map<String, Boolean> readOnly = new java.util.HashMap<>();
        tools.forEach(t -> readOnly.put(t.getAsJsonObject().get("name").getAsString(),
                t.getAsJsonObject().getAsJsonObject("annotations").get("readOnlyHint").getAsBoolean()));

        assertThat(readOnly).containsEntry("ask_docs", true).containsEntry("search_docs", true)
                .containsEntry("read_document", true).containsEntry("linear_list_teams", true)
                .containsEntry("linear_list_projects", true).containsEntry("linear_list_issues", true)
                .containsEntry("github_pr_files", true).containsEntry("github_compare", true)
                .containsEntry("trello_list_boards", true).containsEntry("linear_create_issue", false)
                .containsEntry("trello_create_card", false).containsEntry("record_feedback", false)
                .containsEntry("drive_create_file", false).containsEntry("drive_copy_file", false)
                .containsEntry("drive_move_file", false);

        // Changing tools are not destructive: none of them edits, deletes or trashes anything.
        tools.forEach(t -> {
            JsonObject annotations = t.getAsJsonObject().getAsJsonObject("annotations");
            if (!annotations.get("readOnlyHint").getAsBoolean()) {
                assertThat(annotations.get("destructiveHint").getAsBoolean())
                        .as(t.getAsJsonObject().get("name").getAsString()).isFalse();
            }
        });
    }

    @Test
    void notConnectedToolsSaySoPlainly() throws Exception {
        JsonObject result = call("linear_create_issue", "{\"team\":\"ENG\",\"title\":\"x\"}");
        assertThat(result.get("isError").getAsBoolean()).isTrue();
        assertThat(result.toString()).contains("Linear is not connected");
        assertThat(linear.creates).isEmpty();
    }

    @Test
    void createsALinearIssueInTheTeamNamedByKeyOrName() throws Exception {
        linearConnection.connect(tenant.id(), "Acme", FakeLinearClient.GOOD_KEY);

        assertThat(call("linear_list_teams", "{}").toString()).contains("ENG").contains("Operations");
        JsonObject made = call("linear_create_issue",
                "{\"team\":\"engineering\",\"title\":\"Fix login\",\"description\":\"Steps...\",\"priority\":\"high\"}")
                .getAsJsonObject("structuredContent");

        assertThat(made.get("identifier").getAsString()).isEqualTo("ENG-99");
        assertThat(made.get("url").getAsString()).startsWith("https://linear.app/");
        assertThat(linear.creates).hasSize(1);
        assertThat(linear.creates.get(0).teamId()).isEqualTo("team-eng");
        assertThat(linear.creates.get(0).priority()).isEqualTo(2);

        JsonObject unknown = call("linear_create_issue", "{\"team\":\"Marketing\",\"title\":\"x\"}");
        assertThat(unknown.get("isError").getAsBoolean()).isTrue();
        assertThat(unknown.toString()).contains("linear_list_teams");
    }

    @Test
    void createsAnIssueInAProjectAssignedToTheAsker() throws Exception {
        linearConnection.connect(tenant.id(), "Acme", FakeLinearClient.GOOD_KEY);
        linear.projects.add(FakeLinearClient.project("p-zer0", "Zer0", Instant.now()));
        linear.userIds.put("ina@smalltech.in", "u-ina");

        assertThat(call("linear_list_projects", "{\"team\":\"ENG\"}").toString()).contains("p-zer0");
        JsonObject made = call("linear_create_issue",
                "{\"team\":\"ENG\",\"title\":\"Fix login\",\"project\":\"zer0\",\"assignee\":\"me\"}")
                .getAsJsonObject("structuredContent");

        assertThat(made.get("project").getAsString()).isEqualTo("Zer0");
        assertThat(made.get("assignee").getAsString()).isEqualTo("ina@smalltech.in");
        assertThat(linear.creates.get(0).projectId()).isEqualTo("p-zer0");
        assertThat(linear.creates.get(0).assigneeId()).isEqualTo("u-ina");

        JsonObject noProject = call("linear_create_issue",
                "{\"team\":\"ENG\",\"title\":\"x\",\"project\":\"Marketing\"}");
        assertThat(noProject.get("isError").getAsBoolean()).isTrue();
        assertThat(noProject.toString()).contains("linear_list_projects");
        assertThat(linear.creates).hasSize(1);
    }

    @Test
    void listsTheIssuesAssignedToTheAsker() throws Exception {
        linearConnection.connect(tenant.id(), "Acme", FakeLinearClient.GOOD_KEY);
        linear.issueInfos.put("ENG-1", new com.tools0.source.linear.LinearClient.IssueInfo("i1", "ENG-1", "Mine",
                "https://linear.app/x/ENG-1", "In Progress", "started", "ina@smalltech.in", Instant.now(), null,
                "team-eng", "Zer0", 2));
        linear.issueInfos.put("ENG-2", new com.tools0.source.linear.LinearClient.IssueInfo("i2", "ENG-2", "Theirs",
                "https://linear.app/x/ENG-2", "Todo", "unstarted", "bo@smalltech.in", Instant.now(), null,
                "team-eng"));

        JsonObject mine = call("linear_list_issues", "{\"assignee\":\"me\"}").getAsJsonObject("structuredContent");
        assertThat(mine.get("count").getAsInt()).isEqualTo(1);
        assertThat(mine.toString()).contains("ENG-1").contains("Zer0").doesNotContain("ENG-2");
        assertThat(linear.listFilters.get(0).open()).isTrue();
        assertThat(linear.listFilters.get(0).assigneeEmail()).isEqualTo("ina@smalltech.in");

        call("linear_list_issues", "{\"state\":\"all\",\"updated_since\":\"2026-12-01\"}");
        assertThat(linear.listFilters.get(1).open()).isNull();
        assertThat(linear.listFilters.get(1).updatedSince()).isEqualTo(Instant.parse("2026-12-01T00:00:00Z"));

        JsonObject bad = call("linear_list_issues", "{\"assignee\":\"somebody\"}");
        assertThat(bad.get("isError").getAsBoolean()).isTrue();
        assertThat(bad.toString()).contains("\\\"me\\\" or an email");
    }

    @Test
    void createsATrelloCardOnTheNamedBoardAndListWithTrelloBorrowedFromZer0() throws Exception {
        assertThat(call("trello_list_boards", "{}").toString()).contains("Roadmap").contains("To do");
        JsonObject made = call("trello_create_card", "{\"board\":\"roadmap\",\"list\":\"Doing\",\"title\":\"Launch\"}")
                .getAsJsonObject("structuredContent");

        assertThat(made.get("url").getAsString()).isEqualTo("https://trello.com/c/NewCard");
        assertThat(trello.creates.get(0).listId()).isEqualTo("l-doing");

        assertThat(trello.creates.get(0).key()).isEqualTo(com.tools0.zer0.FakeZer0.TRELLO_KEY);
        // Listing reads; creating writes.
        assertThat(ZER0.trelloForms).extracting(f -> f.get("scope")).containsExactly("trello:read", "trello:write");

        JsonObject badList = call("trello_create_card", "{\"board\":\"Roadmap\",\"list\":\"Done\",\"title\":\"x\"}");
        assertThat(badList.get("isError").getAsBoolean()).isTrue();
    }

    @Test
    void zer0RefusingTrelloIsTheToolErrorAndNoCardIsMade() throws Exception {
        ZER0.trelloRefusal = "tools0 may not write to Trello: enable trello:write on the tools0 → trello link.";

        JsonObject refused = call("trello_create_card", "{\"board\":\"Roadmap\",\"list\":\"Doing\",\"title\":\"x\"}");

        assertThat(refused.get("isError").getAsBoolean()).isTrue();
        assertThat(refused.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString())
                .isEqualTo(ZER0.trelloRefusal);
        assertThat(trello.creates).isEmpty();
    }
}
