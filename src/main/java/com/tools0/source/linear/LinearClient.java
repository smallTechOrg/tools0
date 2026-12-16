package com.tools0.source.linear;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

/**
 * The network edge to Linear. Every call takes the API key explicitly, so a key can be tested
 * before it is stored. Throws {@link com.tools0.source.SourceAccessException} when Linear rejects
 * the key. Its writes are {@link #createIssue}, {@link #updateIssue} and {@link #comment}; everything else reads.
 */
public interface LinearClient {

    /** Who the key belongs to: the user and the workspace (organization) they are in. */
    record Viewer(String userName, String workspaceName) {}

    record Comment(String authorName, String body, Instant createdAt) {}

    record Issue(
            String id,
            String identifier,
            String title,
            String description,
            String state,
            String priority,
            String assigneeName,
            String assigneeEmail,
            String creatorName,
            String creatorEmail,
            List<String> labels,
            String project,
            String cycle,
            String dueDate,
            Instant createdAt,
            Instant updatedAt,
            String url,
            String parentIdentifier,
            List<Comment> comments) {}

    record Project(
            String id,
            String name,
            String description,
            String state,
            String leadName,
            String leadEmail,
            String targetDate,
            String url,
            Instant updatedAt) {}

    record Doc(
            String id,
            String title,
            String content,
            String projectId,
            String projectName,
            String creatorName,
            String url,
            Instant updatedAt) {}

    /** An item that was just created. */
    record Created(String identifier, String url) {}

    /** One issue as the MCP tools show it. {@code stateType}: backlog, unstarted, started, completed or canceled. */
    record IssueInfo(
            String id,
            String identifier,
            String title,
            String url,
            String state,
            String stateType,
            String assigneeEmail,
            Instant updatedAt,
            String dueDate,
            String teamId,
            String projectName,
            Integer priority) {

        public IssueInfo(String id, String identifier, String title, String url, String state, String stateType,
                String assigneeEmail, Instant updatedAt, String dueDate, String teamId) {
            this(id, identifier, title, url, state, stateType, assigneeEmail, updatedAt, dueDate, teamId, null, null);
        }
    }

    /**
     * Which issues to list (SMA-234); null fields do not filter. {@code assigneeEmail}: whose issues. {@code open}:
     * true for issues not completed or canceled, false for only those, null for both. {@code updatedSince}: changed on
     * or after this instant.
     */
    record IssueFilter(String teamId, String projectId, String assigneeEmail, Boolean open, Instant updatedSince) {}

    /** A workflow state of a team. */
    record WorkflowState(String id, String name, String type) {}

    record Label(String id, String name) {}

    /**
     * What to change on an issue; null fields stay as they are. {@code addLabelIds} are added to the issue's labels
     * (none removed). {@code dueDate} is YYYY-MM-DD.
     */
    record IssueChange(String stateId, String assigneeId, Integer priority, List<String> addLabelIds,
                       String dueDate, String projectId) {

        public IssueChange(String stateId, String assigneeId, Integer priority, List<String> addLabelIds,
                String dueDate) {
            this(stateId, assigneeId, priority, addLabelIds, dueDate, null);
        }
    }

    Viewer viewer(String apiKey) throws IOException;

    List<LinearTeam> teams(String apiKey) throws IOException;

    /** Every non-archived issue of the team, with its first comments. */
    List<Issue> issues(String apiKey, String teamId) throws IOException;

    /** Projects that belong to any of the teams. */
    List<Project> projects(String apiKey, List<String> teamIds) throws IOException;

    /** Every document in the workspace; the caller keeps those of projects it indexes. */
    List<Doc> documents(String apiKey) throws IOException;

    /** How many non-archived issues the team has; stops counting at {@code cap} and returns {@code cap}. */
    int countIssues(String apiKey, String teamId, int cap) throws IOException;

    /** Creates an issue. {@code priority} is Linear's number (1 urgent to 4 low, 0 none), or null to leave it unset. */
    Created createIssue(String apiKey, String teamId, String title, String description, Integer priority)
            throws IOException;

    /**
     * Creates an issue in a project and/or for an assignee (SMA-234); null leaves either unset. Clients that only
     * support the plain form refuse anything else.
     */
    default Created createIssue(String apiKey, String teamId, String title, String description, Integer priority,
            String projectId, String assigneeId) throws IOException {
        if (projectId != null || assigneeId != null) {
            throw new UnsupportedOperationException("project and assignee are not supported by this client");
        }
        return createIssue(apiKey, teamId, title, description, priority);
    }

    /** Issues matching the filter, most recently updated first, at most {@code limit}. */
    default List<IssueInfo> listIssues(String apiKey, IssueFilter filter, int limit) throws IOException {
        throw new UnsupportedOperationException("listing issues is not supported by this client");
    }

    /** The issue with this identifier (e.g. ENG-12), or empty when there is none the key can see. */
    java.util.Optional<IssueInfo> issue(String apiKey, String identifier) throws IOException;

    /** The workflow states of a team. */
    List<WorkflowState> states(String apiKey, String teamId) throws IOException;

    /** The id of the workspace member with this email (ignoring case), or empty. */
    java.util.Optional<String> userIdByEmail(String apiKey, String email) throws IOException;

    /** The labels an issue of the team can have: the team's own and the workspace's. */
    List<Label> labels(String apiKey, String teamId) throws IOException;

    /** Changes an issue (by its id) and returns it as it is afterwards. */
    IssueInfo updateIssue(String apiKey, String issueId, IssueChange change) throws IOException;

    /** Adds a comment (markdown) to an issue, by its id. Returns the comment's URL. */
    String comment(String apiKey, String issueId, String body) throws IOException;
}
