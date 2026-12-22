package com.tools0.source.trello;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tools0.IntegrationTest;
import com.tools0.knowledge.Audience;
import com.tools0.knowledge.DocumentStore;
import com.tools0.knowledge.KnowledgeSearch;
import com.tools0.knowledge.SearchHit;
import com.tools0.source.SourceAccessException;
import com.tools0.source.SourceRepository;
import com.tools0.source.SyncCounts;
import com.tools0.source.SyncRun;
import com.tools0.source.SyncRunRepository;
import com.tools0.source.SyncService;
import com.tools0.source.trello.TrelloClient.Card;
import com.tools0.web.StatusContributor.ComponentStatus;
import com.tools0.web.StatusContributor.State;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The Trello sync, with Trello borrowed from Zer0 as the tenant (SMA-219). */
class TrelloSyncTest extends IntegrationTest {

    private static final Audience ANYONE = Audience.sharedOnly();
    private static final Instant T0 = Instant.parse("2026-03-01T09:00:00Z");
    private static final Instant T1 = Instant.parse("2026-03-02T09:00:00Z");
    private static final TrelloBoard ROADMAP = new TrelloBoard("b1", "Roadmap");

    @Autowired
    SyncService syncService;

    @Autowired
    DocumentStore store;

    @Autowired
    SourceRepository sources;

    @Autowired
    SyncRunRepository runs;

    @Autowired
    KnowledgeSearch search;

    FakeTrelloClient trello;
    FakeLender zer0;
    TrelloConnection connection;
    TrelloConnector connector;

    @BeforeEach
    void setUp() {
        trello = new FakeTrelloClient();
        trello.acceptedKey = FakeTrelloClient.GOOD_KEY;
        trello.acceptedToken = FakeTrelloClient.GOOD_TOKEN;
        zer0 = new FakeLender(Clock.systemUTC());
        connection = new TrelloConnection(sources);
        connector = new TrelloConnector(new TrelloAccess(zer0, id -> "smalltech", trello, Clock.systemUTC()),
                connection, store, runs);
        connection.setBoards(tenant.id(), List.of(ROADMAP));
    }

    private long sourceId() {
        return connection.source(tenant.id()).orElseThrow().id();
    }

    private SyncCounts sync() throws Exception {
        return connector.sync(tenant.id(), sourceId());
    }

    private void cards(Card... cards) {
        trello.content.put("b1", FakeTrelloClient.board("b1", "Roadmap", T0, List.of(cards)));
    }

    @Test
    void firstSyncIndexesTheBoardAndEachOfItsCards() throws Exception {
        cards(FakeTrelloClient.card("c1", "Write launch post", "l-doing", T0),
                FakeTrelloClient.card("c2", "Book venue", "l-todo", T0));

        assertThat(sync()).isEqualTo(new SyncCounts(3, 0, 0, 0, 0));

        assertThat(store.modifiedTimes(tenant.id(), sourceId())).containsOnlyKeys("board:b1", "card:c1", "card:c2");
        List<SearchHit> hits = search.search(tenant.id(), ANYONE, "venue", 5).hits();
        assertThat(hits).extracting(SearchHit::title).containsExactly("Book venue");
        assertThat(hits.get(0).sourceKind()).isEqualTo("TRELLO");
        String body = search.findById(tenant.id(), ANYONE, hits.get(0).documentId()).orElseThrow().body();
        assertThat(body).contains("Board: Roadmap", "List: To do", "☐ Ship it");
        assertThat(search.search(tenant.id(), ANYONE, "roadmap board", 5).hits())
                .extracting(SearchHit::title).contains("Trello board: Roadmap");
    }

    @Test
    void changedCardsAreUpdatedUnchangedOnesLeftAloneAndClosedOnesRemoved() throws Exception {
        cards(FakeTrelloClient.card("c1", "First", "l-todo", T0), FakeTrelloClient.card("c2", "Second", "l-todo", T0));
        sync();

        assertThat(sync()).isEqualTo(SyncCounts.NONE);

        cards(FakeTrelloClient.card("c1", "First, renamed", "l-todo", T1));
        // The board's own last activity is unchanged, so only the card moves.
        assertThat(sync()).isEqualTo(new SyncCounts(0, 1, 1, 0, 0));
        assertThat(store.modifiedTimes(tenant.id(), sourceId())).containsOnlyKeys("board:b1", "card:c1");
    }

