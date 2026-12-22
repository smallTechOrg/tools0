package com.tools0.live;

import static org.assertj.core.api.Assertions.assertThat;

import com.tools0.IntegrationTest;
import com.tools0.crypto.TokenCipher;
import com.tools0.knowledge.DocumentStore;
import com.tools0.source.SourceCredentialRepository;
import com.tools0.source.SourceRepository;
import com.tools0.source.SyncCounts;
import com.tools0.source.SyncRunRepository;
import com.tools0.source.drive.DriveTestSetup;
import com.tools0.source.linear.HttpLinearClient;
import com.tools0.source.linear.LinearClient;
import com.tools0.source.linear.LinearConnection;
import com.tools0.source.linear.LinearConnector;
import com.tools0.source.linear.LinearTeam;
import com.tools0.source.trello.HttpTrelloClient;
import com.tools0.source.trello.TrelloAccess;
import com.tools0.source.trello.TrelloBoard;
import com.tools0.source.trello.TrelloClient;
import com.tools0.source.trello.TrelloConnection;
import com.tools0.source.trello.TrelloConnector;
import com.tools0.zer0.Zer0Issuer;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Real-credential, read-only check of the Linear and Trello connectors: lists teams and boards, then
 * syncs the first team and the first board into the test database and prints counts only. It never
 * creates anything in either tool and never prints a title, a body or a secret.
 *
 * <p>Skipped unless TOOLS0_LIVE=1. The Linear part also needs TOOLS0_LINEAR_API_KEY, the Trello part
 * TOOLS0_TRELLO_KEY and TOOLS0_TRELLO_TOKEN. Run by hand, never as part of the gate.
 */
@EnabledIfEnvironmentVariable(named = "TOOLS0_LIVE", matches = "1")
class LiveLinearTrelloCheck extends IntegrationTest {

    @Autowired
    SourceRepository sources;

    @Autowired
    SourceCredentialRepository credentials;

    @Autowired
    DocumentStore store;

    @Autowired
    SyncRunRepository runs;

    private final TokenCipher cipher = new TokenCipher(DriveTestSetup.ENCRYPTION_KEY);

    @Test
    @EnabledIfEnvironmentVariable(named = "TOOLS0_LINEAR_API_KEY", matches = ".+")
    void linearListsTeamsAndSyncsTheFirstOne() throws Exception {
        String key = System.getenv("TOOLS0_LINEAR_API_KEY");
        LinearClient client = new HttpLinearClient();

        LinearClient.Viewer viewer = client.viewer(key);
        List<LinearTeam> teams = client.teams(key);
        System.out.println("LINEAR workspace=" + viewer.workspaceName() + " teams=" + teams.size()
                + " keys=" + teams.stream().map(LinearTeam::key).toList());
        assertThat(teams).isNotEmpty();

        LinearConnection connection = new LinearConnection(cipher, sources, credentials, store);
        connection.connect(tenant.id(), viewer.workspaceName(), key);
        connection.setTeams(tenant.id(), List.of(teams.get(0)));
        LinearConnector connector = new LinearConnector(client, connection, store, runs);

        SyncCounts counts = connector.sync(tenant.id(), connection.source(tenant.id()).orElseThrow().id());
        System.out.println("LINEAR first team " + teams.get(0).key() + " sync: " + counts + " documents="
                + store.count(tenant.id(), connection.source(tenant.id()).orElseThrow().id()));
        assertThat(counts.added()).isPositive();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TOOLS0_TRELLO_KEY", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "TOOLS0_TRELLO_TOKEN", matches = ".+")
    void trelloListsBoardsAndSyncsTheFirstOne() throws Exception {
        String key = System.getenv("TOOLS0_TRELLO_KEY");
        String token = System.getenv("TOOLS0_TRELLO_TOKEN");
        TrelloClient client = new HttpTrelloClient();

        TrelloClient.Account account = client.me(key, token);
        List<TrelloBoard> boards = client.boards(key, token);
        System.out.println("TRELLO account=" + account.username() + " boards=" + boards.size());
        assertThat(boards).isNotEmpty();

        TrelloConnection connection = new TrelloConnection(sources);
        connection.setBoards(tenant.id(), List.of(boards.get(0)));
        // Stands in for Zer0 lending this key and token (SMA-219); the real loan is covered by Zer0's own checks.
        TrelloAccess.Lender lender = new TrelloAccess.Lender() {
            @Override
            public Zer0Issuer.TrelloCredential person(String identityJwt, String scope) {
                return tenant(null);
            }

            @Override
            public Zer0Issuer.TrelloCredential tenant(String zer0TenantSlug) {
                return new Zer0Issuer.TrelloCredential(key, token, account.username(),
                        java.time.Instant.now().plusSeconds(300));
            }
        };
        TrelloConnector connector = new TrelloConnector(new TrelloAccess(lender, id -> "live", client,
                java.time.Clock.systemUTC()), connection, store, runs);

        SyncCounts counts = connector.sync(tenant.id(), connection.source(tenant.id()).orElseThrow().id());
        System.out.println("TRELLO first board sync: " + counts + " documents="
                + store.count(tenant.id(), connection.source(tenant.id()).orElseThrow().id()));
        assertThat(counts.added()).isPositive();
    }
}
