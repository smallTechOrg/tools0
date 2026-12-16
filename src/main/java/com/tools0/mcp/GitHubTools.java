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
    public static final String PR_FILES = "github_pr_files";
    public static final String PR_COMMITS = "github_pr_commits";
    public static final String COMMENTS = "github_comments";
    public static final String READ_PATH = "github_read";
    public static final String COMPARE = "github_compare";
    static final Set<String> NAMES = Set.of(SEARCH, GET, LIST_PRS, COMMENT, CREATE_ISSUE, PR_FILES, PR_COMMITS,
            COMMENTS, READ_PATH, COMPARE);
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
    /** Diff text in one answer, all files together, and per file (SMA-234). */
    static final int MAX_DIFF_CHARS = 40_000;
    static final int MAX_FILE_DIFF_CHARS = 8_000;
    /** At most this many changed files, commits or comments are read (GitHub pages of 100). */
    static final int MAX_FILES = 300;
    static final int MAX_COMMITS = 100;
    static final int MAX_COMMENTS = 60;
    static final int MAX_DIR_ENTRIES = 200;
    private static final Pattern REF = Pattern.compile("[A-Za-z0-9._/@^~-]{1,200}");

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
                        List.of("repo", "title"), false),
                DocsTools.tool(PR_FILES, "The files a pull request changes, each with its status, lines added and "
                                + "removed, and its diff (patch). Long diffs are cut and marked truncated; give path to "
                                + "see only the files whose path contains it. Read-only.",
                        DocsTools.obj("url", pr(), "path", DocsTools.obj("type", "string", "maxLength", 300,
                                        "description", "Only files whose path contains this"),
                                "asker_slack_id", asker),
                        List.of("url"), true),
                DocsTools.tool(PR_COMMITS, "The commits of a pull request, oldest first: short sha, first line of the "
                                + "message, author and date. Read-only.",
                        DocsTools.obj("url", pr(), "asker_slack_id", asker), List.of("url"), true),
                DocsTools.tool(COMMENTS, "The discussion on a pull request or issue: its comments and, for a pull "
                                + "request, the inline review comments on code (file, line, author, text). Newest "
                                + "last. Read-only.",
                        DocsTools.obj("url", item, "asker_slack_id", asker), List.of("url"), true),
                DocsTools.tool(READ_PATH, "Read a file, or list a folder, in a repository of the company's "
                                + "organisation, at a branch, tag or commit (default: the default branch). Read-only.",
                        DocsTools.obj("repo", repo,
                                "path", DocsTools.obj("type", "string", "maxLength", 500, "description",
                                        "File or folder path; empty for the repository root"),
                                "ref", DocsTools.obj("type", "string", "maxLength", 200, "description",
                                        "Branch, tag or commit sha"),
                                "asker_slack_id", asker),
                        List.of("repo"), true),
                DocsTools.tool(COMPARE, "Compare two branches, tags or commits of a repository: how far ahead and "
                                + "behind, the commits, and the changed files with their diffs (cut when long). "
                                + "Read-only.",
                        DocsTools.obj("repo", repo,
                                "base", DocsTools.obj("type", "string", "maxLength", 200),
                                "head", DocsTools.obj("type", "string", "maxLength", 200),
                                "path", DocsTools.obj("type", "string", "maxLength", 300,
                                        "description", "Only files whose path contains this"),
                                "asker_slack_id", asker),
                        List.of("repo", "base", "head"), true));
    }

    private static Map<String, Object> pr() {
        return DocsTools.obj("type", "string", "maxLength", MAX_REF, "description",
                "Link to a pull request (https://github.com/<owner>/<repo>/pull/<n>)");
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
                case PR_FILES -> prFiles(token, org, args);
                case PR_COMMITS -> prCommits(token, org, args);
                case COMMENTS -> comments(token, org, args);
                case READ_PATH -> readPath(token, org, args);
                case COMPARE -> compare(token, org, args);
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

    // ---- reading code and reviews (SMA-234) ----

    /** {owner, repo, number} of a pull request link in the connected organisation. */
    private static String[] prLink(JsonObject args, boolean issuesToo) {
        Matcher m = ITEM_URL.matcher(DocsTools.requiredText(args, "url", MAX_REF));
        if (!m.matches() || (!issuesToo && !"pull".equals(m.group(3)))) {
            throw new DocsTools.BadArgument(issuesToo ? "url must be a GitHub pull request or issue link"
                    : "url must be a GitHub pull request link");
        }
        return new String[] {m.group(1), m.group(2), m.group(4), m.group(3)};
    }

    private DocsTools.Outcome prFiles(Zer0Issuer.GitHubToken t, String org, JsonObject args) throws IOException {
        String[] pr = prLink(args, false);
        sameOrg(pr[0], org);
        String base = "/repos/" + pr[0] + "/" + pr[1] + "/pulls/" + pr[2] + "/files?per_page=100&page=";
        List<JsonObject> files = new ArrayList<>();
        for (int page = 1; files.size() < MAX_FILES; page++) {
            JsonArray batch = request(t, "GET", base + page, null).getAsJsonArray();
            batch.forEach(e -> files.add(e.getAsJsonObject()));
            if (batch.size() < 100) {
                break;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>(diffFiles(files, DocsTools.text(args, "path")));
        out.put("url", "https://github.com/" + pr[0] + "/" + pr[1] + "/pull/" + pr[2]);
        return DocsTools.Outcome.ok(out);
    }

    /** Changed files with their patches, within the diff budget; {@code path} keeps files whose path contains it. */
    static Map<String, Object> diffFiles(List<JsonObject> files, String path) {
        String wanted = path == null || path.isBlank() ? null : path.strip();
        List<Map<String, Object>> out = new ArrayList<>();
        int budget = MAX_DIFF_CHARS;
        boolean truncated = false;
        int additions = 0;
        int deletions = 0;
        for (JsonObject f : files) {
            String name = str(f, "filename");
            additions += num(f, "additions") == null ? 0 : num(f, "additions").intValue();
            deletions += num(f, "deletions") == null ? 0 : num(f, "deletions").intValue();
            if (wanted != null && (name == null || !name.contains(wanted))) {
                continue;
            }
            String patch = str(f, "patch");
            boolean cut = false;
            if (patch != null) {
                int room = Math.min(MAX_FILE_DIFF_CHARS, Math.max(0, budget));
                if (patch.length() > room) {
                    patch = room == 0 ? null : patch.substring(0, room);
                    cut = true;
                }
                budget -= patch == null ? 0 : patch.length();
            }
            truncated |= cut;
            Map<String, Object> file = new LinkedHashMap<>(DocsTools.obj("path", name, "status", str(f, "status"),
                    "additions", num(f, "additions"), "deletions", num(f, "deletions"), "patch", patch));
            if (str(f, "previous_filename") != null) {
                file.put("previous_path", str(f, "previous_filename"));
            }
            if (cut) {
                file.put("patch_truncated", true);
            }
            if (str(f, "patch") == null && !"removed".equals(str(f, "status"))) {
                file.put("note", "no diff shown (binary or too large for GitHub)");
            }
            out.add(file);
        }
        return DocsTools.obj("files", out, "file_count", files.size(), "additions", additions,
                "deletions", deletions, "truncated", truncated || files.size() >= MAX_FILES);
    }

    private DocsTools.Outcome prCommits(Zer0Issuer.GitHubToken t, String org, JsonObject args) throws IOException {
        String[] pr = prLink(args, false);
        sameOrg(pr[0], org);
        JsonArray commits = request(t, "GET", "/repos/" + pr[0] + "/" + pr[1] + "/pulls/" + pr[2]
                + "/commits?per_page=" + MAX_COMMITS, null).getAsJsonArray();
        List<Map<String, Object>> out = new ArrayList<>();
        commits.forEach(e -> out.add(commit(e.getAsJsonObject())));
        return DocsTools.Outcome.ok(DocsTools.obj("commits", out, "truncated", commits.size() >= MAX_COMMITS));
    }

    private static Map<String, Object> commit(JsonObject c) {
        JsonObject inner = c.has("commit") && c.get("commit").isJsonObject() ? c.getAsJsonObject("commit")
                : new JsonObject();
        JsonObject author = inner.has("author") && inner.get("author").isJsonObject() ? inner.getAsJsonObject("author")
                : new JsonObject();
        String message = str(inner, "message");
        String sha = str(c, "sha");
        return DocsTools.obj("sha", sha == null ? null : sha.substring(0, Math.min(7, sha.length())),
                "message", message == null ? null : clip(message.lines().findFirst().orElse("")),
                "author", login(c, "author") != null ? login(c, "author") : str(author, "name"),
                "date", str(author, "date"), "url", str(c, "html_url"));
    }

    private DocsTools.Outcome comments(Zer0Issuer.GitHubToken t, String org, JsonObject args) throws IOException {
        String[] item = prLink(args, true);
        sameOrg(item[0], org);
        String repoPath = "/repos/" + item[0] + "/" + item[1];
        List<Map<String, Object>> discussion = new ArrayList<>();
        JsonArray issueComments = request(t, "GET", repoPath + "/issues/" + item[2] + "/comments?per_page=100", null)
                .getAsJsonArray();
        for (JsonElement e : issueComments) {
            JsonObject c = e.getAsJsonObject();
            discussion.add(DocsTools.obj("author", login(c, "user"), "created_at", str(c, "created_at"),
                    "text", clip(str(c, "body")), "url", str(c, "html_url")));
        }
        List<Map<String, Object>> review = new ArrayList<>();
        int reviewTotal = 0;
        if ("pull".equals(item[3])) {
            JsonArray inline = request(t, "GET", repoPath + "/pulls/" + item[2] + "/comments?per_page=100", null)
                    .getAsJsonArray();
            reviewTotal = inline.size();
            for (JsonElement e : inline) {
                JsonObject c = e.getAsJsonObject();
                Long line = num(c, "line") != null ? num(c, "line") : num(c, "original_line");
                review.add(DocsTools.obj("path", str(c, "path"), "line", line, "author", login(c, "user"),
                        "created_at", str(c, "created_at"), "text", clip(str(c, "body")),
                        "in_reply_to", num(c, "in_reply_to_id"), "url", str(c, "html_url")));
            }
        }
        boolean truncated = discussion.size() > MAX_COMMENTS || review.size() > MAX_COMMENTS
                || issueComments.size() >= 100 || reviewTotal >= 100;
        return DocsTools.Outcome.ok(DocsTools.obj("comments", last(discussion), "review_comments", last(review),
                "truncated", truncated));
    }

    private static List<Map<String, Object>> last(List<Map<String, Object>> items) {
        return items.size() <= MAX_COMMENTS ? items : items.subList(items.size() - MAX_COMMENTS, items.size());
    }

    private DocsTools.Outcome readPath(Zer0Issuer.GitHubToken t, String org, JsonObject args) throws IOException {
        String[] r = repo(DocsTools.requiredText(args, "repo", 140), org);
        String path = DocsTools.text(args, "path");
        path = path == null ? "" : path.strip().replaceAll("^/+|/+$", "");
        if (path.length() > 500 || path.contains("..") || path.contains("?") || path.contains("#")) {
            throw new DocsTools.BadArgument("path must be a plain file or folder path");
        }
        String ref = ref(DocsTools.text(args, "ref"), "ref", false);
        String encoded = String.join("/", java.util.Arrays.stream(path.split("/")).filter(p -> !p.isEmpty())
                .map(p -> URLEncoder.encode(p, StandardCharsets.UTF_8).replace("+", "%20")).toList());
        JsonElement e = request(t, "GET", "/repos/" + r[0] + "/" + r[1] + "/contents"
                + (encoded.isEmpty() ? "" : "/" + encoded)
                + (ref == null ? "" : "?ref=" + URLEncoder.encode(ref, StandardCharsets.UTF_8)), null);
        if (e.isJsonArray()) {
            List<Map<String, Object>> entries = new ArrayList<>();
            for (JsonElement x : e.getAsJsonArray()) {
                if (entries.size() >= MAX_DIR_ENTRIES) {
                    break;
                }
                JsonObject o = x.getAsJsonObject();
                entries.add(DocsTools.obj("name", str(o, "name"), "path", str(o, "path"), "type", str(o, "type"),
                        "size", num(o, "size")));
            }
            return DocsTools.Outcome.ok(DocsTools.obj("kind", "folder", "repo", r[0] + "/" + r[1], "path", path,
                    "ref", ref, "entries", entries, "truncated", e.getAsJsonArray().size() > MAX_DIR_ENTRIES));
        }
        JsonObject o = e.getAsJsonObject();
        if (!"file".equals(str(o, "type")) || str(o, "content") == null) {
            throw new Refused(TrackerTools.NOT_FOUND, "That path is not a file tools0 can read (it may be a "
                    + "submodule, a link, or larger than 1 MB).");
        }
        String content = new String(Base64.getMimeDecoder().decode(str(o, "content")), StandardCharsets.UTF_8);
        boolean truncated = content.length() > MAX_FILE_CHARS;
        return DocsTools.Outcome.ok(DocsTools.obj("kind", "file", "repo", r[0] + "/" + r[1], "path", str(o, "path"),
                "ref", ref, "url", str(o, "html_url"), "size", num(o, "size"),
                "content", truncated ? content.substring(0, MAX_FILE_CHARS) : content, "truncated", truncated));
    }

    private DocsTools.Outcome compare(Zer0Issuer.GitHubToken t, String org, JsonObject args) throws IOException {
        String[] r = repo(DocsTools.requiredText(args, "repo", 140), org);
        String base = ref(DocsTools.text(args, "base"), "base", true);
        String head = ref(DocsTools.text(args, "head"), "head", true);
        JsonObject c = request(t, "GET", "/repos/" + r[0] + "/" + r[1] + "/compare/"
                + pathRef(base) + "..." + pathRef(head) + "?per_page=100", null).getAsJsonObject();
        List<JsonObject> files = new ArrayList<>();
        array(c, "files").forEach(e -> files.add(e.getAsJsonObject()));
        List<Map<String, Object>> commits = new ArrayList<>();
        JsonArray all = array(c, "commits");
        for (int i = Math.max(0, all.size() - MAX_COMMITS); i < all.size(); i++) {
            commits.add(commit(all.get(i).getAsJsonObject()));
        }
        Map<String, Object> out = new LinkedHashMap<>(DocsTools.obj("repo", r[0] + "/" + r[1], "base", base,
                "head", head, "status", str(c, "status"), "ahead_by", num(c, "ahead_by"),
                "behind_by", num(c, "behind_by"), "total_commits", num(c, "total_commits"), "commits", commits,
                "url", str(c, "html_url")));
        out.putAll(diffFiles(files, DocsTools.text(args, "path")));
        return DocsTools.Outcome.ok(out);
    }

    /** A ref inside a URL path: encoded, but a branch's slashes stay slashes (GitHub expects them raw). */
    private static String pathRef(String ref) {
        return URLEncoder.encode(ref, StandardCharsets.UTF_8).replace("%2F", "/");
    }

    private static String ref(String value, String field, boolean required) {
        if (value == null || value.isBlank()) {
            if (required) {
                throw new DocsTools.BadArgument(field + " is required");
            }
            return null;
        }
        String v = value.strip();
        if (!REF.matcher(v).matches() || v.contains("..")) {
            throw new DocsTools.BadArgument(field + " must be a branch, tag or commit sha");
        }
        return v;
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
