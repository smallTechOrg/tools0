package com.tools0.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tools0.zer0.Zer0Issuer;
import com.tools0.zer0.Zer0Tokens;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * GitHub over MCP with access borrowed from Zer0 (SMA-202): tools0 holds no GitHub key. Each call trades the
 * person's X-Zer0-Identity at Zer0 for a GitHub token narrowed to {@code github:read} (reads) or {@code github:write}
 * (comments, new issues); Zer0 checks the tools0 → github agent link and the person's role every time. Only
 * repositories of the connected organisation are touched. Comments and issues are posted by Zer0's GitHub App and
 * name the person who asked.
 */
@Component
public class GitHubTools {

    private static final Logger log = LoggerFactory.getLogger(GitHubTools.class);

    public static final String SEARCH = "github_search";
    public static final String GET = "github_get";
    public static final String LIST_PRS = "github_list_prs";
    public static final String COMMENT = "github_comment";
    public static final String CREATE_ISSUE = "github_create_issue";
    static final Set<String> NAMES = Set.of(SEARCH, GET, LIST_PRS, COMMENT, CREATE_ISSUE);
    static final String READ = "github:read";
    static final String WRITE = "github:write";

    static final int MAX_QUERY = 256;
    static final int MAX_REF = 500;
    static final int MAX_BODY = 16_000;
    static final int MAX_TITLE = 256;
    static final int MAX_FILE_CHARS = 20_000;
    static final int MAX_TEXT = 2_000;
    static final int DEFAULT_LIMIT = 10;
    static final int MAX_LIMIT = 30;

    private static final Pattern ITEM_URL = Pattern.compile(
            "^https?://(?:www\\.)?github\\.com/([A-Za-z0-9-]{1,39})/([A-Za-z0-9._-]{1,100})/(pull|issues)/(\\d{1,9})(?:[/?#].*)?$");
    private static final Pattern FILE_URL = Pattern.compile(
            "^https?://(?:www\\.)?github\\.com/([A-Za-z0-9-]{1,39})/([A-Za-z0-9._-]{1,100})/blob/([^/?#]{1,200})/([^?#]{1,500})(?:[?#].*)?$");
    private static final Pattern REPO = Pattern.compile("(?:([A-Za-z0-9-]{1,39})/)?([A-Za-z0-9._-]{1,100})");
    private static final Pattern LOGIN = Pattern.compile("@?([A-Za-z0-9-]{1,39})");

    /** Borrows a GitHub token from Zer0 for the person. */
    @FunctionalInterface
    interface Borrower {
        Zer0Issuer.GitHubToken borrow(String identityJwt, String scope) throws IOException;
    }

    /** A refusal with a plain reason (and a code for not_found). */
    static final class Refused extends RuntimeException {
        final String code;

        Refused(String code, String message) {
            super(message, null, false, false);
            this.code = code;
        }
    }

    private final Borrower borrower;
    private final String api;
    private final HttpClient http;

