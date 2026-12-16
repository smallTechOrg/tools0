package com.tools0.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.tools0.source.SourceAccessException;
import com.tools0.source.linear.LinearClient;
import com.tools0.source.linear.LinearConnection;
import com.tools0.source.trello.HttpTrelloClient;
import com.tools0.source.trello.TrelloClient;
import com.tools0.source.trello.TrelloConnection;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Existing Linear issues and Trello cards over MCP (SMA-191): read one ({@code linear_get_issue},
 * {@code trello_get_card}), change its state, list, assignee, members, priority, labels or due date
 * ({@code linear_update_issue}, {@code trello_update_card}) and comment on it ({@code linear_comment},
 * {@code trello_comment}). They use the tenant's connected Linear key and Trello token, like the create tools. An
 * update never changes a title or description, never removes a label or member and never deletes or archives.
 * Every name in an update is resolved before anything is written, so a bad name changes nothing.
 */
@Component
public class TrackerTools {

    private static final Logger log = LoggerFactory.getLogger(TrackerTools.class);

    public static final String LINEAR_GET = "linear_get_issue";
    public static final String LINEAR_UPDATE = "linear_update_issue";
    public static final String LINEAR_COMMENT = "linear_comment";
    public static final String TRELLO_GET = "trello_get_card";
    public static final String TRELLO_UPDATE = "trello_update_card";
    public static final String TRELLO_COMMENT = "trello_comment";
    static final Set<String> NAMES = Set.of(LINEAR_GET, LINEAR_UPDATE, LINEAR_COMMENT, TRELLO_GET, TRELLO_UPDATE,
            TRELLO_COMMENT);

    static final int MAX_REF = 500;
    static final int MAX_COMMENT = 16_000;
    static final int MAX_NAMES = 20;
    static final String NOT_FOUND = "not_found";

