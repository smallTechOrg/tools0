package com.tools0.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tools0.zer0.FakeZer0;
import com.tools0.zer0.Zer0Issuer;
import com.tools0.zer0.Zer0Properties;
import com.tools0.zer0.Zer0Tokens;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * SMA-202: tools0's GitHub tools borrow a token from Zer0 per call (read or write scope), stay inside the connected
 * organisation, sign what they post, and pass Zer0's refusals on in plain words.
 */
class GitHubToolsTest {

    HttpServer github;
    final List<String> calls = new CopyOnWriteArrayList<>();
    final List<String> posted = new CopyOnWriteArrayList<>();
    final List<String> scopes = new CopyOnWriteArrayList<>();
    String refusal;
    GitHubTools tools;
    final Zer0Tokens.Identity ana = new Zer0Tokens.Identity("u1", "ana@smalltech.in", "Ana", "smalltech",
            List.of("editor"), "U1", "identity-jwt");

    @BeforeEach
    void start() throws IOException {
        github = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        github.createContext("/", this::handle);
        github.start();
        GitHubTools.Borrower borrower = (jwt, scope) -> {
            assertThat(jwt).isEqualTo("identity-jwt");
            if (refusal != null) {
                throw new Zer0Issuer.Refused(refusal);
            }
            scopes.add(scope);
            return new Zer0Issuer.GitHubToken("ghs_" + scope.replace(':', '_'), Instant.now().plusSeconds(3600),
                    "smallTechOrg");
        };
        tools = new GitHubTools(borrower, "http://127.0.0.1:" + github.getAddress().getPort(),
                HttpClient.newHttpClient());
    }

    @AfterEach
    void stop() {
        github.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getRawPath();
        String query = ex.getRequestURI().getRawQuery();
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        calls.add(ex.getRequestMethod() + " " + path + (query == null ? "" : "?" + URLDecoder.decode(query,
                StandardCharsets.UTF_8)) + " " + auth);
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String reply;
        int status = 200;
        if (path.equals("/search/issues")) {
            reply = """
                    {"total_count": 3, "items": [
                      {"title": "Fix login", "html_url": "https://github.com/smallTechOrg/zer0/pull/36",
                       "repository_url": "https://api.github.com/repos/smallTechOrg/zer0", "number": 36,
                       "pull_request": {}, "state": "open", "draft": false, "user": {"login": "sai"},
                       "updated_at": "2026-12-11T10:00:00Z", "labels": [{"name": "bug"}]}]}""";
        } else if (path.equals("/repos/smallTechOrg/zer0/issues/36") && "GET".equals(ex.getRequestMethod())) {
            reply = """
                    {"title": "Fix login", "html_url": "https://github.com/smallTechOrg/zer0/pull/36", "number": 36,
                     "pull_request": {}, "state": "open", "user": {"login": "sai"}, "assignees": [], "labels": [],
                     "comments": 2, "updated_at": "2026-12-11T10:00:00Z", "body": "Fixes the login."}""";
        } else if (path.equals("/repos/smallTechOrg/zer0/pulls/36")) {
            reply = """
                    {"draft": false, "merged": false, "base": {"ref": "main"}, "head": {"ref": "fix", "sha": "abc"},
                     "changed_files": 1, "additions": 8, "deletions": 1,
                     "requested_reviewers": [{"login": "ana"}]}""";
        } else if (path.equals("/repos/smallTechOrg/zer0/pulls/36/reviews")) {
            reply = """
                    [{"user": {"login": "bo"}, "state": "COMMENTED"}, {"user": {"login": "bo"}, "state": "APPROVED"}]""";
        } else if (path.equals("/repos/smallTechOrg/zer0/commits/abc/check-runs")) {
            reply = """
                    {"check_runs": [{"status": "completed", "conclusion": "success"},
                                    {"status": "completed", "conclusion": "success"},
                                    {"status": "in_progress"}]}""";
        } else if (path.equals("/repos/smallTechOrg/zer0/contents/README.md")) {
            reply = "{\"type\": \"file\", \"content\": \""
                    + Base64.getEncoder().encodeToString("# Zer0\nHello".getBytes(StandardCharsets.UTF_8)) + "\"}";
        } else if (path.equals("/repos/smallTechOrg/zer0/issues/36/comments")) {
            posted.add(body);
            status = 201;
            reply = "{\"html_url\": \"https://github.com/smallTechOrg/zer0/pull/36#issuecomment-1\"}";
        } else if (path.equals("/repos/smallTechOrg/zer0/issues") && "POST".equals(ex.getRequestMethod())) {
            posted.add(body);
            status = 201;
            reply = "{\"html_url\": \"https://github.com/smallTechOrg/zer0/issues/37\", \"number\": 37, "
                    + "\"title\": \"Flaky test\"}";
        } else {
            status = 404;
            reply = "{\"message\": \"Not Found\"}";
        }
        byte[] b = reply.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    static JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    DocsTools.Outcome call(String name, String json) {
        return tools.call(1L, name, args(json), ana);
    }

    @Test
    void searchStaysInTheOrganisationWithAReadToken() {
        DocsTools.Outcome o = call("github_search", "{\"query\": \"login\", \"kind\": \"pr\", \"state\": \"open\"}");
        assertThat(o.error()).isNull();
        assertThat(calls.get(0)).contains("q=login is:pr state:open org:smallTechOrg").endsWith("Bearer ghs_github_read");
        assertThat(scopes).containsExactly("github:read");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) o.result().get("items");
        assertThat(items.get(0)).containsEntry("repo", "smallTechOrg/zer0").containsEntry("kind", "pr")
                .containsEntry("labels", List.of("bug"));
        assertThat(o.result()).containsEntry("truncated", true);
    }