    @Autowired
    public GitHubTools(Zer0Issuer issuer, @Value("${TOOLS0_GITHUB_API_URL:https://api.github.com}") String api) {
        this(issuer::borrowGitHub, api, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
    }

    GitHubTools(Borrower borrower, String api, HttpClient http) {
        this.borrower = borrower;
        this.api = api.replaceAll("/+$", "");
        this.http = http;
    }

    public List<Map<String, Object>> definitions() {
        Map<String, Object> asker = DocsTools.obj("type", "string", "description",
                "Slack id of the person asking; filled in by the calling application");
        Map<String, Object> limit = DocsTools.obj("type", "integer", "minimum", 1, "maximum", MAX_LIMIT,
                "description", "How many to return (default " + DEFAULT_LIMIT + ")");
        Map<String, Object> repo = DocsTools.obj("type", "string", "maxLength", 140, "description",
                "Repository name (e.g. zer0) or owner/name, in the connected GitHub organisation");
        Map<String, Object> item = DocsTools.obj("type", "string", "maxLength", MAX_REF, "description",
                "Link to a pull request or issue (https://github.com/<owner>/<repo>/pull/<n> or .../issues/<n>)");
        return List.of(
                DocsTools.tool(SEARCH, "Search GitHub issues and pull requests in the company's GitHub organisation "
                                + "(GitHub search syntax works, e.g. \"login bug\", \"label:bug\", \"author:ana\"). Returns "
                                + "title, link, repository, number, state, author and last update. Read-only.",
                        DocsTools.obj("query", DocsTools.obj("type", "string", "maxLength", MAX_QUERY),
                                "kind", DocsTools.obj("type", "string", "enum", List.of("any", "pr", "issue")),
                                "state", DocsTools.obj("type", "string", "enum", List.of("open", "closed", "all")),
                                "repo", repo, "limit", limit, "asker_slack_id", asker),
                        List.of("query"), true),
                DocsTools.tool(GET, "Open one GitHub pull request, issue or file by its link. A pull request comes "
                                + "with its state, author, reviewers and their latest review, checks summary and size; "
                                + "an issue with state, assignees, labels and text; a file (.../blob/<ref>/<path>) with "
                                + "its content. Read-only.",
                        DocsTools.obj("url", DocsTools.obj("type", "string", "maxLength", MAX_REF),
                                "asker_slack_id", asker),
                        List.of("url"), true),
                DocsTools.tool(LIST_PRS, "List open pull requests in the company's GitHub organisation, newest "
                                + "activity first, optionally for one repository, by author, or waiting for someone's "
                                + "review (review_requested = their GitHub login). Use it for pending reviews and "
                                + "stuck PRs. Read-only.",
                        DocsTools.obj("repo", repo,
                                "author", DocsTools.obj("type", "string", "maxLength", 40),
                                "review_requested", DocsTools.obj("type", "string", "maxLength", 40),
                                "limit", limit, "asker_slack_id", asker),
                        List.of(), true),
                DocsTools.tool(COMMENT, "Add a comment (markdown) to a GitHub pull request or issue. Posted by the "
                                + "Zer0 GitHub app with the asker's name. Changes GitHub: only call it after the person "
                                + "has said what to write.",
                        DocsTools.obj("url", item, "body", DocsTools.obj("type", "string", "maxLength", MAX_BODY),
                                "asker_slack_id", asker),
                        List.of("url", "body"), false),
                DocsTools.tool(CREATE_ISSUE, "Create a GitHub issue in a repository of the company's organisation. "
                                + "Posted by the Zer0 GitHub app with the asker's name. Changes GitHub: only call it "
                                + "after the person has said what to create and where.",
                        DocsTools.obj("repo", repo,
                                "title", DocsTools.obj("type", "string", "maxLength", MAX_TITLE),
                                "body", DocsTools.obj("type", "string", "maxLength", MAX_BODY),
                                "labels", DocsTools.obj("type", "array", "items", DocsTools.obj("type", "string"),
                                        "maxItems", 10),
                                "asker_slack_id", asker),
                        List.of("repo", "title"), false));
    }

    DocsTools.Outcome call(long tenantId, String name, JsonObject args, Zer0Tokens.Identity who) {
        if (!NAMES.contains(name)) {
            return DocsTools.Outcome.fail("Unknown tool: " + name);
        }
        DocsTools.onlyDeclared(definitions(), name, args);
        if (who == null || who.token() == null) {
            return DocsTools.Outcome.fail("GitHub needs to know who is asking: call through Zer0.");
        }
        boolean write = COMMENT.equals(name) || CREATE_ISSUE.equals(name);
        try {
            Zer0Issuer.GitHubToken token = borrower.borrow(who.token(), write ? WRITE : READ);
            String org = token.account();
            return switch (name) {
                case SEARCH -> search(token, org, args);
                case GET -> get(token, org, args);
                case LIST_PRS -> listPrs(token, org, args);
                case COMMENT -> comment(token, org, args, who);
                default -> createIssue(token, org, args, who);
            };
        } catch (Zer0Issuer.Refused | DocsTools.BadArgument e) {
            return DocsTools.Outcome.fail(e.getMessage());
        } catch (Refused e) {
            return DocsTools.Outcome.fail(e.code, e.getMessage());
        } catch (IOException e) {
            log.warn("GitHub tool {} failed for tenant {}: {}", name, tenantId, e.getMessage());
            return DocsTools.Outcome.fail("GitHub did not accept the request: " + e.getMessage());
        }
    }

    // ---- tools ----

    private DocsTools.Outcome search(Zer0Issuer.GitHubToken t, String org, JsonObject args) throws IOException {
        StringBuilder q = new StringBuilder(DocsTools.requiredText(args, "query", MAX_QUERY));
        String kind = DocsTools.text(args, "kind");
        if ("pr".equals(kind)) {
            q.append(" is:pr");
        } else if ("issue".equals(kind)) {
            q.append(" is:issue");
        }
        String state = DocsTools.text(args, "state");
        if ("open".equals(state) || "closed".equals(state)) {
            q.append(" state:").append(state);
        }
        scope(q, org, args);
        return items(t, q.toString(), limit(args));
    }

    private DocsTools.Outcome listPrs(Zer0Issuer.GitHubToken t, String org, JsonObject args) throws IOException {
        StringBuilder q = new StringBuilder("is:pr is:open");
        String author = login(DocsTools.text(args, "author"), "author");
        if (author != null) {
            q.append(" author:").append(author);
        }
        String reviewer = login(DocsTools.text(args, "review_requested"), "review_requested");
        if (reviewer != null) {
            q.append(" review-requested:").append(reviewer);
        }
        scope(q, org, args);
        return items(t, q.toString(), limit(args));
    }

    /** Restricts a search to the connected organisation, or one of its repositories. */
    private static void scope(StringBuilder q, String org, JsonObject args) {
        String repo = DocsTools.text(args, "repo");
        if (repo != null && !repo.isBlank()) {
            String[] r = repo(repo, org);
            q.append(" repo:").append(r[0]).append('/').append(r[1]);
        } else {
            q.append(" org:").append(org);
        }
    }

    private DocsTools.Outcome items(Zer0Issuer.GitHubToken t, String q, int limit) throws IOException {
        JsonObject body = request(t, "GET", "/search/issues?sort=updated&order=desc&per_page=" + limit + "&q="
                + URLEncoder.encode(q, StandardCharsets.UTF_8), null).getAsJsonObject();
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonElement e : array(body, "items")) {
            JsonObject i = e.getAsJsonObject();
            out.add(DocsTools.obj("title", str(i, "title"), "url", str(i, "html_url"),
                    "repo", repoOf(str(i, "repository_url")), "number", num(i, "number"),
                    "kind", i.has("pull_request") ? "pr" : "issue", "state", str(i, "state"),
                    "draft", i.has("draft") && i.get("draft").getAsBoolean(), "author", login(i, "user"),
                    "updated_at", str(i, "updated_at"), "labels", names(array(i, "labels"), "name")));
        }
        long total = body.has("total_count") ? body.get("total_count").getAsLong() : out.size();
        return DocsTools.Outcome.ok(DocsTools.obj("items", out, "total", total, "truncated", total > out.size(),
                "query", q));
    }

