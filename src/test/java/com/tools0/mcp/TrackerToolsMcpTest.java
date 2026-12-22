package com.tools0.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tools0.IntegrationTest;
import com.tools0.source.linear.FakeLinearClient;
import com.tools0.source.linear.LinearClient;
import com.tools0.source.linear.LinearConnection;
import com.tools0.source.trello.FakeTrelloClient;
import com.tools0.source.trello.TrelloClient;
import com.tools0.source.trello.TrelloAccess;
import com.tools0.web.admin.FakeToolClientsConfig;
import com.tools0.zer0.FakeZer0;
import java.time.Instant;
import java.util.List;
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

/**
 * SMA-191: read, update and comment on existing Linear issues and Trello cards over MCP. SMA-219: Trello is borrowed
 * from Zer0 with the caller's identity, trello:read for reads and trello:write for writes.
 */
@AutoConfigureMockMvc
@Import(FakeToolClientsConfig.class)
@TestPropertySource(properties = "tools0.encryption-key=dG9vbHMwLXRlc3Qta2V5LTMyLWJ5dGVzLWxvbmchISE=")
class TrackerToolsMcpTest extends IntegrationTest {

    static final FakeZer0 ZER0 = FakeZer0.shared();

    @DynamicPropertySource
    static void zer0(DynamicPropertyRegistry registry) {
        registry.add("tools0.zer0.issuer", () -> ZER0.issuer);
        registry.add("tools0.zer0.client-id", () -> FakeZer0.CLIENT_ID);
        registry.add("tools0.zer0.client-secret", () -> FakeZer0.CLIENT_SECRET);
    }

    @Autowired MockMvc mvc;
    @Autowired McpTokens tokens;
    @Autowired FakeLinearClient linear;
    @Autowired FakeTrelloClient trello;
    @Autowired LinearConnection linearConnection;
    @Autowired TrelloAccess trelloAccess;

    String token;
    String role;

    static final LinearClient.IssueInfo ENG_12 = new LinearClient.IssueInfo("i-12", "ENG-12", "Login bug",
            "https://linear.app/acme/issue/ENG-12/login-bug", "Todo", "unstarted", "priya@example.com",
            Instant.parse("2026-12-01T10:00:00Z"), "2026-12-20", "team-eng");

    static final TrelloClient.Member PRIYA = new TrelloClient.Member("m1", "Priya Nair", "priya", "priya@example.com");
    static final TrelloClient.Member MARCO = new TrelloClient.Member("m2", "Marco Diaz", "marco", null);

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM mcp_token").update();
        linear.reset();
        trello.reset();
        ZER0.reset();
        trelloAccess.forgetAll();
        // Trello accepts only what Zer0 lends.
        trello.acceptedKey = FakeZer0.TRELLO_KEY;
        trello.acceptedToken = FakeZer0.TRELLO_TOKEN;
        role = "editor";
        token = tokens.create(tenant.id(), "Zer0", "test").secret();

        linear.issueInfos.put("ENG-12", ENG_12);
        linear.statesByTeam.put("team-eng", List.of(new LinearClient.WorkflowState("s-todo", "Todo", "unstarted"),
                new LinearClient.WorkflowState("s-done", "Done", "completed")));
        linear.userIds.put("marco@example.com", "u-marco");
        linear.labelsByTeam.put("team-eng", List.of(new LinearClient.Label("l-bug", "Bug"),
                new LinearClient.Label("l-mobile", "Mobile")));

