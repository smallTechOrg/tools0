package com.tools0.source.linear;

import com.tools0.source.SourceAccessException;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** An in-memory Linear. Records every key it is called with and every issue it is asked to create. */
public class FakeLinearClient implements LinearClient {

    public record CreateCall(String apiKey, String teamId, String title, String description, Integer priority,
            String projectId, String assigneeId) {

        public CreateCall(String apiKey, String teamId, String title, String description, Integer priority) {
            this(apiKey, teamId, title, description, priority, null, null);
        }
    }

    /** The filters {@link #listIssues} was called with. */
    public final List<IssueFilter> listFilters = new CopyOnWriteArrayList<>();

    public static final String GOOD_KEY = "lin_api_good_key_123";

    public volatile Viewer viewer = new Viewer("Asha Rao", "Acme");
    public final List<LinearTeam> teams = new CopyOnWriteArrayList<>(List.of(
            new LinearTeam("team-eng", "ENG", "Engineering"), new LinearTeam("team-ops", "OPS", "Operations")));
    public final Map<String, List<Issue>> issuesByTeam = new LinkedHashMap<>();
    public final List<Project> projects = new CopyOnWriteArrayList<>();
    public final List<Doc> docs = new CopyOnWriteArrayList<>();
    public final List<String> keysSeen = new CopyOnWriteArrayList<>();
    public final List<CreateCall> creates = new CopyOnWriteArrayList<>();
    /** Thrown by every read when set. */
    public volatile IOException readFailure;
    public volatile IOException createFailure;
    public volatile Created createResult = new Created("ENG-99", "https://linear.app/acme/issue/ENG-99");
    /** When not null, any other key is rejected. */
    public volatile String acceptedKey;

    /** Back to the state of a new fake. */
    public void reset() {
        viewer = new Viewer("Asha Rao", "Acme");
        teams.clear();
        teams.addAll(List.of(new LinearTeam("team-eng", "ENG", "Engineering"),
                new LinearTeam("team-ops", "OPS", "Operations")));
        issuesByTeam.clear();
        projects.clear();
        docs.clear();
        keysSeen.clear();
        creates.clear();
        listFilters.clear();
        readFailure = null;
        createFailure = null;
        createResult = new Created("ENG-99", "https://linear.app/acme/issue/ENG-99");
        acceptedKey = null;
        issueInfos.clear();
        statesByTeam.clear();
        userIds.clear();
        labelsByTeam.clear();
        updates.clear();
        comments.clear();
    }

    private void check(String apiKey) throws IOException {
        keysSeen.add(apiKey);
        if (acceptedKey != null && !acceptedKey.equals(apiKey)) {
            throw new SourceAccessException(HttpLinearClient.REJECTED);
        }
        if (readFailure != null) {
            throw readFailure;
        }
    }

    @Override
    public Viewer viewer(String apiKey) throws IOException {
        check(apiKey);
        return viewer;
    }

    @Override
    public List<LinearTeam> teams(String apiKey) throws IOException {
        check(apiKey);
        return List.copyOf(teams);
    }

    @Override
    public List<Issue> issues(String apiKey, String teamId) throws IOException {
        check(apiKey);
        return List.copyOf(issuesByTeam.getOrDefault(teamId, List.of()));
    }

    @Override
    public List<Project> projects(String apiKey, List<String> teamIds) throws IOException {
        check(apiKey);
        return List.copyOf(projects);
    }

    @Override
    public List<Doc> documents(String apiKey) throws IOException {
        check(apiKey);
        return List.copyOf(docs);
    }

    @Override
    public int countIssues(String apiKey, String teamId, int cap) throws IOException {
        check(apiKey);
        return Math.min(cap, issuesByTeam.getOrDefault(teamId, List.of()).size());
    }

    @Override
    public Created createIssue(String apiKey, String teamId, String title, String description, Integer priority)
            throws IOException {
        return createIssue(apiKey, teamId, title, description, priority, null, null);
    }

    @Override
    public Created createIssue(String apiKey, String teamId, String title, String description, Integer priority,
            String projectId, String assigneeId) throws IOException {
        keysSeen.add(apiKey);
        creates.add(new CreateCall(apiKey, teamId, title, description, priority, projectId, assigneeId));
        if (createFailure != null) {
            throw createFailure;
        }
        return createResult;
    }