    private static final Pattern LINEAR_ID = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,19}-\\d{1,9}");
    private static final Pattern LINEAR_URL = Pattern.compile("/issue/([A-Za-z][A-Za-z0-9_]{0,19}-\\d{1,9})(?:/|$|\\?|#)");
    private static final Pattern TRELLO_ID = Pattern.compile("[A-Za-z0-9]{1,64}");
    private static final Pattern TRELLO_URL = Pattern.compile("^https?://(?:www\\.)?trello\\.com/c/([A-Za-z0-9]{1,64})(?:/|$|\\?|#)");
    private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s]+\\.[^@\\s]+");

    private final LinearConnection linearConnection;
    private final LinearClient linear;
    private final TrelloConnection trelloConnection;
    private final TrelloClient trello;

    public TrackerTools(LinearConnection linearConnection, LinearClient linear, TrelloConnection trelloConnection,
                        TrelloClient trello) {
        this.linearConnection = linearConnection;
        this.linear = linear;
        this.trelloConnection = trelloConnection;
        this.trello = trello;
    }

    public List<Map<String, Object>> definitions() {
        Map<String, Object> asker = DocsTools.obj("type", "string", "description",
                "Slack id of the person asking; filled in by the calling application");
        Map<String, Object> issue = DocsTools.obj("type", "string", "maxLength", MAX_REF, "description",
                "Issue identifier (e.g. ENG-12) or its Linear link");
        Map<String, Object> card = DocsTools.obj("type", "string", "maxLength", MAX_REF, "description",
                "Card link (https://trello.com/c/...) or card id");
        Map<String, Object> strings = DocsTools.obj("type", "array", "items", DocsTools.obj("type", "string"),
                "maxItems", MAX_NAMES);
        return List.of(
                DocsTools.tool(LINEAR_GET, "Look up one Linear issue by identifier or link: its title, state (and "
                                + "state type), assignee, last update and due date. Read-only.",
                        DocsTools.obj("issue", issue, "asker_slack_id", asker), List.of("issue"), true),
                DocsTools.tool(LINEAR_UPDATE, "Change an existing Linear issue: its state (by name, e.g. Done), "
                                + "assignee (by email, or \"me\"), project (by name), priority (0 none, 1 urgent "
                                + "to 4 low), labels to add (by name) or due date. Give only what should change. Never changes the title or description "
                                + "and never removes labels. Changes Linear: only call it after the person has said "
                                + "what to change.",
                        DocsTools.obj("issue", issue,
                                "state", DocsTools.obj("type", "string", "description", "Workflow state name"),
                                "assignee_email", DocsTools.obj("type", "string", "description",
                                        "Email, or \"me\" for the person asking"),
                                "project", DocsTools.obj("type", "string", "description",
                                        "Project name or id to move the issue to"),
                                "priority", DocsTools.obj("type", "integer", "minimum", 0, "maximum", 4),
                                "labels_add", DocsTools.obj("type", "array", "items", DocsTools.obj("type", "string"),
                                        "maxItems", MAX_NAMES, "description", "Label names to add"),
                                "due_date", DocsTools.obj("type", "string", "description", "YYYY-MM-DD"),
                                "asker_slack_id", asker),
                        List.of("issue"), false),
                DocsTools.tool(LINEAR_COMMENT, "Add a comment (markdown) to a Linear issue. Changes Linear: only call "
                                + "it after the person has said what to write.",
                        DocsTools.obj("issue", issue,
                                "body", DocsTools.obj("type", "string", "maxLength", MAX_COMMENT),
                                "asker_slack_id", asker),
                        List.of("issue", "body"), false),
                DocsTools.tool(TRELLO_GET, "Look up one Trello card by link or id: its title, list, whether it is "
                                + "archived, due date and whether it is done, members and last activity. Read-only.",
                        DocsTools.obj("card", card, "asker_slack_id", asker), List.of("card"), true),
                DocsTools.tool(TRELLO_UPDATE, "Change an existing Trello card: move it to another list of its board "
                                + "(by name), add members (by email), set the due date or add labels (by name). Give "
                                + "only what should change. Never changes the title or description and never removes "
                                + "members or labels. Changes Trello: only call it after the person has said what to "
                                + "change.",
                        DocsTools.obj("card", card,
                                "list", DocsTools.obj("type", "string", "description", "List name or id on the card's board"),
                                "members_add", strings,
                                "due", DocsTools.obj("type", "string", "description",
                                        "ISO 8601 date (YYYY-MM-DD) or date-time"),
                                "labels_add", DocsTools.obj("type", "array", "items", DocsTools.obj("type", "string"),
                                        "maxItems", MAX_NAMES, "description", "Label names to add"),
                                "asker_slack_id", asker),
                        List.of("card"), false),
                DocsTools.tool(TRELLO_COMMENT, "Add a comment to a Trello card. Changes Trello: only call it after "
                                + "the person has said what to write.",
                        DocsTools.obj("card", card,
                                "text", DocsTools.obj("type", "string", "maxLength", MAX_COMMENT),
                                "asker_slack_id", asker),
                        List.of("card", "text"), false));
    }

    DocsTools.Outcome call(long tenantId, String name, JsonObject args) {
        return call(tenantId, name, args, null);
    }

    /** {@code who}: the verified caller, for "me" as the assignee (SMA-234); may be null. */
    DocsTools.Outcome call(long tenantId, String name, JsonObject args, com.tools0.zer0.Zer0Tokens.Identity who) {
        if (!NAMES.contains(name)) {
            return DocsTools.Outcome.fail("Unknown tool: " + name);
        }
        DocsTools.onlyDeclared(definitions(), name, args);
        try {
            return switch (name) {
                case LINEAR_GET -> linearGet(tenantId, args);
                case LINEAR_UPDATE -> linearUpdate(tenantId, args, who);
                case LINEAR_COMMENT -> linearComment(tenantId, args);
                case TRELLO_GET -> trelloGet(tenantId, args);
                case TRELLO_UPDATE -> trelloUpdate(tenantId, args);
                default -> trelloComment(tenantId, args);
            };
        } catch (ToolActions.NotConnected | SourceAccessException e) {
            return DocsTools.Outcome.fail(e.getMessage());
        } catch (Refused e) {
            return DocsTools.Outcome.fail(e.code, e.getMessage());
        } catch (IOException e) {
            boolean isLinear = name.startsWith("linear");
            log.warn("Tracker tool {} failed for tenant {}: {}", name, tenantId, e.getClass().getSimpleName());
            if (!isLinear && HttpTrelloClient.NOT_FOUND.equals(e.getMessage())) {
                return DocsTools.Outcome.fail(NOT_FOUND, "Trello has no card with that link or id that tools0 can see.");
            }
            return DocsTools.Outcome.fail((isLinear ? "Linear" : "Trello") + " did not accept the request: "
                    + e.getMessage());
        }
    }

    // ---- Linear ----

    private String linearKey(long tenantId) throws IOException {
        if (linearConnection.credential(tenantId).isEmpty()) {
            throw new ToolActions.NotConnected("Linear");
        }
        return linearConnection.apiKey(tenantId);
    }

    /** The issue, or a not_found outcome (as an exception, so callers stay linear). */
    private LinearClient.IssueInfo issue(String key, String identifier) throws IOException {
        Optional<LinearClient.IssueInfo> found = linear.issue(key, identifier);
        if (found.isEmpty()) {
            throw new Refused(NOT_FOUND, "Linear has no issue " + identifier + " that tools0 can see.");
        }
        return found.get();
    }

    private DocsTools.Outcome linearGet(long tenantId, JsonObject args) throws IOException {
        String key = linearKey(tenantId);
        LinearClient.IssueInfo i = issue(key, linearIdentifier(DocsTools.requiredText(args, "issue", MAX_REF)));
        return DocsTools.Outcome.ok(DocsTools.obj("identifier", i.identifier(), "title", i.title(), "url", i.url(),
                "state", i.state(), "state_type", i.stateType(), "assignee_email", i.assigneeEmail(),
                "updated_at", i.updatedAt() == null ? null : i.updatedAt().toString(), "due_date", i.dueDate()));
    }

    private DocsTools.Outcome linearUpdate(long tenantId, JsonObject args, com.tools0.zer0.Zer0Tokens.Identity who)
            throws IOException {
        String identifier = linearIdentifier(DocsTools.requiredText(args, "issue", MAX_REF));
        String stateName = optional(args, "state", 200);
        String assignee = ToolActions.me(optional(args, "assignee_email", 320), who);
        String projectRef = optional(args, "project", 200);
        Integer priority = null;
        if (args.has("priority") && !args.get("priority").isJsonNull()) {
            priority = DocsTools.integer(args, "priority", -1);
            if (priority < 0 || priority > 4) {
                throw new DocsTools.BadArgument("priority must be 0 (none), 1 (urgent), 2, 3 or 4 (low)");
            }
        }
        List<String> labelNames = names(args, "labels_add");
        String due = optional(args, "due_date", 10);
        if (due != null) {
            try {
                due = LocalDate.parse(due).toString();
            } catch (DateTimeParseException e) {
                throw new DocsTools.BadArgument("due_date must be YYYY-MM-DD");
            }
        }
        if (stateName == null && assignee == null && priority == null && labelNames.isEmpty() && due == null
                && projectRef == null) {
            throw new DocsTools.BadArgument("Nothing to change: give state, assignee_email, priority, labels_add, "
                    + "due_date or project");
        }
        String key = linearKey(tenantId);
        LinearClient.IssueInfo current = issue(key, identifier);
        String stateId = null;
        if (stateName != null) {
            List<LinearClient.WorkflowState> states = linear.states(key, current.teamId());
            Optional<LinearClient.WorkflowState> state = ToolActions.match(states, stateName,
                    LinearClient.WorkflowState::id, LinearClient.WorkflowState::name);
            if (state.isEmpty()) {
                return DocsTools.Outcome.fail("Linear has no state '" + stateName + "' for " + identifier
                        + ". States: " + join(states.stream().map(LinearClient.WorkflowState::name).toList()) + ".");
            }
            stateId = state.get().id();
        }
        String assigneeId = null;
        if (assignee != null) {
            if (!EMAIL.matcher(assignee).matches()) {
                throw new DocsTools.BadArgument("assignee_email must be an email address");
            }
            Optional<String> user = linear.userIdByEmail(key, assignee);
            if (user.isEmpty()) {
                return DocsTools.Outcome.fail("No Linear member has the email " + assignee + ".");
            }
            assigneeId = user.get();
        }
        List<String> labelIds = new ArrayList<>();
        if (!labelNames.isEmpty()) {
            List<LinearClient.Label> labels = linear.labels(key, current.teamId());
            for (String wanted : labelNames) {
                Optional<LinearClient.Label> label = ToolActions.match(labels, wanted, LinearClient.Label::id,
                        LinearClient.Label::name);
                if (label.isEmpty()) {
                    return DocsTools.Outcome.fail("Linear has no label '" + wanted + "' for " + identifier
                            + ". Labels: " + join(labels.stream().map(LinearClient.Label::name).toList()) + ".");
                }
                labelIds.add(label.get().id());
            }
        }
        String projectId = null;
        if (projectRef != null) {
            Optional<LinearClient.Project> project = ToolActions.project(linear, key, List.of(current.teamId()),
                    projectRef);
            if (project.isEmpty()) {
                return DocsTools.Outcome.fail("No Linear project matches '" + projectRef + "' for " + identifier
                        + ". Use linear_list_projects.");
            }
            projectId = project.get().id();
        }
        LinearClient.IssueInfo updated = linear.updateIssue(key, current.id(),
                new LinearClient.IssueChange(stateId, assigneeId, priority, labelIds, due, projectId));
        log.info("Linear issue {} updated for tenant {} over MCP", updated.identifier(), tenantId);
        return DocsTools.Outcome.ok(DocsTools.obj("identifier", updated.identifier(), "url", updated.url(),
                "title", updated.title(), "state", updated.state(), "project", updated.projectName()));
    }

    private DocsTools.Outcome linearComment(long tenantId, JsonObject args) throws IOException {
        String identifier = linearIdentifier(DocsTools.requiredText(args, "issue", MAX_REF));
        String body = DocsTools.requiredText(args, "body", MAX_COMMENT);
        String key = linearKey(tenantId);
        LinearClient.IssueInfo issue = issue(key, identifier);
        String url = linear.comment(key, issue.id(), body);
        log.info("Linear comment added to {} for tenant {} over MCP", issue.identifier(), tenantId);
        return DocsTools.Outcome.ok(DocsTools.obj("identifier", issue.identifier(),
                "url", url == null ? issue.url() : url));
    }

    // ---- Trello ----

    private TrelloConnection.Credentials trelloCredentials(long tenantId) throws IOException {
        if (trelloConnection.credential(tenantId).isEmpty()) {
            throw new ToolActions.NotConnected("Trello");
        }
        return trelloConnection.credentials(tenantId);
    }

    private DocsTools.Outcome trelloGet(long tenantId, JsonObject args) throws IOException {
        String ref = trelloCard(DocsTools.requiredText(args, "card", MAX_REF));
        TrelloConnection.Credentials c = trelloCredentials(tenantId);
        TrelloClient.CardInfo card = trello.card(c.key(), c.token(), ref);
        List<String> emails = card.members().stream().map(TrelloClient.Member::email)
                .filter(e -> e != null && !e.isBlank()).toList();
        List<String> names = card.members().stream()
                .map(m -> m.fullName() != null && !m.fullName().isBlank() ? m.fullName() : m.username()).toList();
        return DocsTools.Outcome.ok(DocsTools.obj("title", card.name(), "url", card.url(), "list", card.listName(),
                "closed", card.closed(), "due", card.due() == null ? null : card.due().toString(),
                "due_complete", card.dueComplete(), "member_emails", emails, "members", names,
                "last_activity", card.lastActivity() == null ? null : card.lastActivity().toString()));
    }

    private DocsTools.Outcome trelloUpdate(long tenantId, JsonObject args) throws IOException {
        String ref = trelloCard(DocsTools.requiredText(args, "card", MAX_REF));
        String listRef = optional(args, "list", 200);
        List<String> emails = names(args, "members_add");
        String due = due(optional(args, "due", 40));
        List<String> labelNames = names(args, "labels_add");
        if (listRef == null && emails.isEmpty() && due == null && labelNames.isEmpty()) {
            throw new DocsTools.BadArgument("Nothing to change: give list, members_add, due or labels_add");
        }
        for (String email : emails) {
            if (!EMAIL.matcher(email).matches()) {
                throw new DocsTools.BadArgument("members_add must be email addresses; '" + email + "' is not one");
            }
        }
        TrelloConnection.Credentials c = trelloCredentials(tenantId);
        TrelloClient.CardInfo card = trello.card(c.key(), c.token(), ref);

        // Resolve every name first: a name that matches nothing changes nothing.
        String listId = null;
        if (listRef != null) {
            List<TrelloClient.BoardList> lists = trello.lists(c.key(), c.token(), card.boardId());
            Optional<TrelloClient.BoardList> list = ToolActions.match(lists, listRef, TrelloClient.BoardList::id,
                    TrelloClient.BoardList::name);
            if (list.isEmpty()) {
                return DocsTools.Outcome.fail("The card's board has no list '" + listRef + "'. Lists: "
                        + join(lists.stream().map(TrelloClient.BoardList::name).toList()) + ".");
            }
            listId = list.get().id().equals(card.listId()) ? null : list.get().id();
        }
        Set<String> memberIds = new LinkedHashSet<>();
        if (!emails.isEmpty()) {
            List<TrelloClient.Member> boardMembers = trello.boardMembers(c.key(), c.token(), card.boardId());
            for (String email : emails) {
                Optional<String> member = member(c, card.boardId(), boardMembers, email);
                if (member.isEmpty()) {
                    return DocsTools.Outcome.fail("No member of the card's board has the email " + email
                            + " (or Trello does not show it to tools0).");
                }
                memberIds.add(member.get());
            }
            card.members().forEach(m -> memberIds.remove(m.id()));
        }
        Set<String> labelIds = new LinkedHashSet<>();
        if (!labelNames.isEmpty()) {
            List<TrelloClient.Label> labels = trello.boardLabels(c.key(), c.token(), card.boardId());
            for (String wanted : labelNames) {
                Optional<TrelloClient.Label> label = ToolActions.match(labels, wanted, TrelloClient.Label::id,
                        TrelloClient.Label::name);
                if (label.isEmpty()) {
                    return DocsTools.Outcome.fail("The card's board has no label '" + wanted + "'. Labels: "
                            + join(labels.stream().map(TrelloClient.Label::name)
                                    .filter(n -> n != null && !n.isBlank()).toList()) + ".");
                }
                labelIds.add(label.get().id());
            }
            labelIds.removeAll(card.labelIds());
        }
        trello.updateCard(c.key(), c.token(), card.id(), listId, due);
        for (String memberId : memberIds) {
            trello.addMember(c.key(), c.token(), card.id(), memberId);
        }
        for (String labelId : labelIds) {
            trello.addLabel(c.key(), c.token(), card.id(), labelId);
        }
        log.info("Trello card {} updated for tenant {} over MCP", card.id(), tenantId);
        return DocsTools.Outcome.ok(DocsTools.obj("title", card.name(), "url", card.url()));
    }

    /** A board member with this email: by the email Trello shows, else Trello's member search on that board. */
    private Optional<String> member(TrelloConnection.Credentials c, String boardId,
                                    List<TrelloClient.Member> boardMembers, String email) throws IOException {
        for (TrelloClient.Member m : boardMembers) {
            if (m.email() != null && m.email().equalsIgnoreCase(email)) {
                return Optional.of(m.id());
            }
        }
        Set<String> onBoard = new LinkedHashSet<>();
        boardMembers.forEach(m -> onBoard.add(m.id()));
        List<TrelloClient.Member> hits = trello.searchMembers(c.key(), c.token(), email, boardId).stream()
                .filter(m -> onBoard.contains(m.id())).toList();
        return hits.size() == 1 ? Optional.of(hits.get(0).id()) : Optional.empty();
    }

    private DocsTools.Outcome trelloComment(long tenantId, JsonObject args) throws IOException {
        String ref = trelloCard(DocsTools.requiredText(args, "card", MAX_REF));
        String text = DocsTools.requiredText(args, "text", MAX_COMMENT);
        TrelloConnection.Credentials c = trelloCredentials(tenantId);
        TrelloClient.CardInfo card = trello.card(c.key(), c.token(), ref);
        trello.comment(c.key(), c.token(), card.id(), text);
        log.info("Trello comment added to card {} for tenant {} over MCP", card.id(), tenantId);
        return DocsTools.Outcome.ok(DocsTools.obj("title", card.name(), "url", card.url()));
    }

    // ---- arguments ----

    /** A refusal with a machine-readable code, turned into an outcome by {@link #call}. */
    static final class Refused extends IOException {
        final String code;

        Refused(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** ENG-12, or the identifier in a Linear issue link. Always upper case. */
    static String linearIdentifier(String ref) {
        String v = ref.strip();
        if (LINEAR_ID.matcher(v).matches()) {
            return v.toUpperCase(Locale.ROOT);
        }
        if (v.startsWith("https://linear.app/")) {
            Matcher m = LINEAR_URL.matcher(v);
            if (m.find()) {
                return m.group(1).toUpperCase(Locale.ROOT);
            }
        }
        throw new DocsTools.BadArgument("issue must be an identifier like ENG-12 or a Linear issue link");
    }

    /** A card id or short link, or the short link in a card link. */
    static String trelloCard(String ref) {
        String v = ref.strip();
        if (TRELLO_ID.matcher(v).matches()) {
            return v;
        }
        Matcher m = TRELLO_URL.matcher(v);
        if (m.find()) {
            return m.group(1);
        }
        throw new DocsTools.BadArgument("card must be a Trello card link (https://trello.com/c/...) or a card id");
    }

    /**
     * A Trello due date: a date alone is that day at 12:00 UTC (the same calendar day almost everywhere); a date-time
     * is kept as the instant it names.
     */
    static String due(String value) {
        if (value == null) {
            return null;
        }
        try {
            return LocalDate.parse(value).atTime(12, 0).toInstant(ZoneOffset.UTC).toString();
        } catch (DateTimeParseException e) {
            // not a date alone
        }
        try {
            return OffsetDateTime.parse(value).toInstant().toString();
        } catch (DateTimeParseException e) {
            // not a date-time with an offset
        }
        try {
            return Instant.parse(value).toString();
        } catch (DateTimeParseException e) {
            throw new DocsTools.BadArgument("due must be an ISO 8601 date (YYYY-MM-DD) or date-time");
        }
    }

    private static String optional(JsonObject args, String field, int max) {
        String v = DocsTools.text(args, field);
        if (v == null || v.isBlank()) {
            return null;
        }
        if (v.length() > max) {
            throw new DocsTools.BadArgument(field + " is longer than " + max + " characters");
        }
        return v.strip();
    }

    /** A list of short strings; missing or empty: an empty list. */
    private static List<String> names(JsonObject args, String field) {
        JsonElement e = args.get(field);
        if (e == null || e.isJsonNull()) {
            return List.of();
        }
        if (!(e instanceof JsonArray array)) {
            throw new DocsTools.BadArgument(field + " must be a list of strings");
        }
        if (array.size() > MAX_NAMES) {
            throw new DocsTools.BadArgument(field + " has more than " + MAX_NAMES + " entries");
        }
        List<String> out = new ArrayList<>();
        for (JsonElement item : array) {
            if (!item.isJsonPrimitive() || item.getAsString().isBlank() || item.getAsString().length() > 200) {
                throw new DocsTools.BadArgument(field + " must be a list of non-empty strings");
            }
            out.add(item.getAsString().strip());
        }
        return out;
    }

    private static String join(List<String> names) {
        List<String> shown = names.stream().filter(n -> n != null && !n.isBlank()).limit(30).toList();
        return shown.isEmpty() ? "none" : String.join(", ", shown);
    }
}
