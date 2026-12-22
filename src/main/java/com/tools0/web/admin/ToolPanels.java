package com.tools0.web.admin;

import com.tools0.knowledge.DocumentStore;
import com.tools0.source.Source;
import com.tools0.source.SourceAccessException;
import com.tools0.source.SourceCredential;
import com.tools0.source.SyncRun;
import com.tools0.source.SyncRunRepository;
import com.tools0.source.SyncService;
import com.tools0.source.grain.GrainConnection;
import com.tools0.source.grain.GrainConnector;
import com.tools0.source.linear.LinearClient;
import com.tools0.source.linear.LinearConnection;
import com.tools0.source.linear.LinearTeam;
import com.tools0.source.trello.TrelloAccess;
import com.tools0.source.trello.TrelloBoard;
import com.tools0.source.trello.TrelloConnection;
import com.tools0.source.trello.TrelloSession;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.ui.Model;

/**
 * What the Sources page shows for Linear and Trello: connection state, the teams or boards to
 * choose from (asked of the tool, then remembered briefly because the page reloads itself during
 * a sync), the sync log, and how many documents each source kind has. Trello comes from Zer0
 * (SMA-219): its section shows the Trello account Zer0 lends, or Zer0's refusal.
 */
@Component
public class ToolPanels {

    public static final String LINEAR = "linear";
    public static final String TRELLO = "trello";
    public static final String GRAIN = "grain";

    /** A team or board in the checklist. */
    public record Choice(String id, String label, boolean checked) {}

    /**
     * One tool's section. {@code state} is setup (cannot store a secret yet), disconnected, connected, or zer0
     * (Trello: borrowed from Zer0; {@code account} is what Zer0 reports, {@code listError} Zer0's refusal).
     * {@code choices} is null when the tool could not be asked; see {@code listError}.
     */
    public record Panel(String id, String title, String state, String account, boolean confirmDisconnect,
                        boolean syncRunning, long documents, List<Choice> choices, String listError,
                        List<SourcesController.RunRow> runs) {}

    /** One row of the "documents indexed" table. */
    public record KindCount(String label, long documents) {}

    private static final Logger log = LoggerFactory.getLogger(ToolPanels.class);
    private static final Duration KEEP = Duration.ofMinutes(2);
    private static final int RECENT_RUNS = 5;
    private static final Map<String, String> KIND_LABELS = Map.of(
            "GOOGLE_DRIVE", "Google Drive", "LINEAR", "Linear", "TRELLO", "Trello", "SLACK", "Slack history",
            "GRAIN", "Grain", "GMAIL", "Gmail", "FIGMA", "Figma");

    private record Cached<T>(List<T> items, Instant at) {}

    private final LinearConnection linear;
    private final LinearClient linearClient;
    private final TrelloConnection trello;
    private final TrelloAccess trelloAccess;
    private final GrainConnection grain;
    private final GrainConnector grainConnector;
    private final SyncService syncService;
    private final SyncRunRepository runs;
    private final DocumentStore documents;
    private final Map<Long, Cached<LinearTeam>> teamCache = new ConcurrentHashMap<>();
    private final Map<Long, Cached<TrelloBoard>> boardCache = new ConcurrentHashMap<>();

    public ToolPanels(LinearConnection linear, LinearClient linearClient, TrelloConnection trello,
                      TrelloAccess trelloAccess, GrainConnection grain, GrainConnector grainConnector, SyncService syncService, SyncRunRepository runs,
                      DocumentStore documents) {
        this.linear = linear;
        this.linearClient = linearClient;
        this.trello = trello;
        this.trelloAccess = trelloAccess;
        this.grain = grain;
        this.grainConnector = grainConnector;
        this.syncService = syncService;
        this.runs = runs;
        this.documents = documents;
    }

    /** Puts the Linear and Trello sections and the per-kind counts into the page model. */
    public void addTo(Model model, long tenantId, String confirmDisconnect) {
        model.addAttribute("linear", linearPanel(tenantId, LINEAR.equals(confirmDisconnect)));
        model.addAttribute("trello", trelloPanel(tenantId));
        model.addAttribute("grain", grainPanel(tenantId, GRAIN.equals(confirmDisconnect)));
        model.addAttribute("grainDays", grainConnector.historyDays());
        List<KindCount> counts = new ArrayList<>();
        documents.countsByKind(tenantId).forEach((kind, n) -> counts.add(new KindCount(
                KIND_LABELS.getOrDefault(kind, kind), n)));
        model.addAttribute("kindCounts", counts);
    }

    /** The teams Linear lists for the key, remembered for a couple of minutes. */
    List<LinearTeam> availableTeams(long tenantId) throws IOException {
        Cached<LinearTeam> cached = teamCache.get(tenantId);
        if (cached != null && cached.at().plus(KEEP).isAfter(Instant.now())) {
            return cached.items();
        }
        List<LinearTeam> teams = linearClient.teams(linear.apiKey(tenantId));
        teamCache.put(tenantId, new Cached<>(teams, Instant.now()));
        return teams;
    }