    @Test
    void theSyncBorrowsReadOnlyTrelloFromZer0AsTheTenantAndStoresNoCredential() throws Exception {
        cards(FakeTrelloClient.card("c1", "First", "l-todo", T0));

        sync();
        sync();

        assertThat(zer0.borrows).containsExactly("tenant:smalltech"); // the second sync uses the cached loan
        assertThat(jdbc.sql("SELECT count(*) FROM source_credential").query(Long.class).single()).isZero();
    }

    @Test
    void aTrello401FailsTheRunWithTheZer0ReconnectMessageAndDeletesNothing() throws Exception {
        cards(FakeTrelloClient.card("c1", "First", "l-todo", T0));
        sync();
        trello.acceptedKey = "rotated-in-zer0";

        SyncRun run = syncService.run(tenant.id(), connector).orElseThrow();

        assertThat(run.status()).isEqualTo(SyncRun.FAILED);
        assertThat(run.error()).isEqualTo(
                "Trello refused Zer0's connection. Ask a Zer0 admin to reconnect Trello in Zer0.");
        assertThat(store.modifiedTimes(tenant.id(), sourceId())).containsKeys("card:c1", "board:b1");
        // The rejected loan was dropped: the next run asks Zer0 again.
        syncService.run(tenant.id(), connector);
        assertThat(zer0.borrows).containsExactly("tenant:smalltech", "tenant:smalltech");
    }

