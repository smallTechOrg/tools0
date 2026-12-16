package com.tools0.mcp;

import com.google.gson.JsonObject;
import com.tools0.action.ActionService;
import com.tools0.source.SourceAccessException;
import com.tools0.source.linear.LinearClient;
import com.tools0.source.linear.LinearConnection;
import com.tools0.source.linear.LinearTeam;
import com.tools0.source.trello.TrelloBoard;
import com.tools0.source.trello.TrelloClient;
import com.tools0.source.trello.TrelloConnection;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Linear and Trello over MCP: look up where things can go, and create issues and cards. The create tools change
 * something in the tool, so they are announced with {@code readOnlyHint: false}; the calling agent (Zer0) asks the
 * person to confirm before it calls them. tools0 runs a create call as soon as it arrives.
 */
@Component
public class ToolActions {

    private static final Logger log = LoggerFactory.getLogger(ToolActions.class);
    static final int MAX_TITLE = 250;
    static final int MAX_DESCRIPTION = 20_000;
    static final int MAX_BOARDS = 30;

    private final LinearConnection linearConnection;
    private final LinearClient linear;
    private final TrelloConnection trelloConnection;
    private final TrelloClient trello;

    public ToolActions(LinearConnection linearConnection, LinearClient linear, TrelloConnection trelloConnection,
            TrelloClient trello) {
        this.linearConnection = linearConnection;
        this.linear = linear;
        this.trelloConnection = trelloConnection;
        this.trello = trello;
    }

    static final int DEFAULT_ISSUES = 25;
    static final int MAX_ISSUES = 100;

    static final java.util.Set<String> NAMES = java.util.Set.of("linear_list_teams", "linear_create_issue",
            "linear_list_projects", "linear_list_issues", "trello_list_boards", "trello_create_card");
    private static final java.util.Set<String> ME = java.util.Set.of("me", "myself", "i", "mine");
    private static final java.util.regex.Pattern EMAIL = java.util.regex.Pattern.compile("[^@\\s]+@[^@\\s]+\\.[^@\\s]+");

    public List<Map<String, Object>> definitions() {
        return List.of(
                DocsTools.tool("linear_list_teams", "List the Linear teams an issue can be created in (id, key, name).",
                        DocsTools.obj(), List.of(), true),
                DocsTools.tool("linear_list_projects", "List the Linear projects issues can go in (id, name, state, "
                                + "lead), for one team or all of them. Read-only.",
                        DocsTools.obj("team", DocsTools.obj("type", "string", "description",
                                "Team id, key or name (optional)")), List.of(), true),
                DocsTools.tool("linear_list_issues", "List Linear issues, most recently updated first: for example the "
                                + "ones assigned to the person asking (assignee \"me\"), to someone else (their "
                                + "email), in a project or a team. Open issues only unless state says otherwise. "
                                + "Returns identifier, title, state, assignee, project, priority, due date and link. "
                                + "Read-only.",
                        DocsTools.obj("assignee", DocsTools.obj("type", "string", "description",
                                        "\"me\" for the person asking, or an email"),
                                "team", DocsTools.obj("type", "string", "description", "Team id, key or name"),
                                "project", DocsTools.obj("type", "string", "description", "Project name or id"),
                                "state", DocsTools.obj("type", "string", "enum", List.of("open", "closed", "all"),
                                        "description", "open (default): not done or canceled"),
                                "updated_since", DocsTools.obj("type", "string", "description",
                                        "Only issues changed on or after this date (YYYY-MM-DD)"),
                                "limit", DocsTools.obj("type", "integer", "minimum", 1, "maximum", MAX_ISSUES)),
                        List.of(), true),
                DocsTools.tool("linear_create_issue", "Create an issue in Linear, optionally in a project and assigned "
                                + "to someone. Changes Linear: only call it after the person has said what to create.",
                        DocsTools.obj("team", DocsTools.obj("type", "string", "description", "Team id, key (e.g. ENG) or name"),
                                "title", DocsTools.obj("type", "string"),
                                "description", DocsTools.obj("type", "string", "description", "Markdown"),
                                "priority", DocsTools.obj("type", "string", "enum", List.of("urgent", "high", "medium", "low")),
                                "project", DocsTools.obj("type", "string", "description",
                                        "Project name or id (see linear_list_projects)"),
                                "assignee", DocsTools.obj("type", "string", "description",
                                        "\"me\" for the person asking, or an email")),
                        List.of("team", "title"), false),
                DocsTools.tool("trello_list_boards", "List the Trello boards and their lists a card can be added to.",
                        DocsTools.obj(), List.of(), true),
                DocsTools.tool("trello_create_card", "Create a card on a Trello list. Changes Trello: only call it after "
                                + "the person has said what to create.",
                        DocsTools.obj("board", DocsTools.obj("type", "string", "description", "Board id or name"),
                                "list", DocsTools.obj("type", "string", "description", "List id or name on that board"),
                                "title", DocsTools.obj("type", "string"),
                                "description", DocsTools.obj("type", "string")),
                        List.of("board", "list", "title"), false));
    }