    private DocsTools.Outcome get(Zer0Issuer.GitHubToken t, String org, JsonObject args) throws IOException {
        String url = DocsTools.requiredText(args, "url", MAX_REF);
        Matcher file = FILE_URL.matcher(url);
        if (file.matches()) {
            sameOrg(file.group(1), org);
            String path = "/repos/" + file.group(1) + "/" + file.group(2) + "/contents/" + file.group(4)
                    + "?ref=" + URLEncoder.encode(file.group(3), StandardCharsets.UTF_8);
            JsonElement e = request(t, "GET", path, null);
            if (!e.isJsonObject() || !"file".equals(str(e.getAsJsonObject(), "type"))) {
                throw new Refused(TrackerTools.NOT_FOUND, "That link is a folder, not a file.");
            }
            String content = new String(Base64.getMimeDecoder().decode(str(e.getAsJsonObject(), "content")),
                    StandardCharsets.UTF_8);
            boolean truncated = content.length() > MAX_FILE_CHARS;
            return DocsTools.Outcome.ok(DocsTools.obj("kind", "file", "url", url, "repo", file.group(1) + "/"
                    + file.group(2), "path", file.group(4), "ref", file.group(3),
                    "content", truncated ? content.substring(0, MAX_FILE_CHARS) : content, "truncated", truncated));
        }
        Matcher m = ITEM_URL.matcher(url);
        if (!m.matches()) {
            throw new DocsTools.BadArgument("url must be a GitHub pull request, issue or file link");
        }
        sameOrg(m.group(1), org);
        String repoPath = "/repos/" + m.group(1) + "/" + m.group(2);
        String n = m.group(4);
        JsonObject issue = request(t, "GET", repoPath + "/issues/" + n, null).getAsJsonObject();
        Map<String, Object> out = new LinkedHashMap<>(DocsTools.obj("kind", issue.has("pull_request") ? "pr" : "issue",
                "title", str(issue, "title"), "url", str(issue, "html_url"), "repo", m.group(1) + "/" + m.group(2),
                "number", num(issue, "number"), "state", str(issue, "state"), "author", login(issue, "user"),
                "assignees", names(array(issue, "assignees"), "login"), "labels", names(array(issue, "labels"), "name"),
                "comments", num(issue, "comments"), "updated_at", str(issue, "updated_at"),
                "text", clip(str(issue, "body"))));
        if (issue.has("pull_request")) {
            JsonObject pr = request(t, "GET", repoPath + "/pulls/" + n, null).getAsJsonObject();
            out.put("draft", pr.has("draft") && pr.get("draft").getAsBoolean());
            out.put("merged", pr.has("merged") && pr.get("merged").getAsBoolean());
            out.put("base", pr.has("base") ? str(pr.getAsJsonObject("base"), "ref") : null);
            out.put("head", pr.has("head") ? str(pr.getAsJsonObject("head"), "ref") : null);
            out.put("changed_files", num(pr, "changed_files"));
            out.put("additions", num(pr, "additions"));
            out.put("deletions", num(pr, "deletions"));
            out.put("review_requested", names(array(pr, "requested_reviewers"), "login"));
            Map<String, String> latest = new LinkedHashMap<>();
            for (JsonElement r : request(t, "GET", repoPath + "/pulls/" + n + "/reviews?per_page=100", null)
                    .getAsJsonArray()) {
                JsonObject review = r.getAsJsonObject();
                String state = str(review, "state");
                if (state != null && !"COMMENTED".equals(state) && !"PENDING".equals(state)) {
                    latest.put(login(review, "user"), state.toLowerCase(Locale.ROOT));
                }
            }
            out.put("reviews", latest);
            String sha = pr.has("head") ? str(pr.getAsJsonObject("head"), "sha") : null;
            if (sha != null) {
                Map<String, Integer> checks = new LinkedHashMap<>();
                JsonObject runs = request(t, "GET", repoPath + "/commits/" + sha + "/check-runs?per_page=100", null)
                        .getAsJsonObject();
                for (JsonElement r : array(runs, "check_runs")) {
                    JsonObject run = r.getAsJsonObject();
                    String c = "completed".equals(str(run, "status")) ? String.valueOf(str(run, "conclusion"))
                            : "in_progress";
                    checks.merge(c, 1, Integer::sum);
                }
                out.put("checks", checks);
            }
        }
        return DocsTools.Outcome.ok(out);
    }

