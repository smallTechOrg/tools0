package com.tools0.source.trello;

import com.tools0.zer0.Zer0Issuer;
import com.tools0.zer0.Zer0Issuer.TrelloCredential;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Zer0 lending Trello, in memory (SMA-219). Records every borrow as {@code person:<scope>} or {@code tenant:<slug>}. */
public class FakeLender implements TrelloAccess.Lender {

    public final List<String> borrows = new CopyOnWriteArrayList<>();
    /** When set, Zer0 refuses with this sentence. */
    public volatile String refusal;
    /** When set, Zer0 cannot be reached (an IOException that is not a refusal). */
    public volatile String unreachable;
    public volatile Duration lasts = Duration.ofSeconds(300);
    public volatile String account = "asharao";
    private final Clock clock;

    public FakeLender(Clock clock) {
        this.clock = clock;
    }

    @Override
    public TrelloCredential person(String identityJwt, String scope) throws IOException {
        borrows.add("person:" + scope);
        return lend();
    }

    @Override
    public TrelloCredential tenant(String zer0TenantSlug) throws IOException {
        borrows.add("tenant:" + zer0TenantSlug);
        return lend();
    }

    private TrelloCredential lend() throws IOException {
        if (refusal != null) {
            throw new Zer0Issuer.Refused(refusal);
        }
        if (unreachable != null) {
            throw new IOException(unreachable);
        }
        return new TrelloCredential(FakeTrelloClient.GOOD_KEY, FakeTrelloClient.GOOD_TOKEN, account,
                clock.instant().plus(lasts));
    }
}