    DocsTools.Outcome call(long tenantId, String name, JsonObject args) {
        return call(tenantId, name, args, null);
    }

    /** {@code who}: the verified caller, for "me" (SMA-234); may be null. */
    DocsTools.Outcome call(long tenantId, String name, JsonObject args, com.tools0.zer0.Zer0Tokens.Identity who) {
        try {
            return switch (name) {
                case "linear_list_teams" -> DocsTools.Outcome.ok(DocsTools.obj("teams", linearTeams(tenantId).stream()
                        .map(t -> DocsTools.obj("id", t.id(), "key", t.key(), "name", t.name())).toList()));
                case "linear_create_issue" -> createIssue(tenantId, args, who);
                case "linear_list_projects" -> listProjects(tenantId, args);
                case "linear_list_issues" -> listIssues(tenantId, args, who);
                case "trello_list_boards" -> trelloBoards(tenantId);
                case "trello_create_card" -> createCard(tenantId, args);
                default -> DocsTools.Outcome.fail("Unknown tool: " + name);
            };
        } catch (NotConnected e) {
            return DocsTools.Outcome.fail(e.getMessage());
        } catch (SourceAccessException e) {
            return DocsTools.Outcome.fail(e.getMessage());
        } catch (IOException e) {
            log.warn("Tool action {} failed for tenant {}: {}", name, tenantId, e.getClass().getSimpleName());
            return DocsTools.Outcome.fail((name.startsWith("linear") ? "Linear" : "Trello")
                    + " did not accept the request: " + e.getMessage());
        }
    }

    static final class NotConnected extends RuntimeException {
        NotConnected(String tool) {
            super(tool + " is not connected in tools0. An admin can connect it on tools0's Sources page.");
        }
    }

    private String linearKey(long tenantId) throws IOException {
        if (linearConnection.credential(tenantId).isEmpty()) {
            throw new NotConnected("Linear");
        }
        return linearConnection.apiKey(tenantId);
    }

    private TrelloConnection.Credentials trelloCredentials(long tenantId) throws IOException {
        if (trelloConnection.credential(tenantId).isEmpty()) {
            throw new NotConnected("Trello");
        }
        return trelloConnection.credentials(tenantId);
    }

    private List<LinearTeam> linearTeams(long tenantId) throws IOException {
        return linear.teams(linearKey(tenantId));
    }

    private DocsTools.Outcome createIssue(long tenantId, JsonObject args, com.tools0.zer0.Zer0Tokens.Identity who)
            throws IOException {
        String key = linearKey(tenantId);
        String teamRef = required(args, "team", 200);
        String title = required(args, "title", MAX_TITLE);
        String description = optional(args, "description", MAX_DESCRIPTION);
        String projectRef = optional(args, "project", 200);
        String assignee = me(optional(args, "assignee", 320), who);
        Optional<LinearTeam> team = match(linear.teams(key), teamRef, LinearTeam::id, LinearTeam::key, LinearTeam::name);
        if (team.isEmpty()) {
            return DocsTools.Outcome.fail("No Linear team matches '" + teamRef + "'. Use linear_list_teams.");
        }
        LinearClient.Project project = null;
        if (projectRef != null) {
            Optional<LinearClient.Project> p = project(linear, key, List.of(team.get().id()), projectRef);
            if (p.isEmpty()) {
                return DocsTools.Outcome.fail("No Linear project of team " + team.get().name() + " matches '"
                        + projectRef + "'. Use linear_list_projects.");
            }
            project = p.get();
        }
        String assigneeId = null;
        if (assignee != null) {
            Optional<String> user = linear.userIdByEmail(key, assignee);
            if (user.isEmpty()) {
                return DocsTools.Outcome.fail("No Linear member has the email " + assignee + ".");
            }
            assigneeId = user.get();
        }
        LinearClient.Created issue = linear.createIssue(key, team.get().id(), title, description,
                ActionService.priorityNumber(DocsTools.text(args, "priority")),
                project == null ? null : project.id(), assigneeId);
        log.info("Linear issue {} created for tenant {} over MCP", issue.identifier(), tenantId);
        return DocsTools.Outcome.ok(DocsTools.obj("created", true, "identifier", issue.identifier(), "url", issue.url(),
                "team", team.get().name(), "project", project == null ? null : project.name(), "assignee", assignee,
                "title", title));
    }

