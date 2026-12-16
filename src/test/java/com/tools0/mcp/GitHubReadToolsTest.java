package com.tools0.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tools0.zer0.Zer0Issuer;
import com.tools0.zer0.Zer0Tokens;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** SMA-234: reading pull request diffs, commits, review comments, files, folders and comparisons, read-only. */
class GitHubReadToolsTest {

    HttpServer github;
    final List<String> calls = new CopyOnWriteArrayList<>();
    final List<String> scopes = new CopyOnWriteArrayList<>();
    GitHubTools tools;
    String bigPatch = "@@ -1 +1 @@\n" + "+x\n".repeat(5_000);
    final Zer0Tokens.Identity ana = new Zer0Tokens.Identity("u1", "ana@smalltech.in", "Ana", "smalltech",
            List.of("viewer"), "U1", "identity-jwt");

    @BeforeEach
    void start() throws IOException {
        github = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        github.createContext("/", this::handle);
        github.start();
        GitHubTools.Borrower borrower = (jwt, scope) -> {
            scopes.add(scope);
            return new Zer0Issuer.GitHubToken("ghs_x", Instant.now().plusSeconds(3600), "smallTechOrg");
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
        calls.add(ex.getRequestMethod() + " " + path + (query == null ? "" : "?" + query));
        String reply;
        int status = 200;
        switch (path) {
            case "/repos/smallTechOrg/zer0/pulls/36/files" -> reply = """
                    [{"filename": "src/A.java", "status": "modified", "additions": 3, "deletions": 1,
                      "patch": "@@ -1,2 +1,4 @@\\n-old\\n+new"},
                     {"filename": "docs/big.md", "status": "added", "additions": 5000, "deletions": 0,
                      "patch": %s},
                     {"filename": "logo.png", "status": "added", "additions": 0, "deletions": 0},
                     {"filename": "src/B.java", "previous_filename": "src/Old.java", "status": "renamed",
                      "additions": 0, "deletions": 0}]"""
                    .formatted(new com.google.gson.Gson().toJson(bigPatch));
            case "/repos/smallTechOrg/zer0/pulls/36/commits" -> reply = """
                    [{"sha": "abcdef1234567", "html_url": "https://github.com/c/1", "author": {"login": "sai"},
                      "commit": {"message": "Fix login\\n\\nLonger text", "author": {"name": "Sai",
                      "date": "2026-12-16T10:00:00Z"}}}]""";
            case "/repos/smallTechOrg/zer0/issues/36/comments" -> reply = """
                    [{"user": {"login": "bo"}, "created_at": "2026-12-16T11:00:00Z", "body": "Looks good",
                      "html_url": "https://github.com/x#c1"}]""";
            case "/repos/smallTechOrg/zer0/pulls/36/comments" -> reply = """
                    [{"user": {"login": "bo"}, "path": "src/A.java", "line": 2, "body": "Rename this?",
                      "created_at": "2026-12-16T11:05:00Z", "html_url": "https://github.com/x#r1"},
                     {"user": {"login": "sai"}, "path": "src/A.java", "original_line": 2, "body": "Done",
                      "in_reply_to_id": 1, "created_at": "2026-12-16T11:10:00Z"}]""";
            case "/repos/smallTechOrg/zer0/contents/src/main" -> reply = """
                    [{"name": "App.java", "path": "src/main/App.java", "type": "file", "size": 120},
                     {"name": "web", "path": "src/main/web", "type": "dir", "size": 0}]""";
            case "/repos/smallTechOrg/zer0/contents/src/main/App.java" -> reply = "{\"type\": \"file\", "
                    + "\"path\": \"src/main/App.java\", \"size\": 11, \"html_url\": \"https://github.com/f\", "
                    + "\"content\": \"" + Base64.getEncoder().encodeToString("class App{}".getBytes(
                            StandardCharsets.UTF_8)) + "\"}";
            case "/repos/smallTechOrg/zer0/compare/main...feature/x" -> reply = """
                    {"status": "ahead", "ahead_by": 2, "behind_by": 0, "total_commits": 2,
                     "html_url": "https://github.com/compare",
                     "commits": [{"sha": "1111111aaaa", "commit": {"message": "One", "author": {"name": "A",
                       "date": "2026-12-15T00:00:00Z"}}}],
                     "files": [{"filename": "src/A.java", "status": "modified", "additions": 1, "deletions": 0,
                       "patch": "+a"}]}""";
            default -> {
                status = 404;
                reply = "{\"message\": \"Not Found\"}";
            }
        }
        byte[] b = reply.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    DocsTools.Outcome call(String name, String json) {
        JsonObject args = JsonParser.parseString(json).getAsJsonObject();
        return tools.call(1L, name, args, ana);
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> list(DocsTools.Outcome o, String key) {
        return (List<Map<String, Object>>) o.result().get(key);
    }

    @Test
    void prFilesGivesEachFileItsDiffWithinTheBudget() {
        DocsTools.Outcome o = call("github_pr_files", "{\"url\": \"https://github.com/smallTechOrg/zer0/pull/36\"}");
        assertThat(o.error()).isNull();
        assertThat(scopes).containsOnly("github:read");
        List<Map<String, Object>> files = list(o, "files");
        assertThat(files).hasSize(4);
        assertThat(files.get(0)).containsEntry("path", "src/A.java").containsEntry("patch", "@@ -1,2 +1,4 @@\n-old\n+new");
        assertThat(((String) files.get(1).get("patch")).length()).isEqualTo(GitHubTools.MAX_FILE_DIFF_CHARS);
        assertThat(files.get(1)).containsEntry("patch_truncated", true);
        assertThat(files.get(2)).containsKey("note");
        assertThat(files.get(3)).containsEntry("previous_path", "src/Old.java");
        assertThat(o.result()).containsEntry("truncated", true).containsEntry("file_count", 4)
                .containsEntry("additions", 5003);
    }

    @Test
    void prFilesCanFocusOnAPath() {
        DocsTools.Outcome o = call("github_pr_files",
                "{\"url\": \"https://github.com/smallTechOrg/zer0/pull/36\", \"path\": \"A.java\"}");
        assertThat(list(o, "files")).extracting(f -> f.get("path")).containsExactly("src/A.java");
        assertThat(o.result()).containsEntry("truncated", false);
    }

    @Test
    void prToolsNeedAPullRequestLinkInTheOrganisation() {
        assertThat(call("github_pr_files", "{\"url\": \"https://github.com/smallTechOrg/zer0/issues/36\"}").error())
                .contains("pull request link");
        assertThat(call("github_pr_commits", "{\"url\": \"https://github.com/other/zer0/pull/1\"}").error())
                .contains("only works with GitHub repositories of smallTechOrg");
    }

    @Test
    void commitsShowTheFirstLineOfEachMessage() {
        DocsTools.Outcome o = call("github_pr_commits", "{\"url\": \"https://github.com/smallTechOrg/zer0/pull/36\"}");
        assertThat(list(o, "commits").get(0)).containsEntry("sha", "abcdef1").containsEntry("message", "Fix login")
                .containsEntry("author", "sai");
    }

    @Test
    void commentsIncludeInlineReviewComments() {
        DocsTools.Outcome o = call("github_comments", "{\"url\": \"https://github.com/smallTechOrg/zer0/pull/36\"}");
        assertThat(list(o, "comments").get(0)).containsEntry("author", "bo").containsEntry("text", "Looks good");
        List<Map<String, Object>> review = list(o, "review_comments");
        assertThat(review.get(0)).containsEntry("path", "src/A.java").containsEntry("line", 2L);
        assertThat(review.get(1)).containsEntry("line", 2L).containsEntry("in_reply_to", 1L);
    }

    @Test
    void readListsAFolderAndReadsAFile() {
        DocsTools.Outcome folder = call("github_read", "{\"repo\": \"zer0\", \"path\": \"/src/main/\"}");
        assertThat(folder.result()).containsEntry("kind", "folder");
        assertThat(list(folder, "entries")).extracting(e -> e.get("type")).containsExactly("file", "dir");
        DocsTools.Outcome file = call("github_read",
                "{\"repo\": \"smallTechOrg/zer0\", \"path\": \"src/main/App.java\", \"ref\": \"feature/x\"}");
        assertThat(file.result()).containsEntry("content", "class App{}").containsEntry("truncated", false);
        assertThat(calls.get(calls.size() - 1)).endsWith("?ref=feature%2Fx");
        assertThat(call("github_read", "{\"repo\": \"zer0\", \"path\": \"../secrets\"}").error())
                .contains("plain file or folder path");
        assertThat(call("github_read", "{\"repo\": \"zer0\", \"ref\": \"a b\"}").error()).contains("branch, tag");
    }

    @Test
    void compareKeepsBranchSlashesAndShowsCommitsAndFiles() {
        DocsTools.Outcome o = call("github_compare",
                "{\"repo\": \"zer0\", \"base\": \"main\", \"head\": \"feature/x\"}");
        assertThat(o.error()).isNull();
        assertThat(calls.get(0)).startsWith("GET /repos/smallTechOrg/zer0/compare/main...feature/x");
        assertThat(o.result()).containsEntry("ahead_by", 2L).containsEntry("status", "ahead");
        assertThat(list(o, "commits").get(0)).containsEntry("message", "One");
        assertThat(list(o, "files").get(0)).containsEntry("patch", "+a");
        assertThat(call("github_compare", "{\"repo\": \"zer0\", \"base\": \"main..x\", \"head\": \"y\"}").error())
                .contains("branch, tag or commit");
    }
}
