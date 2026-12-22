package com.tools0.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** SMA-219: the token exchange that borrows Trello's key and token from Zer0, as a person and as the tenant. */
class Zer0TrelloLoanTest {

    FakeZer0 zer0;
    Zer0Issuer issuer;

    @BeforeEach
    void setUp() {
        zer0 = FakeZer0.shared();
        zer0.reset();
        issuer = new Zer0Issuer(new Zer0Properties(zer0.issuer, FakeZer0.CLIENT_ID, FakeZer0.CLIENT_SECRET, "", ""),
                Clock.systemUTC());
    }

    @Test
    void aPersonTradesTheirIdentityForTrellosKeyAndTokenAtTheScopeAsked() throws IOException {
        Instant before = Instant.now();

        Zer0Issuer.TrelloCredential c = issuer.borrowTrello("identity-jwt", "trello:write");

        assertThat(c.key()).isEqualTo(FakeZer0.TRELLO_KEY);
        assertThat(c.token()).isEqualTo(FakeZer0.TRELLO_TOKEN);
        assertThat(c.account()).isEqualTo("asharao");
        assertThat(c.expiresAt()).isAfterOrEqualTo(before.plusSeconds(300)).isBefore(before.plusSeconds(310));
        assertThat(c.toString()).doesNotContain(FakeZer0.TRELLO_KEY, FakeZer0.TRELLO_TOKEN);
        assertThat(zer0.trelloForms).singleElement().satisfies(form -> assertThat(form)
                .containsEntry("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
                .containsEntry("subject_token", "identity-jwt")
                .containsEntry("subject_token_type", "urn:ietf:params:oauth:token-type:jwt")
                .containsEntry("requested_token_type", "urn:ietf:params:oauth:token-type:access_token")
                .containsEntry("audience", "trello")
                .containsEntry("scope", "trello:write"));
    }

    @Test
    void theBackgroundBorrowNamesTheZer0TenantAndAsksOnlyForRead() throws IOException {
        Zer0Issuer.TrelloCredential c = issuer.borrowTrelloForTenant("smalltech");

        assertThat(c.key()).isEqualTo(FakeZer0.TRELLO_KEY);
        assertThat(zer0.trelloForms).singleElement().satisfies(form -> assertThat(form)
                .containsEntry("subject_token", "smalltech")
                .containsEntry("subject_token_type", "urn:zer0:params:oauth:token-type:tenant")
                .containsEntry("audience", "trello")
                .containsEntry("scope", "trello:read"));
    }

    @Test
    void zer0sRefusalSentenceIsKeptWhateverTheStatus() {
        zer0.trelloRefusal = "Trello no longer accepts Zer0's connection (invalid key). Ask a Zer0 admin to "
                + "reconnect it at https://zer0.example/admin/t/smalltech/connections.";

        assertThatThrownBy(() -> issuer.borrowTrello("identity-jwt", "trello:read"))
                .isInstanceOf(Zer0Issuer.Refused.class).hasMessageContaining("no longer accepts Zer0's connection");

        zer0.trelloRefusalStatus = 503;
        assertThatThrownBy(() -> issuer.borrowTrelloForTenant("smalltech"))
                .isInstanceOf(Zer0Issuer.Refused.class).hasMessageContaining("invalid key");
    }

    @Test
    void anErrorWithoutASentenceIsAPlainFailureThatHoldsNoSecret() {
        zer0.tokenStatus = 500;

        assertThatThrownBy(() -> issuer.borrowTrello("identity-jwt", "trello:read"))
                .isInstanceOf(IOException.class).isNotInstanceOf(Zer0Issuer.Refused.class)
                .hasMessage("Zer0 token endpoint answered 500");
    }

    @Test
    void withoutZer0ConfiguredNothingIsSent() {
        Zer0Issuer unset = new Zer0Issuer(new Zer0Properties("", "", "", "", ""), Clock.systemUTC());

        assertThatThrownBy(() -> unset.borrowTrelloForTenant("smalltech")).isInstanceOf(Zer0Issuer.Refused.class)
                .hasMessageContaining("TOOLS0_ZER0_ISSUER is not set");
        assertThat(zer0.trelloForms).isEmpty();
    }
}