    private DocsTools.Outcome listProjects(long tenantId, JsonObject args) throws IOException {
        String key = linearKey(tenantId);
        List<LinearTeam> teams = linear.teams(key);
        String teamRef = optional(args, "team", 200);
        if (teamRef != null) {
            Optional<LinearTeam> team = match(teams, teamRef, LinearTeam::id, LinearTeam::key, LinearTeam::name);
            if (team.isEmpty()) {
                return DocsTools.Outcome.fail("No Linear team matches '" + teamRef + "'. Use linear_list_teams.");
            }
            teams = List.of(team.get());
        }
        List<Map<String, Object>> out = linear.projects(key, teams.stream().map(LinearTeam::id).toList()).stream()
                .map(p -> DocsTools.obj("id", p.id(), "name", p.name(), "state", p.state(), "lead", p.leadEmail(),
                        "url", p.url()))
                .toList();
        return DocsTools.Outcome.ok(DocsTools.obj("projects", out));
    }

    private DocsTools.Outcome listIssues(long tenantId, JsonObject args, com.tools0.zer0.Zer0Tokens.Identity who)
            throws IOException {
        String assignee = me(optional(args, "assignee", 320), who);
        String teamRef = optional(args, "team", 200);
        String projectRef = optional(args, "project", 200);
        String state = optional(args, "state", 10);
        Boolean open = state == null || "open".equals(state) ? Boolean.TRUE : "closed".equals(state) ? Boolean.FALSE
                : null;
        java.time.Instant since = null;
        String sinceText = optional(args, "updated_since", 10);
        if (sinceText != null) {
            try {
                since = java.time.LocalDate.parse(sinceText).atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
            } catch (java.time.format.DateTimeParseException e) {
                throw new DocsTools.BadArgument("updated_since must be YYYY-MM-DD");
            }
        }
        int limit = Math.max(1, Math.min(MAX_ISSUES, DocsTools.integer(args, "limit", DEFAULT_ISSUES)));
        String key = linearKey(tenantId);
        List<LinearTeam> teams = linear.teams(key);
        String teamId = null;
        if (teamRef != null) {
            Optional<LinearTeam> team = match(teams, teamRef, LinearTeam::id, LinearTeam::key, LinearTeam::name);
            if (team.isEmpty()) {
                return DocsTools.Outcome.fail("No Linear team matches '" + teamRef + "'. Use linear_list_teams.");
            }
            teamId = team.get().id();
        }
        String projectId = null;
        if (projectRef != null) {
            List<String> teamIds = teamId != null ? List.of(teamId) : teams.stream().map(LinearTeam::id).toList();
            Optional<LinearClient.Project> p = project(linear, key, teamIds, projectRef);
            if (p.isEmpty()) {
                return DocsTools.Outcome.fail("No Linear project matches '" + projectRef
                        + "'. Use linear_list_projects.");
            }
            projectId = p.get().id();
        }
        List<LinearClient.IssueInfo> found = linear.listIssues(key,
                new LinearClient.IssueFilter(teamId, projectId, assignee, open, since), limit + 1);
        boolean truncated = found.size() > limit;
        List<Map<String, Object>> out = found.subList(0, Math.min(limit, found.size())).stream()
                .map(i -> DocsTools.obj("identifier", i.identifier(), "title", i.title(), "state", i.state(),
                        "state_type", i.stateType(), "assignee", i.assigneeEmail(), "project", i.projectName(),
                        "priority", i.priority(), "due_date", i.dueDate(),
                        "updated_at", i.updatedAt() == null ? null : i.updatedAt().toString(), "url", i.url()))
                .toList();
        return DocsTools.Outcome.ok(DocsTools.obj("issues", out, "count", out.size(), "truncated", truncated,
                "assignee", assignee));
    }

    /** The one project of these teams whose id or name matches. */
    static Optional<LinearClient.Project> project(LinearClient linear, String key, List<String> teamIds, String ref)
            throws IOException {
        return match(linear.projects(key, teamIds), ref, LinearClient.Project::id, LinearClient.Project::name);
    }