    @Test
    void zer0RefusingFailsTheRunWithItsSentenceInOneLogLineAndDeletesNothing() throws Exception {
        cards(FakeTrelloClient.card("c1", "First", "l-todo", T0));
        sync();
        connector = new TrelloConnector(new TrelloAccess(zer0, id -> "smalltech", trello, Clock.systemUTC()),
                connection, store, runs); // no cached loan
        zer0.refusal = "Trello no longer accepts Zer0's connection (invalid key). Ask a Zer0 admin to reconnect it.";

        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(SyncService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
                new ch.qos.logback.core.read.ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        SyncRun run;
        try {
            run = syncService.run(tenant.id(), connector).orElseThrow();
        } finally {
            logger.detachAppender(logs);
        }

        assertThat(run.status()).isEqualTo(SyncRun.FAILED);
        assertThat(run.error()).isEqualTo("Zer0 did not lend Trello to tools0: Trello no longer accepts Zer0's "
                + "connection (invalid key). Ask a Zer0 admin to reconnect it.");
        assertThat(store.modifiedTimes(tenant.id(), sourceId())).containsKeys("card:c1", "board:b1");
        List<ch.qos.logback.classic.spi.ILoggingEvent> failed = logs.list.stream()
                .filter(e -> e.getFormattedMessage().contains(") failed: ")).toList();
        assertThat(failed).hasSize(1);
        assertThat(failed.get(0).getFormattedMessage()).contains("Trello", "Zer0").doesNotContain("\n");
        assertThat(failed.get(0).getThrowableProxy()).isNull(); // no stack trace
    }

    @Test
    void zer0OutOfReachFailsTheRunCleanly() throws Exception {
        zer0.unreachable = "Zer0 token endpoint answered 502";
        cards(FakeTrelloClient.card("c1", "First", "l-todo", T0));

        SyncRun run = syncService.run(tenant.id(), connector).orElseThrow();

        assertThat(run.status()).isEqualTo(SyncRun.FAILED);
        assertThat(run.error()).isEqualTo("Could not borrow Trello from Zer0 (Zer0 token endpoint answered 502). "
                + "Try again in a moment.");
    }

    @Test
    void aBoardThatCannotBeReadFailsTheRunNamingItAndDeletesNothing() throws Exception {
        TrelloBoard hiring = new TrelloBoard("b2", "Hiring");
        connection.setBoards(tenant.id(), List.of(ROADMAP, hiring));
        cards(FakeTrelloClient.card("c1", "First", "l-todo", T0));
        trello.content.put("b2", FakeTrelloClient.board("b2", "Hiring", T0, List.of()));
        sync();
        trello.failingBoards.add("b2");

        SyncRun run = syncService.run(tenant.id(), connector).orElseThrow();

        assertThat(run.status()).isEqualTo(SyncRun.FAILED);
        assertThat(run.error()).contains("\"Hiring\"", "untick it on the Sources page");
        assertThat(store.modifiedTimes(tenant.id(), sourceId())).containsKeys("card:c1", "board:b1", "board:b2");
    }

    @Test
    void aBoardTrelloCannotFindIsSkippedAndTheOtherBoardsStillSync() throws Exception {
        TrelloBoard gone = new TrelloBoard("b2", "Zer0 - Daily");
        connection.setBoards(tenant.id(), List.of(gone, ROADMAP));
        cards(FakeTrelloClient.card("c1", "First", "l-todo", T0));
        trello.content.put("b2", FakeTrelloClient.board("b2", "Zer0 - Daily", T0, List.of()));
        sync();
        trello.brokenBoards.add("b2");

        SyncRun run = syncService.run(tenant.id(), connector).orElseThrow();

        assertThat(run.status()).isNotEqualTo(SyncRun.FAILED);
        assertThat(store.modifiedTimes(tenant.id(), sourceId())).containsOnlyKeys("board:b1", "card:c1");
    }

    @Test
    void oneCardThatCannotBeReadIsCountedAndTheRestStillIndex() throws Exception {
        Card good = FakeTrelloClient.card("c1", "Good", "l-todo", T0);
        Card base = FakeTrelloClient.card("c2", "Bad", "l-todo", T0);
        Card bad = new Card(base.id(), base.name(), "d", base.listId(), null, false, T0, base.shortUrl(), List.of(),
                List.of(), List.of(), java.util.Arrays.asList((TrelloClient.Comment) null));
        cards(good, bad);

        assertThat(sync()).isEqualTo(new SyncCounts(2, 0, 0, 0, 1)); // board, good card; bad card failed
        assertThat(store.modifiedTimes(tenant.id(), sourceId())).containsOnlyKeys("board:b1", "card:c1");
    }

    @Test
    void choosingNoBoardClearsWhatWasIndexedAndMakesNoTrelloCall() throws Exception {
        cards(FakeTrelloClient.card("c1", "First", "l-todo", T0));
        sync();
        int reads = trello.boardsRead.size();
        connection.setBoards(tenant.id(), List.of());

        assertThat(connector.configured(tenant.id())).isTrue();
        assertThat(sync()).isEqualTo(new SyncCounts(0, 0, 2, 0, 0));

        assertThat(trello.boardsRead).hasSize(reads);
        assertThat(store.count(tenant.id(), sourceId())).isZero();
        assertThat(connector.configured(tenant.id())).isFalse();
    }

    @Test
    void withoutAZer0TenantTheSyncIsRefusedPlainly() {
        connector = new TrelloConnector(new TrelloAccess(zer0, id -> null, trello, Clock.systemUTC()), connection,
                store, runs);

        assertThatThrownBy(() -> sync()).isInstanceOf(SourceAccessException.class)
                .hasMessageContaining("Zer0 tenant");
        assertThat(zer0.borrows).isEmpty();
    }

    @Test
    void aSourceRowWithoutAnyStoredCredentialIsConfiguredOnceBoardsAreChosen() {
        assertThat(jdbc.sql("SELECT count(*) FROM source_credential").query(Long.class).single()).isZero();
        assertThat(connector.configured(tenant.id())).isTrue();
    }

    @Test
    void theSourceIsSharedAndKnownAsTrello() {
        assertThat(connection.source(tenant.id()).orElseThrow().kind()).isEqualTo("TRELLO");
        assertThat(connector.visibility()).isEqualTo("SHARED");
        assertThat(connector.name()).isEqualTo("Trello");
    }

    @Test
    void statusSaysWhatIsMissingWhatFailedAndHowMuchIsIndexed() throws Exception {
        connection.setBoards(tenant.id(), List.of());
        assertThat(connector.status(tenant.id())).isEqualTo(ComponentStatus.off("Trello",
                "from Zer0, no boards chosen yet — choose them on the Sources page"));

        connection.setBoards(tenant.id(), List.of(ROADMAP));
        assertThat(connector.status(tenant.id()).detail()).contains("waiting for first sync");

        cards(FakeTrelloClient.card("c1", "First", "l-todo", T0));
        syncService.run(tenant.id(), connector);
        assertThat(connector.status(tenant.id()).state()).isEqualTo(State.UP);
        assertThat(connector.status(tenant.id()).detail()).startsWith("2 documents, last sync ");

        trello.acceptedKey = "rotated-in-zer0";
        syncService.run(tenant.id(), connector);
        assertThat(connector.status(tenant.id()).state()).isEqualTo(State.DOWN);
        assertThat(connector.status(tenant.id()).detail()).startsWith("last sync failed: Trello refused Zer0's connection");
    }
}
