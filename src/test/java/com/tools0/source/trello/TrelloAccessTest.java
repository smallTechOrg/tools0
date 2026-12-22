package com.tools0.source.trello;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tools0.source.SourceAccessException;
import com.tools0.web.slack.MutableClock;
import com.tools0.zer0.Zer0Issuer.TrelloCredential;
import com.tools0.zer0.Zer0Properties;
import com.tools0.zer0.Zer0Tokens;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * SMA-219: Trello is borrowed from Zer0, per person (read or write) or as the tenant (read), kept in memory only until
 * just before it expires, and dropped when Trello answers 401.
 */
class TrelloAccessTest {

    final MutableClock clock = new MutableClock();
    final FakeTrelloClient trello = new FakeTrelloClient();
    FakeLender zer0;
    TrelloAccess access;
    final Zer0Tokens.Identity ana = new Zer0Tokens.Identity("u1", "ana@smalltech.in", "Ana", "smalltech",
            List.of("editor"), "U1", "identity-jwt");
    final Zer0Tokens.Identity ben = new Zer0Tokens.Identity("u2", "ben@smalltech.in", "Ben", "smalltech",
            List.of("viewer"), "U2", "identity-jwt-2");

    @BeforeEach
    void setUp() {
        clock.reset();
        trello.acceptedKey = FakeTrelloClient.GOOD_KEY;
        trello.acceptedToken = FakeTrelloClient.GOOD_TOKEN;
        zer0 = new FakeLender(clock);
        access = new TrelloAccess(zer0, id -> id == 1 ? "smalltech" : null, trello, clock);
    }

    @Test
    void aPersonBorrowsReadOrWriteAndTheLoanIsReusedUntilShortlyBeforeItExpires() throws Exception {
        assertThat(access.forPerson(ana, false).boards()).extracting(TrelloBoard::name).contains("Roadmap");
        access.forPerson(ana, false).boards();
        access.forPerson(ana, true).boards();
        access.forPerson(ben, false).boards();

        assertThat(zer0.borrows).containsExactly("person:trello:read", "person:trello:write", "person:trello:read");

        clock.advance(Duration.ofSeconds(300).minus(TrelloAccess.MARGIN).minusSeconds(1));
        access.forPerson(ana, false).boards();
        assertThat(zer0.borrows).hasSize(3);

        clock.advance(Duration.ofSeconds(2)); // within the margin: borrowed again
        access.forPerson(ana, false).boards();
        assertThat(zer0.borrows).hasSize(4).last().isEqualTo("person:trello:read");
    }

    @Test
    void aLoanShorterThanTheMarginIsUsedOnceAndNotCached() throws Exception {
        zer0.lasts = Duration.ofSeconds(10);

        access.forTenant(1).boards();
        access.forTenant(1).boards();

        assertThat(zer0.borrows).containsExactly("tenant:smalltech", "tenant:smalltech");
    }

    @Test
    void theTenantBorrowNamesTheZer0TenantAndReportsTheAccount() throws Exception {
        TrelloSession session = access.forTenant(1);

        assertThat(session.account()).isEqualTo("asharao");
        assertThat(zer0.borrows).containsExactly("tenant:smalltech");
        assertThatThrownBy(() -> access.forTenant(2)).isInstanceOf(SourceAccessException.class)
                .hasMessageContaining("Zer0 tenant");
    }

    @Test
    void zer0sRefusalIsThePersonsErrorAsIsAndIsNeverCached() throws Exception {
        zer0.refusal = "tools0 has no agent link to trello with trello:write. Ask a Zer0 admin.";

        assertThatThrownBy(() -> access.forPerson(ana, true)).isInstanceOf(SourceAccessException.class)
                .hasMessage("tools0 has no agent link to trello with trello:write. Ask a Zer0 admin.");
        assertThatThrownBy(() -> access.forTenant(1)).isInstanceOf(SourceAccessException.class)
                .hasMessage("Zer0 did not lend Trello to tools0: tools0 has no agent link to trello with "
                        + "trello:write. Ask a Zer0 admin.");

        zer0.refusal = null;
        access.forPerson(ana, true).boards();
        assertThat(zer0.borrows).hasSize(3);
    }

    @Test
    void withoutAnIdentityNothingIsBorrowed() {
        assertThatThrownBy(() -> access.forPerson(null, false)).isInstanceOf(SourceAccessException.class)
                .hasMessage("Trello needs to know who is asking: call through Zer0.");
        assertThat(zer0.borrows).isEmpty();
    }

    @Test
    void aTrello401SaysToReconnectInZer0AndDropsTheCachedLoan() throws Exception {
        TrelloSession first = access.forPerson(ana, true);
        first.boards();
        trello.acceptedKey = "rotated";

        assertThatThrownBy(() -> access.forPerson(ana, true).comment("c1", "hi"))
                .isInstanceOf(TrelloClient.Rejected.class)
                .hasMessage("Trello refused Zer0's connection. Ask a Zer0 admin to reconnect Trello in Zer0.");
        assertThat(zer0.borrows).hasSize(1);

        access.forPerson(ana, true);
        assertThat(zer0.borrows).hasSize(2); // dropped, so borrowed afresh
        assertThat(trello.writes).isEmpty();
    }

    @Test
    void aBorrowedCredentialNeverPrintsTheKeyOrToken() throws Exception {
        TrelloCredential credential = new TrelloCredential("the-key", "the-token", "asharao", Instant.now());

        assertThat(credential.toString()).doesNotContain("the-key", "the-token").contains("asharao");
        assertThat(access.forTenant(1).toString()).doesNotContain(FakeTrelloClient.GOOD_KEY,
                FakeTrelloClient.GOOD_TOKEN);
    }

    @Test
    void theZer0TenantOfAToolsTenantIsTheReverseOfTheTenantMap() {
        Zer0Properties props = new Zer0Properties("https://zer0.example", "tools0", "s", null,
                "smalltech:st, acme:acme-co");

        assertThat(props.zer0Slug("st")).isEqualTo("smalltech");
        assertThat(props.zer0Slug("ACME-CO")).isEqualTo("acme");
        assertThat(props.zer0Slug("other")).isEqualTo("other");
        assertThat(props.zer0Slug(null)).isNull();
        assertThat(props.tools0Slug(props.zer0Slug("st"))).isEqualTo("st");
    }
}