    private DocsTools.Outcome comment(Zer0Issuer.GitHubToken t, String org, JsonObject args, Zer0Tokens.Identity who)
            throws IOException {
        Matcher m = ITEM_URL.matcher(DocsTools.requiredText(args, "url", MAX_REF));
        if (!m.matches()) {
            throw new DocsTools.BadArgument("url must be a GitHub pull request or issue link");
        }
        sameOrg(m.group(1), org);
        JsonObject body = new JsonObject();
        body.addProperty("body", DocsTools.requiredText(args, "body", MAX_BODY) + signature(who));
        JsonObject c = request(t, "POST", "/repos/" + m.group(1) + "/" + m.group(2) + "/issues/" + m.group(4)
                + "/comments", body).getAsJsonObject();
        log.info("GitHub comment: sub={} repo={}/{} number={}", who.sub(), m.group(1), m.group(2), m.group(4));
        return DocsTools.Outcome.ok(DocsTools.obj("url", str(c, "html_url"), "commented", true));
    }

    private DocsTools.Outcome createIssue(Zer0Issuer.GitHubToken t, String org, JsonObject args,
            Zer0Tokens.Identity who) throws IOException {
        String[] r = repo(DocsTools.requiredText(args, "repo", 140), org);
        JsonObject body = new JsonObject();
        body.addProperty("title", DocsTools.requiredText(args, "title", MAX_TITLE));
        String text = DocsTools.text(args, "body");
        if (text != null && text.length() > MAX_BODY) {
            throw new DocsTools.BadArgument("body is longer than " + MAX_BODY + " characters");
        }
        body.addProperty("body", (text == null ? "" : text) + signature(who));
        if (args.has("labels") && args.get("labels").isJsonArray()) {
            JsonArray labels = new JsonArray();
            for (JsonElement l : args.getAsJsonArray("labels")) {
                if (l.isJsonPrimitive() && !l.getAsString().isBlank()) {
                    labels.add(l.getAsString().strip());
                }
            }
            body.add("labels", labels);
        }
        JsonObject issue = request(t, "POST", "/repos/" + r[0] + "/" + r[1] + "/issues", body).getAsJsonObject();
        log.info("GitHub issue created: sub={} repo={}/{} number={}", who.sub(), r[0], r[1], num(issue, "number"));
        return DocsTools.Outcome.ok(DocsTools.obj("url", str(issue, "html_url"), "number", num(issue, "number"),
                "title", str(issue, "title"), "repo", r[0] + "/" + r[1]));
    }