    /** Issues from {@link #issueInfos} whose assignee and team match the filter (state and dates are not checked). */
    @Override
    public List<IssueInfo> listIssues(String apiKey, IssueFilter filter, int limit) throws IOException {
        keysSeen.add(apiKey);
        listFilters.add(filter);
        return issueInfos.values().stream()
                .filter(i -> filter.assigneeEmail() == null || filter.assigneeEmail().equalsIgnoreCase(i.assigneeEmail()))
                .filter(i -> filter.teamId() == null || filter.teamId().equals(i.teamId()))
                .limit(limit).toList();
    }

    /** Issues {@link #issue(String, String)} finds, by identifier. */
    public final Map<String, IssueInfo> issueInfos = new LinkedHashMap<>();
    public final Map<String, List<WorkflowState>> statesByTeam = new LinkedHashMap<>();
    public final Map<String, String> userIds = new LinkedHashMap<>();
    public final Map<String, List<Label>> labelsByTeam = new LinkedHashMap<>();
    public record UpdateCall(String apiKey, String issueId, IssueChange change) {}
    public record CommentCall(String apiKey, String issueId, String body) {}
    public final List<UpdateCall> updates = new CopyOnWriteArrayList<>();
    public final List<CommentCall> comments = new CopyOnWriteArrayList<>();

    @Override
    public java.util.Optional<IssueInfo> issue(String apiKey, String identifier) throws IOException {
        check(apiKey);
        return java.util.Optional.ofNullable(issueInfos.get(identifier));
    }

    @Override
    public List<WorkflowState> states(String apiKey, String teamId) throws IOException {
        check(apiKey);
        return List.copyOf(statesByTeam.getOrDefault(teamId, List.of()));
    }

    @Override
    public java.util.Optional<String> userIdByEmail(String apiKey, String email) throws IOException {
        check(apiKey);
        return java.util.Optional.ofNullable(userIds.get(email.toLowerCase()));
    }

    @Override
    public List<Label> labels(String apiKey, String teamId) throws IOException {
        check(apiKey);
        return List.copyOf(labelsByTeam.getOrDefault(teamId, List.of()));
    }

    @Override
    public IssueInfo updateIssue(String apiKey, String issueId, IssueChange change) throws IOException {
        keysSeen.add(apiKey);
        updates.add(new UpdateCall(apiKey, issueId, change));
        IssueInfo before = issueInfos.values().stream().filter(i -> i.id().equals(issueId)).findFirst()
                .orElseThrow(() -> new IOException("Linear returned an error: Entity not found"));
        String state = before.state();
        String type = before.stateType();
        if (change.stateId() != null) {
            WorkflowState s = statesByTeam.getOrDefault(before.teamId(), List.of()).stream()
                    .filter(x -> x.id().equals(change.stateId())).findFirst().orElseThrow();
            state = s.name();
            type = s.type();
        }
        IssueInfo after = new IssueInfo(before.id(), before.identifier(), before.title(), before.url(), state, type,
                before.assigneeEmail(), Instant.now(), change.dueDate() != null ? change.dueDate() : before.dueDate(),
                before.teamId());
        issueInfos.put(after.identifier(), after);
        return after;
    }

    @Override
    public String comment(String apiKey, String issueId, String body) throws IOException {
        keysSeen.add(apiKey);
        comments.add(new CommentCall(apiKey, issueId, body));
        return "https://linear.app/acme/issue/ENG-12#comment-" + comments.size();
    }

    /** An issue with plain defaults; use the record's wither-free constructor for anything special. */
    public static Issue issue(String id, String identifier, String title, Instant updatedAt) {
        return new Issue(id, identifier, title, "Details of " + title, "In Progress", "High", "Priya Nair",
                "priya@example.com", "Marco Diaz", "marco@example.com", List.of("backend"), "Launch", "Cycle 4",
                "2026-04-01", Instant.parse("2026-03-01T09:00:00Z"), updatedAt,
                "https://linear.app/acme/issue/" + identifier, null,
                new ArrayList<>(List.of(new Comment("Marco Diaz", "Looks good to me", Instant.parse("2026-03-02T10:00:00Z")))));
    }

    public static Project project(String id, String name, Instant updatedAt) {
        return new Project(id, name, "About " + name, "started", "Priya Nair", "priya@example.com", "2026-06-30",
                "https://linear.app/acme/project/" + id, updatedAt);
    }

    public static Doc doc(String id, String title, String projectId, Instant updatedAt) {
        return new Doc(id, title, "Content of " + title, projectId, "Launch", "Asha Rao",
                "https://linear.app/acme/document/" + id, updatedAt);
    }
}
