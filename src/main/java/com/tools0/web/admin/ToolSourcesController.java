package com.tools0.web.admin;

import com.tools0.source.Source;
import com.tools0.source.SourceAccessException;
import com.tools0.job.SyncNow;
import com.tools0.source.SyncService;
import com.tools0.source.grain.GrainClient;
import com.tools0.source.grain.GrainConnection;
import com.tools0.source.grain.GrainConnector;
import com.tools0.source.linear.LinearClient;
import com.tools0.source.linear.LinearConnection;
import com.tools0.source.linear.LinearConnector;
import com.tools0.source.linear.LinearTeam;
import com.tools0.source.trello.TrelloAccess;
import com.tools0.source.trello.TrelloBoard;
import com.tools0.source.trello.TrelloConnection;
import com.tools0.source.trello.TrelloConnector;
import com.tools0.source.trello.TrelloSession;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.servlet.view.RedirectView;

/**
 * The form posts of the Linear, Trello and Grain sections of the Sources page: connect (testing the
 * key first), choose teams or boards, check access, sync now, disconnect. Keys and tokens are
 * only ever read from the form, tested, encrypted and stored; they are never shown again or logged.
 * Trello has no connect or disconnect: it comes from Zer0 (SMA-219), so only boards, check and sync remain.
 */
@Controller
public class ToolSourcesController {

    private static final Logger log = LoggerFactory.getLogger(ToolSourcesController.class);
    private static final String LINEAR = SourcesController.PAGE + "/linear";
    private static final String TRELLO = SourcesController.PAGE + "/trello";
    private static final String GRAIN = SourcesController.PAGE + "/grain";
    private static final int MAX_SECRET_CHARS = 300;
    /** Check access stops counting here; the page then shows "2,000+". */
    static final int CHECK_CAP = 2000;

    private final LinearConnection linear;
    private final LinearClient linearClient;
    private final LinearConnector linearConnector;
    private final TrelloConnection trello;
    private final TrelloAccess trelloAccess;
    private final TrelloConnector trelloConnector;
    private final GrainConnection grain;
    private final GrainClient grainClient;
    private final GrainConnector grainConnector;
    private final SyncService syncService;
    private final SyncNow syncNow;
    private final ToolPanels panels;

    public ToolSourcesController(LinearConnection linear, LinearClient linearClient,
                                 LinearConnector linearConnector, TrelloConnection trello,
                                 TrelloAccess trelloAccess, TrelloConnector trelloConnector,
                                 GrainConnection grain, GrainClient grainClient, GrainConnector grainConnector,
                                 SyncService syncService, ToolPanels panels, SyncNow syncNow) {
        this.linear = linear;
        this.linearClient = linearClient;
        this.linearConnector = linearConnector;
        this.trello = trello;
        this.trelloAccess = trelloAccess;
        this.trelloConnector = trelloConnector;
        this.grain = grain;
        this.grainClient = grainClient;
        this.grainConnector = grainConnector;
        this.syncService = syncService;
        this.syncNow = syncNow;
        this.panels = panels;
    }

    // ---- Linear ---------------------------------------------------------------------------

    @PostMapping(LINEAR + "/connect")
    public RedirectView connectLinear(AdminPrincipal admin, @RequestParam(name = "apiKey", required = false) String apiKey,
                                      RedirectAttributes flash) {
        if (!linear.canStoreSecrets()) {
            return failed(flash, "Linear needs TOOLS0_ENCRYPTION_KEY to be set first. See the README.", "linear");
        }
        String key = clean(apiKey);
        if (key.isEmpty() || key.length() > MAX_SECRET_CHARS) {
            return failed(flash, "Paste your Linear API key first.", "linear");
        }
        LinearClient.Viewer viewer;
        try {
            viewer = linearClient.viewer(key);
        } catch (SourceAccessException e) {
            return failed(flash, "Linear did not accept that key. Check it and try again. Nothing was saved.", "linear");
        } catch (IOException | RuntimeException e) {
            log.warn("Linear could not be reached to test a key: {}", e.getClass().getSimpleName());
            return failed(flash, "Could not reach Linear to test the key. Try again in a moment. Nothing was saved.",
                    "linear");
        }
        long tenantId = admin.tenantId();
        String account = firstNonBlank(viewer.workspaceName(), viewer.userName(), "a Linear workspace");
        linear.connect(tenantId, account, key);
        panels.forget(tenantId);
        flash.addFlashAttribute("notice", "Connected to " + account + ". Now choose the teams to index.");
        return to("linear");
    }