    // ---- helpers ----

    private static String signature(Zer0Tokens.Identity who) {
        String name = who.name() != null && !who.name().isBlank() ? who.name()
                : who.email() != null ? who.email() : "a teammate";
        return "\n\n_Posted by Zer0 for " + name.replaceAll("[\\r\\n@`]", " ").strip() + "._";
    }

    /** {owner, name}; a bare name is in the connected organisation; another owner is refused. */
    private static String[] repo(String value, String org) {
        Matcher m = REPO.matcher(value.strip());
        if (!m.matches()) {
            throw new DocsTools.BadArgument("repo must be a repository name or owner/name");
        }
        String owner = m.group(1) == null ? org : m.group(1);
        sameOrg(owner, org);
        return new String[] {owner, m.group(2)};
    }

    private static void sameOrg(String owner, String org) {
        if (org == null || !owner.equalsIgnoreCase(org)) {
            throw new Refused("other_org", "tools0 only works with GitHub repositories of " + org + ".");
        }
    }

    private static String login(String value, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        Matcher m = LOGIN.matcher(value.strip());
        if (!m.matches()) {
            throw new DocsTools.BadArgument(field + " must be a GitHub login");
        }
        return m.group(1);
    }

    private static int limit(JsonObject args) {
        int n = DocsTools.integer(args, "limit", DEFAULT_LIMIT);
        return Math.max(1, Math.min(MAX_LIMIT, n));
    }

    private JsonElement request(Zer0Issuer.GitHubToken t, String method, String path, JsonObject body)
            throws IOException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(api + path)).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + t.value()).header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28").header("User-Agent", "tools0");
        if (body == null) {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b.header("Content-Type", "application/json").method(method,
                    HttpRequest.BodyPublishers.ofString(body.toString()));
        }
        HttpResponse<String> r;
        try {
            r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        if (r.statusCode() == 404) {
            throw new Refused(TrackerTools.NOT_FOUND, "GitHub has nothing at that address that Zer0's GitHub app can "
                    + "see. The repository may not be shared with the app.");
        }
        if (r.statusCode() == 403 || r.statusCode() == 401) {
            throw new IOException("HTTP " + r.statusCode() + " (the Zer0 GitHub app lacks access, or a rate limit)");
        }
        if (r.statusCode() == 422) {
            throw new IOException("HTTP 422 (GitHub rejected the input" + message(r.body()) + ")");
        }
        if (r.statusCode() / 100 != 2) {
            throw new IOException("HTTP " + r.statusCode());
        }
        return r.body().isBlank() ? new JsonObject() : JsonParser.parseString(r.body());
    }

    private static String message(String body) {
        try {
            String m = str(JsonParser.parseString(body).getAsJsonObject(), "message");
            return m == null ? "" : ": " + m.replaceAll("[\\r\\n]", " ");
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static String clip(String s) {
        if (s == null) {
            return null;
        }
        return s.length() > MAX_TEXT ? s.substring(0, MAX_TEXT) + "…" : s;
    }

    private static JsonArray array(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonArray() ? o.getAsJsonArray(k) : new JsonArray();
    }

    private static List<String> names(JsonArray a, String field) {
        List<String> out = new ArrayList<>();
        for (JsonElement e : a) {
            if (e.isJsonObject() && str(e.getAsJsonObject(), field) != null) {
                out.add(str(e.getAsJsonObject(), field));
            }
        }
        return out;
    }

    private static String login(JsonObject o, String field) {
        return o.has(field) && o.get(field).isJsonObject() ? str(o.getAsJsonObject(field), "login") : null;
    }

    private static String repoOf(String repositoryUrl) {
        if (repositoryUrl == null) {
            return null;
        }
        int i = repositoryUrl.indexOf("/repos/");
        return i < 0 ? repositoryUrl : repositoryUrl.substring(i + 7);
    }

    private static Long num(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsLong() : null;
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : null;
    }
}