    /**
     * An assignee as given: "me" (or "myself", "I") becomes the verified caller's email (SMA-234); anything else must
     * be an email. Null stays null.
     */
    static String me(String value, com.tools0.zer0.Zer0Tokens.Identity who) {
        if (value == null) {
            return null;
        }
        if (ME.contains(value.strip().toLowerCase(Locale.ROOT))) {
            if (who == null || who.email() == null || who.email().isBlank()) {
                throw new DocsTools.BadArgument("tools0 does not know who \"me\" is here: give an email instead");
            }
            return who.email();
        }
        if (!EMAIL.matcher(value.strip()).matches()) {
            throw new DocsTools.BadArgument("A person must be \"me\" or an email address");
        }
        return value.strip();
    }

    private DocsTools.Outcome trelloBoards(long tenantId) throws IOException {
        TrelloConnection.Credentials c = trelloCredentials(tenantId);
        List<Map<String, Object>> out = new ArrayList<>();
        List<TrelloBoard> boards = trello.boards(c.key(), c.token());
        for (TrelloBoard b : boards.subList(0, Math.min(MAX_BOARDS, boards.size()))) {
            List<Map<String, Object>> lists = trello.lists(c.key(), c.token(), b.id()).stream()
                    .map(l -> DocsTools.obj("id", l.id(), "name", l.name())).toList();
            out.add(DocsTools.obj("id", b.id(), "name", b.name(), "lists", lists));
        }
        return DocsTools.Outcome.ok(DocsTools.obj("boards", out));
    }

    private DocsTools.Outcome createCard(long tenantId, JsonObject args) throws IOException {
        TrelloConnection.Credentials c = trelloCredentials(tenantId);
        String boardRef = required(args, "board", 200);
        String listRef = required(args, "list", 200);
        String title = required(args, "title", MAX_TITLE);
        String description = optional(args, "description", MAX_DESCRIPTION);
        Optional<TrelloBoard> board = match(trello.boards(c.key(), c.token()), boardRef, TrelloBoard::id,
                TrelloBoard::name, TrelloBoard::name);
        if (board.isEmpty()) {
            return DocsTools.Outcome.fail("No Trello board matches '" + boardRef + "'. Use trello_list_boards.");
        }
        Optional<TrelloClient.BoardList> list = match(trello.lists(c.key(), c.token(), board.get().id()), listRef,
                TrelloClient.BoardList::id, TrelloClient.BoardList::name, TrelloClient.BoardList::name);
        if (list.isEmpty()) {
            return DocsTools.Outcome.fail("No list '" + listRef + "' on board " + board.get().name()
                    + ". Use trello_list_boards.");
        }
        TrelloClient.CreatedCard card = trello.createCard(c.key(), c.token(), list.get().id(), title,
                description == null ? "" : description);
        log.info("Trello card created for tenant {} over MCP", tenantId);
        return DocsTools.Outcome.ok(DocsTools.obj("created", true, "url", card.url(), "board", board.get().name(),
                "list", list.get().name(), "title", title));
    }

    /** The one item whose id, key or name equals the reference (names ignore case); empty when none or several. */
    @SafeVarargs
    static <T> Optional<T> match(List<T> items, String ref, java.util.function.Function<T, String>... fields) {
        String wanted = ref.strip().toLowerCase(Locale.ROOT);
        for (java.util.function.Function<T, String> field : fields) {
            List<T> hits = items.stream()
                    .filter(i -> field.apply(i) != null && field.apply(i).strip().toLowerCase(Locale.ROOT).equals(wanted))
                    .toList();
            if (hits.size() == 1) {
                return Optional.of(hits.get(0));
            }
        }
        return Optional.empty();
    }

    private static String required(JsonObject args, String field, int max) {
        String v = DocsTools.text(args, field);
        if (v == null || v.isBlank()) {
            throw new DocsTools.BadArgument(field + " is required");
        }
        if (v.length() > max) {
            throw new DocsTools.BadArgument(field + " is longer than " + max + " characters");
        }
        return v.strip();
    }

    private static String optional(JsonObject args, String field, int max) {
        String v = DocsTools.text(args, field);
        if (v != null && v.length() > max) {
            throw new DocsTools.BadArgument(field + " is longer than " + max + " characters");
        }
        return v == null || v.isBlank() ? null : v.strip();
    }
}