    @PostMapping(LINEAR + "/teams")
    public RedirectView saveTeams(AdminPrincipal admin, @RequestParam(name = "choice", required = false) List<String> choice,
                                  RedirectAttributes flash) {
        long tenantId = admin.tenantId();
        if (linear.credential(tenantId).isEmpty()) {
            return failed(flash, "Connect Linear first.", "linear");
        }
        List<LinearTeam> chosen = new ArrayList<>();
        try {
            Set<String> wanted = choice == null ? Set.of() : Set.copyOf(choice);
            for (LinearTeam team : panels.availableTeams(tenantId)) {
                if (wanted.contains(team.id())) {
                    chosen.add(team);
                }
            }
        } catch (IOException | RuntimeException e) {
            return failed(flash, "Could not ask Linear for its teams, so nothing was saved. Try again.", "linear");
        }
        linear.setTeams(tenantId, chosen);
        flash.addFlashAttribute("notice", chosen.isEmpty()
                ? "No teams chosen. Nothing from Linear is indexed."
                : "Saved. " + chosen.size() + (chosen.size() == 1 ? " team is" : " teams are")
                        + " indexed at the next sync.");
        return to("linear");
    }

    @PostMapping(LINEAR + "/check")
    public RedirectView checkLinear(AdminPrincipal admin, RedirectAttributes flash) {
        long tenantId = admin.tenantId();
        List<LinearTeam> teams = linear.teams(tenantId);
        if (linear.credential(tenantId).isEmpty() || teams.isEmpty()) {
            return failed(flash, "Connect Linear and choose a team first.", "linear");
        }
        try {
            String key = linear.apiKey(tenantId);
            List<String> lines = new ArrayList<>();
            for (LinearTeam team : teams) {
                lines.add(team.name() + ": " + describeCount(linearClient.countIssues(key, team.id(), CHECK_CAP), "issue"));
            }
            flash.addFlashAttribute("notice", "tools0 can read " + String.join("; ", lines) + ".");
        } catch (SourceAccessException e) {
            return failed(flash, e.getMessage(), "linear");
        } catch (IOException | RuntimeException e) {
            log.warn("Linear access check failed: {}", e.getClass().getSimpleName());
            return failed(flash, "Could not reach Linear. Try again in a moment.", "linear");
        }
        return to("linear");
    }

    @PostMapping(LINEAR + "/sync")
    public RedirectView syncLinear(AdminPrincipal admin, RedirectAttributes flash) {
        if (linear.credential(admin.tenantId()).isEmpty()) {
            return failed(flash, "Connect Linear first.", "linear");
        }
        syncNow.request(admin.tenantId(), linearConnector).flash(flash, "A Linear sync is already running.");
        return to("linear");
    }

    @PostMapping(LINEAR + "/disconnect")
    public RedirectView disconnectLinear(AdminPrincipal admin, RedirectAttributes flash) {
        long tenantId = admin.tenantId();
        Optional<Source> source = linear.source(tenantId);
        if (source.isPresent() && syncService.isRunning(admin.tenantId(), source.get().id())) {
            return failed(flash, "A sync is running. Disconnect when it has finished.", "linear");
        }
        linear.disconnect(tenantId);
        panels.forget(tenantId);
        flash.addFlashAttribute("notice", "Linear disconnected. Its issues no longer appear in answers.");
        return to("linear");
    }

    // ---- Trello ---------------------------------------------------------------------------
    // Trello comes from Zer0 (SMA-219): there is no key or token to connect or disconnect here, only the boards.

    @PostMapping(TRELLO + "/boards")
    public RedirectView saveBoards(AdminPrincipal admin, @RequestParam(name = "choice", required = false) List<String> choice,
                                   RedirectAttributes flash) {
        long tenantId = admin.tenantId();
        List<TrelloBoard> chosen = new ArrayList<>();
        try {
            Set<String> wanted = choice == null ? Set.of() : Set.copyOf(choice);
            for (TrelloBoard board : panels.availableBoards(tenantId)) {
                if (wanted.contains(board.id())) {
                    chosen.add(board);
                }
            }
        } catch (SourceAccessException e) {
            return failed(flash, e.getMessage() + " Nothing was saved.", "trello");
        } catch (IOException | RuntimeException e) {
            return failed(flash, "Could not ask Trello for its boards, so nothing was saved. Try again.", "trello");
        }
        trello.setBoards(tenantId, chosen);
        flash.addFlashAttribute("notice", chosen.isEmpty()
                ? "No boards chosen. Nothing from Trello is indexed."
                : "Saved. " + chosen.size() + (chosen.size() == 1 ? " board is" : " boards are")
                        + " indexed at the next sync.");
        return to("trello");
    }

    @PostMapping(TRELLO + "/check")
    public RedirectView checkTrello(AdminPrincipal admin, RedirectAttributes flash) {
        long tenantId = admin.tenantId();
        List<TrelloBoard> boards = trello.boards(tenantId);
        if (boards.isEmpty()) {
            return failed(flash, "Choose a Trello board first.", "trello");
        }
        try {
            TrelloSession session = trelloAccess.forTenant(tenantId);
            List<String> lines = new ArrayList<>();
            for (TrelloBoard board : boards) {
                lines.add(board.name() + ": " + describeCount(session.countCards(board.id(), CHECK_CAP), "card"));
            }
            flash.addFlashAttribute("notice", "tools0 can read " + String.join("; ", lines) + ".");
        } catch (SourceAccessException e) {
            return failed(flash, e.getMessage(), "trello");
        } catch (IOException | RuntimeException e) {
            log.warn("Trello access check failed: {}", e.getClass().getSimpleName());
            return failed(flash, "Could not reach Trello. Try again in a moment.", "trello");
        }
        return to("trello");
    }

