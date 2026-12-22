package com.tools0.source.trello;

import com.tools0.knowledge.DocumentStore;
import com.tools0.knowledge.DocumentStore.DocumentWrite;
import com.tools0.source.Source;
import com.tools0.source.SourceAccessException;
import com.tools0.source.SourceConnector;
import com.tools0.source.StatusText;
import com.tools0.source.SyncCounts;
import com.tools0.source.SyncRun;
import com.tools0.source.SyncRunRepository;
import com.tools0.source.trello.TrelloClient.BoardContent;
import com.tools0.source.trello.TrelloClient.BoardList;
import com.tools0.source.trello.TrelloClient.Card;
import com.tools0.web.StatusContributor;
import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Keeps the tenant's Trello cards and boards in step with the boards the admin chose. Trello is borrowed from Zer0
 * with the tenant as the subject ({@code trello:read}, SMA-219); when Zer0 refuses or Trello answers 401 the run
 * fails with that one sentence and the stored documents stay as they were.
 */
@Component
public class TrelloConnector implements SourceConnector, StatusContributor {

    public static final String KIND = TrelloConnection.KIND;
    public static final String NAME = TrelloConnection.NAME;

    private static final Logger log = LoggerFactory.getLogger(TrelloConnector.class);

    private final TrelloAccess access;
    private final TrelloConnection connection;
    private final DocumentStore documents;
    private final SyncRunRepository runs;

    public TrelloConnector(TrelloAccess access, TrelloConnection connection, DocumentStore documents,
                           SyncRunRepository runs) {
        this.access = access;
        this.connection = connection;
        this.documents = documents;
        this.runs = runs;
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String visibility() {
        return TrelloConnection.VISIBILITY;
    }

    /** True when boards are chosen or documents remain from an earlier choice. Trello itself comes from Zer0. */
    @Override
    public boolean configured(long tenantId) {
        Optional<Source> source = connection.source(tenantId);
        if (source.isEmpty()) {
            return false;
        }
        return !connection.boards(tenantId).isEmpty() || documents.count(tenantId, source.get().id()) > 0;
    }

    @Override
    public SyncCounts sync(long tenantId, long sourceId) throws IOException {
        List<TrelloBoard> boards = connection.boards(tenantId);
        Map<String, DocumentWrite> wanted = new LinkedHashMap<>();
        Set<String> unreadable = new HashSet<>();
        int failed = 0;

        if (!boards.isEmpty()) {
            // Every board is read before anything is written or deleted: a rejected token or a
            // board that cannot be read leaves the stored documents as they were. A board Trello
            // cannot find (deleted, or not visible to the connected account) is skipped and counted.
            TrelloSession trello = access.forTenant(tenantId);
            for (TrelloBoard chosen : boards) {
                BoardContent board;
                try {
                    board = trello.board(chosen.id());
                } catch (SourceAccessException e) {
                    throw e;
                } catch (IOException e) {
                    if (HttpTrelloClient.NOT_FOUND.equals(e.getMessage())) {
                        // Deleted, or the connected Trello account cannot see it: skip it so the other boards
                        // still sync. Its items leave the index, as the account cannot see them any more.
                        log.warn("Trello board \"{}\" ({}) was not found for the connected account; skipped. "
                                + "Untick it on the Sources page if it was deleted.", chosen.name(), chosen.id());
                        failed++;
                        continue;
                    }
                    throw new IOException("Could not read the Trello board \"" + chosen.name() + "\" ("
                            + e.getMessage() + "). If the board was deleted, untick it on the Sources page.");
                }
                failed += render(wanted, unreadable, "board:" + board.id(), () -> TrelloRender.board(board));
                Map<String, String> listNames = new HashMap<>();
                for (BoardList list : board.lists()) {
                    listNames.put(list.id(), list.name());
                }
                for (Card card : board.cards()) {
                    failed += render(wanted, unreadable, "card:" + card.id(),
                            () -> TrelloRender.card(card, board.name(), listNames.get(card.listId())));
                }
            }
        }

        Map<String, Instant> stored = documents.modifiedTimes(tenantId, sourceId);
        int added = 0;
        int updated = 0;
        for (DocumentWrite doc : wanted.values()) {
            boolean known = stored.containsKey(doc.externalId());
            if (known && Objects.equals(stored.get(doc.externalId()), doc.modifiedAt())) {
                continue;
            }
            try {
                documents.upsert(tenantId, sourceId, doc);
                if (known) {
                    updated++;
                } else {
                    added++;
                }
            } catch (RuntimeException e) {
                failed++;
                log.warn("Trello item {} could not be stored: {}", doc.externalId(), e.getClass().getName());
            }
        }

        Set<String> gone = new HashSet<>(stored.keySet());
        gone.removeAll(wanted.keySet());
        gone.removeAll(unreadable);
        int removed = documents.markDeleted(tenantId, sourceId, gone);
        return new SyncCounts(added, updated, removed, 0, failed);
    }

    private int render(Map<String, DocumentWrite> wanted, Set<String> unreadable, String externalId,
                       Supplier<DocumentWrite> render) {
        try {
            DocumentWrite doc = render.get();
            wanted.putIfAbsent(doc.externalId(), doc);
            return 0;
        } catch (RuntimeException e) {
            unreadable.add(externalId);
            log.warn("Trello item {} could not be read: {}", externalId, e.getClass().getName());
            return 1;
        }
    }

    /** Reads only the database; never calls Trello. */
    @Override
    public ComponentStatus status(long tenantId) {
        Optional<Source> source = connection.source(tenantId);
        if (source.isEmpty() || connection.boards(tenantId).isEmpty()) {
            return ComponentStatus.off(NAME, "from Zer0, no boards chosen yet — choose them on the Sources page");
        }
        long sourceId = source.get().id();
        Optional<SyncRun> last = runs.latest(tenantId, sourceId);
        if (last.isEmpty()) {
            return ComponentStatus.up(NAME, "from Zer0, waiting for first sync");
        }
        SyncRun run = last.get();
        if (SyncRun.FAILED.equals(run.status())) {
            return ComponentStatus.down(NAME, "last sync failed: " + StatusText.shorten(run.error()));
        }
        long count = documents.count(tenantId, sourceId);
        if (SyncRun.RUNNING.equals(run.status())) {
            return ComponentStatus.up(NAME, count + " documents, sync in progress");
        }
        return ComponentStatus.up(NAME, count + " documents, last sync "
                + run.finishedAt().truncatedTo(ChronoUnit.SECONDS));
    }
}