        TrelloClient.CardInfo card = new TrelloClient.CardInfo("c1", "Call Acme", "https://trello.com/c/AbC123", "b1",
                "l-todo", "To do", false, Instant.parse("2026-12-20T12:00:00Z"), false,
                Instant.parse("2026-12-02T09:00:00Z"), List.of(PRIYA, MARCO), List.of("lab-old"));
        trello.cardInfos.put("AbC123", card);
        trello.cardInfos.put("c1", card);
        trello.content.put("b1", FakeTrelloClient.board("b1", "Sales", Instant.now(), List.of()));
        trello.membersByBoard.put("b1", List.of(PRIYA, MARCO,
                new TrelloClient.Member("m3", "Sam Lee", "sam", null)));
        trello.labelsByBoard.put("b1", List.of(new TrelloClient.Label("lab-old", "Old", "blue"),
                new TrelloClient.Label("lab-hot", "Hot", "red")));
        trello.searchResults.put("sam@example.com", List.of(new TrelloClient.Member("m3", "Sam Lee", "sam", null)));
    }

    private void connectBoth() {
        linearConnection.connect(tenant.id(), "Acme", FakeLinearClient.GOOD_KEY);
    }

    private List<String> trelloScopes() {
        return ZER0.trelloForms.stream().map(f -> f.get("scope")).toList();
    }

    private JsonObject rpc(String method, String params) throws Exception {
        String body = mvc.perform(post("/mcp").header("Authorization", "Bearer " + token)
                        .header("X-Zer0-Identity", ZER0.mint(ZER0.identityClaims("smalltech", role)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}"))
                .andReturn().getResponse().getContentAsString();
        return JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("result");
    }

    private JsonObject call(String tool, String args) throws Exception {
        return rpc("tools/call", "{\"name\":\"" + tool + "\",\"arguments\":" + args + "}");
    }

    private JsonObject ok(String tool, String args) throws Exception {
        JsonObject result = call(tool, args);
        assertThat(result.get("isError").getAsBoolean()).as(result.toString()).isFalse();
        return result.getAsJsonObject("structuredContent");
    }

    private String error(String tool, String args) throws Exception {
        JsonObject result = call(tool, args);
        assertThat(result.get("isError").getAsBoolean()).as(result.toString()).isTrue();
        return result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
    }

    @Test
    void readsAreReadOnlyLinearWritesNeedEditorAndZer0DecidesTrelloWrites() throws Exception {
        java.util.Map<String, Boolean> readOnly = new java.util.HashMap<>();
        rpc("tools/list", "{}").getAsJsonArray("tools").forEach(t -> readOnly.put(
                t.getAsJsonObject().get("name").getAsString(),
                t.getAsJsonObject().getAsJsonObject("annotations").get("readOnlyHint").getAsBoolean()));
        assertThat(readOnly).containsEntry("linear_get_issue", true).containsEntry("trello_get_card", true)
                .containsEntry("linear_update_issue", false).containsEntry("linear_comment", false)
                .containsEntry("trello_update_card", false).containsEntry("trello_comment", false);

        connectBoth();
        role = "viewer";
        ok("linear_get_issue", "{\"issue\":\"ENG-12\"}");
        ok("trello_get_card", "{\"card\":\"AbC123\"}");
        for (String write : List.of("linear_update_issue\",\"arguments\":{\"issue\":\"ENG-12\",\"priority\":1}",
                "linear_comment\",\"arguments\":{\"issue\":\"ENG-12\",\"body\":\"x\"}")) {
            JsonObject result = rpc("tools/call", "{\"name\":\"" + write + "}");
            assertThat(result.get("isError").getAsBoolean()).isTrue();
            assertThat(result.toString()).contains("editor role");
        }
        // Trello writes (SMA-219): tools0 asks Zer0 for trello:write and Zer0, not tools0, refuses a viewer.
        ZER0.trelloForms.clear();
        ZER0.trelloRefusal = "Only editors may write to Trello through tools0.";
        try {
            assertThat(error("trello_update_card", "{\"card\":\"c1\",\"list\":\"Doing\"}"))
                    .isEqualTo("Only editors may write to Trello through tools0.");
            assertThat(error("trello_comment", "{\"card\":\"c1\",\"text\":\"x\"}"))
                    .isEqualTo("Only editors may write to Trello through tools0.");
        } finally {
            ZER0.trelloRefusal = null;
        }
        assertThat(trelloScopes()).containsOnly("trello:write").isNotEmpty();
        assertThat(linear.updates).isEmpty();
        assertThat(linear.comments).isEmpty();
        assertThat(trello.writes).isEmpty();
    }

    @Test
    void getsALinearIssueByIdentifierOrLink() throws Exception {
        connectBoth();

        JsonObject issue = ok("linear_get_issue", "{\"issue\":\"https://linear.app/acme/issue/eng-12/login-bug\"}");

        assertThat(issue.get("identifier").getAsString()).isEqualTo("ENG-12");
        assertThat(issue.get("title").getAsString()).isEqualTo("Login bug");
        assertThat(issue.get("url").getAsString()).isEqualTo("https://linear.app/acme/issue/ENG-12/login-bug");
        assertThat(issue.get("state").getAsString()).isEqualTo("Todo");
        assertThat(issue.get("state_type").getAsString()).isEqualTo("unstarted");
        assertThat(issue.get("assignee_email").getAsString()).isEqualTo("priya@example.com");
        assertThat(issue.get("updated_at").getAsString()).isEqualTo("2026-12-01T10:00:00Z");
        assertThat(issue.get("due_date").getAsString()).isEqualTo("2026-12-20");

        JsonObject missing = call("linear_get_issue", "{\"issue\":\"ENG-404\"}");
        assertThat(missing.get("isError").getAsBoolean()).isTrue();
        assertThat(missing.getAsJsonObject("structuredContent").get("error").getAsString()).isEqualTo("not_found");
    }

    @Test
    void updatesALinearIssuesStateAssigneePriorityLabelsAndDueDate() throws Exception {
        connectBoth();

        JsonObject updated = ok("linear_update_issue", "{\"issue\":\"ENG-12\",\"state\":\"done\","
                + "\"assignee_email\":\"Marco@example.com\",\"priority\":0,\"labels_add\":[\"bug\",\"Mobile\"],"
                + "\"due_date\":\"2026-12-24\"}");

        assertThat(updated.get("identifier").getAsString()).isEqualTo("ENG-12");
        assertThat(updated.get("url").getAsString()).isEqualTo(ENG_12.url());
        assertThat(updated.get("title").getAsString()).isEqualTo("Login bug");
        assertThat(linear.updates).hasSize(1);
        FakeLinearClient.UpdateCall u = linear.updates.get(0);
        assertThat(u.issueId()).isEqualTo("i-12");
        assertThat(u.change()).isEqualTo(new LinearClient.IssueChange("s-done", "u-marco", 0,
                List.of("l-bug", "l-mobile"), "2026-12-24"));
    }

    @Test
    void aLinearUpdateWithABadNameChangesNothing() throws Exception {
        connectBoth();

        assertThat(error("linear_update_issue", "{\"issue\":\"ENG-12\",\"state\":\"Shipped\",\"priority\":1}"))
                .contains("no state 'Shipped'").contains("Todo, Done");
        assertThat(error("linear_update_issue", "{\"issue\":\"ENG-12\",\"labels_add\":[\"Nope\"]}"))
                .contains("no label 'Nope'");
        assertThat(error("linear_update_issue", "{\"issue\":\"ENG-12\",\"assignee_email\":\"who@example.com\"}"))
                .contains("No Linear member has the email who@example.com");
        assertThat(error("linear_update_issue", "{\"issue\":\"ENG-12\",\"priority\":7}")).contains("priority must be");
        assertThat(error("linear_update_issue", "{\"issue\":\"ENG-12\",\"due_date\":\"next week\"}"))
                .contains("YYYY-MM-DD");
        assertThat(error("linear_update_issue", "{\"issue\":\"ENG-12\"}")).contains("Nothing to change");
        assertThat(error("linear_update_issue", "{\"issue\":\"not an issue\",\"priority\":1}"))
                .contains("identifier like ENG-12");
        assertThat(linear.updates).isEmpty();
    }

    @Test
    void commentsOnALinearIssue() throws Exception {
        connectBoth();

        JsonObject made = ok("linear_comment", "{\"issue\":\"eng-12\",\"body\":\"Fixed in **v2**\"}");

        assertThat(made.get("identifier").getAsString()).isEqualTo("ENG-12");
        assertThat(made.get("url").getAsString()).isEqualTo("https://linear.app/acme/issue/ENG-12#comment-1");
        assertThat(linear.comments).containsExactly(
                new FakeLinearClient.CommentCall(FakeLinearClient.GOOD_KEY, "i-12", "Fixed in **v2**"));
    }

    @Test
    void getsATrelloCardByLink() throws Exception {
        connectBoth();

        JsonObject card = ok("trello_get_card", "{\"card\":\"https://trello.com/c/AbC123/42-call-acme\"}");

        assertThat(card.get("title").getAsString()).isEqualTo("Call Acme");
        assertThat(card.get("url").getAsString()).isEqualTo("https://trello.com/c/AbC123");
        assertThat(card.get("list").getAsString()).isEqualTo("To do");
        assertThat(card.get("closed").getAsBoolean()).isFalse();
        assertThat(card.get("due").getAsString()).isEqualTo("2026-12-20T12:00:00Z");
        assertThat(card.get("due_complete").getAsBoolean()).isFalse();
        // Trello shows Marco's email to nobody: only Priya's is listed; names list both.
        assertThat(card.getAsJsonArray("member_emails").toString()).isEqualTo("[\"priya@example.com\"]");
        assertThat(card.getAsJsonArray("members").toString()).isEqualTo("[\"Priya Nair\",\"Marco Diaz\"]");
        assertThat(card.get("last_activity").getAsString()).isEqualTo("2026-12-02T09:00:00Z");

        JsonObject missing = call("trello_get_card", "{\"card\":\"Gone99\"}");
        assertThat(missing.getAsJsonObject("structuredContent").get("error").getAsString()).isEqualTo("not_found");
    }

    @Test
    void updatesATrelloCardsListDueMembersAndLabels() throws Exception {
        connectBoth();

        JsonObject updated = ok("trello_update_card", "{\"card\":\"https://trello.com/c/AbC123\",\"list\":\"doing\","
                + "\"due\":\"2026-12-24\",\"members_add\":[\"priya@example.com\",\"sam@example.com\"],"
                + "\"labels_add\":[\"hot\",\"Old\"]}");

        assertThat(updated.get("title").getAsString()).isEqualTo("Call Acme");
        assertThat(updated.get("url").getAsString()).isEqualTo("https://trello.com/c/AbC123");
        // Priya and the Old label are already on the card: not added again.
        assertThat(trello.writes).containsExactly("update:c1:l-doing:2026-12-24T12:00:00Z", "member:c1:m3",
                "label:c1:lab-hot");
    }

    @Test
    void aTrelloUpdateWithANameThatMatchesNothingChangesNothing() throws Exception {
        connectBoth();

        assertThat(error("trello_update_card", "{\"card\":\"c1\",\"list\":\"Done\",\"due\":\"2026-12-24\"}"))
                .contains("no list 'Done'").contains("To do, Doing");
        assertThat(error("trello_update_card", "{\"card\":\"c1\",\"members_add\":[\"nobody@example.com\"]}"))
                .contains("No member of the card's board has the email nobody@example.com");
        assertThat(error("trello_update_card", "{\"card\":\"c1\",\"labels_add\":[\"Cold\"]}"))
                .contains("no label 'Cold'");
        assertThat(error("trello_update_card", "{\"card\":\"c1\",\"due\":\"soon\"}")).contains("ISO 8601");
        assertThat(error("trello_update_card", "{\"card\":\"c1\",\"members_add\":[\"priya\"]}"))
                .contains("must be email addresses");
        assertThat(error("trello_update_card", "{\"card\":\"c1\"}")).contains("Nothing to change");
        assertThat(trello.writes).isEmpty();
    }

    @Test
    void commentsOnATrelloCard() throws Exception {
        connectBoth();

        JsonObject made = ok("trello_comment", "{\"card\":\"AbC123\",\"text\":\"Called, follow up Friday\"}");

        assertThat(made.get("title").getAsString()).isEqualTo("Call Acme");
        assertThat(made.get("url").getAsString()).isEqualTo("https://trello.com/c/AbC123");
        assertThat(trello.writes).containsExactly("comment:c1:Called, follow up Friday");
    }

    @Test
    void notConnectedAndUndeclaredArgumentsAreRefusedPlainly() throws Exception {
        assertThat(error("linear_get_issue", "{\"issue\":\"ENG-12\"}")).contains("Linear is not connected");

        connectBoth();
        assertThat(error("linear_update_issue", "{\"issue\":\"ENG-12\",\"status\":\"Done\"}"))
                .contains("does not take status");
        assertThat(error("trello_update_card", "{\"card\":\"c1\",\"members\":[\"a@b.co\"]}"))
                .contains("does not take members");
        ok("linear_get_issue", "{\"issue\":\"ENG-12\",\"asker_slack_id\":\"U1\"}");
        assertThat(linear.updates).isEmpty();
        assertThat(trello.writes).isEmpty();
    }

    @Test
    void trelloReadsBorrowReadAndWritesBorrowWriteFromZer0WithTheCallersIdentity() throws Exception {
        ok("trello_get_card", "{\"card\":\"AbC123\"}");
        ok("trello_comment", "{\"card\":\"c1\",\"text\":\"hi\"}");
        ok("trello_update_card", "{\"card\":\"c1\",\"list\":\"Doing\"}");

        // One loan per scope: the second write reuses the cached trello:write loan.
        assertThat(trelloScopes()).containsExactly("trello:read", "trello:write");
        assertThat(ZER0.trelloForms).allSatisfy(form -> assertThat(form)
                .containsEntry("audience", "trello")
                .containsEntry("subject_token_type", "urn:ietf:params:oauth:token-type:jwt")
                .hasEntrySatisfying("subject_token", jwt -> assertThat(jwt).contains(".")));
        assertThat(jdbc.sql("SELECT count(*) FROM source_credential").query(Long.class).single()).isZero();
    }

    @Test
    void zer0sRefusalIsTheToolErrorAndNothingIsWritten() throws Exception {
        ZER0.trelloRefusal = "Trello no longer accepts Zer0's connection (invalid key). Ask a Zer0 admin to "
                + "reconnect it at https://zer0.example/admin/t/smalltech/connections.";

        assertThat(error("trello_comment", "{\"card\":\"c1\",\"text\":\"x\"}")).isEqualTo(ZER0.trelloRefusal);
        assertThat(error("trello_get_card", "{\"card\":\"c1\"}")).isEqualTo(ZER0.trelloRefusal);
        assertThat(trello.writes).isEmpty();
    }

    @Test
    void aTrello401SaysToReconnectInZer0AndTheNextCallBorrowsAgain() throws Exception {
        ok("trello_get_card", "{\"card\":\"c1\"}");
        trello.acceptedKey = "rotated-in-zer0";

        assertThat(error("trello_get_card", "{\"card\":\"c1\"}"))
                .isEqualTo("Trello refused Zer0's connection. Ask a Zer0 admin to reconnect Trello in Zer0.");
        trello.acceptedKey = FakeZer0.TRELLO_KEY;
        ok("trello_get_card", "{\"card\":\"c1\"}");

        assertThat(trelloScopes()).containsExactly("trello:read", "trello:read");
    }

    @Test
    void trelloDueDatesKeepTheDayEverywhere() {
        assertThat(TrackerTools.due("2026-12-24")).isEqualTo("2026-12-24T12:00:00Z");
        assertThat(TrackerTools.due("2026-12-24T09:30:00+05:30")).isEqualTo("2026-12-24T04:00:00Z");
        assertThat(TrackerTools.due("2026-12-24T09:30:00Z")).isEqualTo("2026-12-24T09:30:00Z");
    }
}