    @Test
    void listPrsBuildsPendingReviewQueries() {
        call("github_list_prs", "{\"repo\": \"zer0\", \"review_requested\": \"@ana\"}");
        assertThat(calls.get(0)).contains("q=is:pr is:open review-requested:ana repo:smallTechOrg/zer0");
        assertThat(call("github_list_prs", "{\"author\": \"bad login!\"}").error()).contains("GitHub login");
        assertThat(call("github_list_prs", "{\"repo\": \"otherorg/x\"}").error())
                .contains("only works with GitHub repositories of smallTechOrg");
    }

    @Test
    void getOpensAPullRequestWithReviewsAndChecks() {
        DocsTools.Outcome o = call("github_get", "{\"url\": \"https://github.com/smallTechOrg/zer0/pull/36\"}");
        assertThat(o.error()).isNull();
        assertThat(o.result()).containsEntry("kind", "pr").containsEntry("base", "main")
                .containsEntry("review_requested", List.of("ana")).containsEntry("reviews", Map.of("bo", "approved"))
                .containsEntry("checks", Map.of("success", 2, "in_progress", 1)).containsEntry("text", "Fixes the login.");
    }

    @Test
    void getReadsAFileAndRefusesOtherOrganisations() {
        DocsTools.Outcome o = call("github_get",
                "{\"url\": \"https://github.com/smallTechOrg/zer0/blob/main/README.md\"}");
        assertThat(o.result()).containsEntry("content", "# Zer0\nHello").containsEntry("truncated", false);
        assertThat(calls.get(0)).contains("/contents/README.md?ref=main");
        assertThat(call("github_get", "{\"url\": \"https://github.com/someoneelse/x/pull/1\"}").error())
                .contains("only works with GitHub repositories of smallTechOrg");
        assertThat(call("github_get", "{\"url\": \"https://example.com/x\"}").error()).contains("GitHub pull request");
        DocsTools.Outcome missing = call("github_get", "{\"url\": \"https://github.com/smallTechOrg/zer0/issues/999\"}");
        assertThat(missing.code()).isEqualTo("not_found");
    }

    @Test
    void writesUseAWriteTokenAndNameWhoAsked() {
        DocsTools.Outcome c = call("github_comment",
                "{\"url\": \"https://github.com/smallTechOrg/zer0/pull/36\", \"body\": \"LGTM\"}");
        assertThat(c.error()).isNull();
        assertThat(c.result()).containsEntry("commented", true);
        assertThat(posted.get(0)).contains("LGTM").contains("Posted by Zer0 for Ana");
        assertThat(calls.get(0)).endsWith("Bearer ghs_github_write");

        DocsTools.Outcome i = call("github_create_issue",
                "{\"repo\": \"smallTechOrg/zer0\", \"title\": \"Flaky test\", \"labels\": [\"bug\"]}");
        assertThat(i.result()).containsEntry("number", 37L).containsEntry("repo", "smallTechOrg/zer0");
        assertThat(posted.get(1)).contains("\"title\":\"Flaky test\"").contains("\"labels\":[\"bug\"]")
                .contains("Posted by Zer0 for Ana");
        assertThat(scopes).containsExactly("github:write", "github:write");
    }

    @Test
    void zer0RefusalsAndMissingIdentityArePlainFailures() {
        refusal = "tools0 is not allowed to use GitHub in smalltech. Ask a Zer0 admin to enable the agent link "
                + "tools0 → github.";
        assertThat(call("github_search", "{\"query\": \"x\"}").error()).isEqualTo(refusal);
        assertThat(calls).isEmpty();
        Zer0Tokens.Identity noToken = new Zer0Tokens.Identity("u1", null, "Ana", "smalltech", List.of("editor"), "U1");
        assertThat(tools.call(1L, "github_search", args("{\"query\": \"x\"}"), noToken).error())
                .contains("call through Zer0");
    }

    @Test
    void theIssuerTradesTheIdentityForAGitHubToken() throws IOException {
        FakeZer0 zer0 = FakeZer0.shared();
        zer0.reset();
        Zer0Issuer issuer = new Zer0Issuer(new Zer0Properties(zer0.issuer, FakeZer0.CLIENT_ID, FakeZer0.CLIENT_SECRET,
                "", ""), Clock.systemUTC());
        Zer0Issuer.GitHubToken t = issuer.borrowGitHub("identity-jwt", "github:read");
        assertThat(t.value()).isEqualTo("ghs_borrowed");
        assertThat(t.account()).isEqualTo("smallTechOrg");
        assertThat(t.toString()).doesNotContain("ghs_borrowed");
        assertThat(zer0.lastTokenForm).containsEntry("audience", "github").containsEntry("scope", "github:read")
                .containsEntry("subject_token", "identity-jwt")
                .containsEntry("requested_token_type", "urn:ietf:params:oauth:token-type:access_token");
        zer0.githubRefusal = "GitHub is not connected for smalltech.";
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> issuer.borrowGitHub("identity-jwt", "github:read"))
                .isInstanceOf(Zer0Issuer.Refused.class).hasMessage("GitHub is not connected for smalltech.");
    }
}