    /** The open boards Trello lists for the credential Zer0 lends, remembered for a couple of minutes. */
    List<TrelloBoard> availableBoards(long tenantId) throws IOException {
        return availableBoards(tenantId, null);
    }

    private List<TrelloBoard> availableBoards(long tenantId, TrelloSession session) throws IOException {
        Cached<TrelloBoard> cached = boardCache.get(tenantId);
        if (cached != null && cached.at().plus(KEEP).isAfter(Instant.now())) {
            return cached.items();
        }
        List<TrelloBoard> boards = (session == null ? trelloAccess.forTenant(tenantId) : session).boards();
        boardCache.put(tenantId, new Cached<>(boards, Instant.now()));
        return boards;
    }

    void forget(long tenantId) {
        teamCache.remove(tenantId);
        boardCache.remove(tenantId);
    }

    private Panel linearPanel(long tenantId, boolean confirm) {
        String title = "Linear";
        if (!linear.canStoreSecrets()) {
            return new Panel(LINEAR, title, "setup", null, false, false, 0, null, null, List.of());
        }
        Optional<SourceCredential> credential = linear.credential(tenantId);
        if (credential.isEmpty()) {
            return new Panel(LINEAR, title, "disconnected", null, false, false, 0, null, null, List.of());
        }
        long sourceId = credential.get().sourceId();
        List<Choice> choices = null;
        String error = null;
        try {
            Set<String> chosen = linear.teams(tenantId).stream().map(LinearTeam::id).collect(Collectors.toSet());
            choices = availableTeams(tenantId).stream()
                    .map(t -> new Choice(t.id(), t.name() + " (" + t.key() + ")", chosen.contains(t.id()))).toList();
        } catch (IOException | RuntimeException e) {
            error = describe("Linear", e);
        }
        return connected(LINEAR, title, credential.get(), sourceId, confirm, choices, error);
    }

    /** Trello comes from Zer0: no key to connect, only the boards to choose and the sync log. */
    private Panel trelloPanel(long tenantId) {
        String account = null;
        List<Choice> choices = null;
        String error = null;
        try {
            TrelloSession session = trelloAccess.forTenant(tenantId);
            account = session.account();
            Set<String> chosen = trello.boards(tenantId).stream().map(TrelloBoard::id).collect(Collectors.toSet());
            choices = availableBoards(tenantId, session).stream()
                    .map(b -> new Choice(b.id(), b.name(), chosen.contains(b.id()))).toList();
        } catch (IOException | RuntimeException e) {
            error = describe("Trello", e);
        }
        Optional<Source> source = trello.source(tenantId);
        boolean running = false;
        long count = 0;
        List<SourcesController.RunRow> rows = new ArrayList<>();
        if (source.isPresent()) {
            long sourceId = source.get().id();
            running = syncService.isRunning(tenantId, sourceId);
            for (SyncRun run : runs.recent(tenantId, sourceId, RECENT_RUNS)) {
                rows.add(SourcesController.runRow(run, running && rows.isEmpty()));
            }
            count = documents.count(tenantId, sourceId);
        }
        return new Panel(TRELLO, "Trello", "zer0", account, false, running, count, choices, error, rows);
    }

    private Panel grainPanel(long tenantId, boolean confirm) {
        String title = "Grain";
        if (!grain.canStoreSecrets()) {
            return new Panel(GRAIN, title, "setup", null, false, false, 0, null, null, List.of());
        }
        Optional<SourceCredential> credential = grain.credential(tenantId);
        if (credential.isEmpty()) {
            return new Panel(GRAIN, title, "disconnected", null, false, false, 0, null, null, List.of());
        }
        return connected(GRAIN, title, credential.get(), credential.get().sourceId(), confirm, null, null);
    }

    private Panel connected(String id, String title, SourceCredential credential, long sourceId, boolean confirm,
                            List<Choice> choices, String error) {
        long tenantId = credential.tenantId();
        boolean running = syncService.isRunning(tenantId, sourceId);
        List<SourcesController.RunRow> rows = new ArrayList<>();
        for (SyncRun run : runs.recent(tenantId, sourceId, RECENT_RUNS)) {
            rows.add(SourcesController.runRow(run, running && rows.isEmpty()));
        }
        return new Panel(id, title, "connected", credential.accountName(), confirm, running,
                documents.count(tenantId, sourceId), choices, error, rows);
    }

    private static String describe(String tool, Exception e) {
        if (e instanceof SourceAccessException) {
            return e.getMessage();
        }
        log.warn("Could not ask {} for the Sources page: {}", tool, e.getClass().getSimpleName());
        return tool + " could not be reached. Try again in a moment.";
    }
}