    @PostMapping(TRELLO + "/sync")
    public RedirectView syncTrello(AdminPrincipal admin, RedirectAttributes flash) {
        if (trello.source(admin.tenantId()).isEmpty()) {
            return failed(flash, "Choose the Trello boards to index first.", "trello");
        }
        syncNow.request(admin.tenantId(), trelloConnector).flash(flash, "A Trello sync is already running.");
        return to("trello");
    }

    // ---- Grain ----------------------------------------------------------------------------

    @PostMapping(GRAIN + "/connect")
    public RedirectView connectGrain(AdminPrincipal admin, @RequestParam(name = "token", required = false) String token,
                                     RedirectAttributes flash) {
        if (!grain.canStoreSecrets()) {
            return failed(flash, "Grain needs TOOLS0_ENCRYPTION_KEY to be set first. See the README.", "grain");
        }
        String secret = clean(token);
        if (secret.isEmpty() || secret.length() > MAX_SECRET_CHARS) {
            return failed(flash, "Paste your Grain access token first.", "grain");
        }
        GrainClient.Account account;
        try {
            account = grainClient.account(secret);
        } catch (SourceAccessException e) {
            return failed(flash, "Grain did not accept that token. Check it and try again. Nothing was saved.", "grain");
        } catch (IOException | RuntimeException e) {
            log.warn("Grain could not be reached to test a token: {}", e.getClass().getSimpleName());
            return failed(flash, "Could not reach Grain to test the token. Try again in a moment. Nothing was saved.",
                    "grain");
        }
        String name = firstNonBlank(account.name(), "a Grain account");
        grain.connect(admin.tenantId(), name, secret);
        flash.addFlashAttribute("notice", "Connected to " + name + ". Recordings are indexed at the next sync.");
        return to("grain");
    }

    @PostMapping(GRAIN + "/check")
    public RedirectView checkGrain(AdminPrincipal admin, RedirectAttributes flash) {
        long tenantId = admin.tenantId();
        if (grain.credential(tenantId).isEmpty()) {
            return failed(flash, "Connect Grain first.", "grain");
        }
        try {
            int count = grainClient.countRecordings(grain.token(tenantId), grainConnector.windowStart(), CHECK_CAP);
            flash.addFlashAttribute("notice", "tools0 can read " + describeCount(count, "recording")
                    + " from the last " + grainConnector.historyDays() + " days.");
        } catch (SourceAccessException e) {
            return failed(flash, e.getMessage(), "grain");
        } catch (IOException | RuntimeException e) {
            log.warn("Grain access check failed: {}", e.getClass().getSimpleName());
            return failed(flash, "Could not reach Grain. Try again in a moment.", "grain");
        }
        return to("grain");
    }

    @PostMapping(GRAIN + "/sync")
    public RedirectView syncGrain(AdminPrincipal admin, RedirectAttributes flash) {
        if (grain.credential(admin.tenantId()).isEmpty()) {
            return failed(flash, "Connect Grain first.", "grain");
        }
        syncNow.request(admin.tenantId(), grainConnector).flash(flash, "A Grain sync is already running.");
        return to("grain");
    }

    @PostMapping(GRAIN + "/disconnect")
    public RedirectView disconnectGrain(AdminPrincipal admin, RedirectAttributes flash) {
        long tenantId = admin.tenantId();
        Optional<Source> source = grain.source(tenantId);
        if (source.isPresent() && syncService.isRunning(admin.tenantId(), source.get().id())) {
            return failed(flash, "A sync is running. Disconnect when it has finished.", "grain");
        }
        grain.disconnect(tenantId);
        flash.addFlashAttribute("notice", "Grain disconnected. Its recordings no longer appear in answers.");
        return to("grain");
    }

    // ---- helpers --------------------------------------------------------------------------

    private static String describeCount(int count, String noun) {
        if (count >= CHECK_CAP) {
            return String.format("%,d+ %ss", CHECK_CAP, noun);
        }
        return count == 1 ? "1 " + noun : String.format("%,d %ss", count, noun);
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.strip();
            }
        }
        return "";
    }

    private static RedirectView failed(RedirectAttributes flash, String message, String anchor) {
        flash.addFlashAttribute("error", message);
        return to(anchor);
    }

    private static RedirectView to(String anchor) {
        RedirectView view = new RedirectView(SourcesController.PAGE + "#" + anchor, true);
        view.setExpandUriTemplateVariables(false);
        view.setExposeModelAttributes(false);
        return view;
    }
}
