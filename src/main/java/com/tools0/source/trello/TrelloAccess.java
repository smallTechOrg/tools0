package com.tools0.source.trello;

import com.tools0.source.SourceAccessException;
import com.tools0.tenant.Tenant;
import com.tools0.tenant.TenantService;
import com.tools0.zer0.Zer0Issuer;
import com.tools0.zer0.Zer0Issuer.TrelloCredential;
import com.tools0.zer0.Zer0Properties;
import com.tools0.zer0.Zer0Tokens;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Trello's key and token, borrowed from Zer0 (SMA-219): tools0 stores no Trello credential. MCP tools borrow with the
 * caller's X-Zer0-Identity ({@code trello:read} for reads, {@code trello:write} for writes); the sync job and the
 * Sources page borrow with the Zer0 tenant as the subject ({@code trello:read} only).
 *
 * <p>A borrowed credential is kept in memory only, until {@link #MARGIN} before Zer0's {@code expires_in}, and never
 * written to the database or a log. A 401 from Trello drops it at once, so the next call asks Zer0 again.
 */
@Component
public class TrelloAccess {

    public static final String READ = "trello:read";
    public static final String WRITE = "trello:write";
    /** A cached credential is dropped this long before Zer0 says it expires. */
    static final Duration MARGIN = Duration.ofSeconds(30);
    static final String NO_IDENTITY = "Trello needs to know who is asking: call through Zer0.";

    private static final Logger log = LoggerFactory.getLogger(TrelloAccess.class);

    /** Borrows Trello from Zer0. */
    public interface Lender {
        TrelloCredential person(String identityJwt, String scope) throws IOException;

        TrelloCredential tenant(String zer0TenantSlug) throws IOException;
    }

    /** Whose credential: a person (Zer0 tenant and subject) at a scope, or a Zer0 tenant in the background. */
    private record Holder(String who, String scope) {}

    private final Lender lender;
    private final LongFunction<String> zer0Tenant;
    private final TrelloClient client;
    private final Clock clock;
    private final Map<Holder, TrelloCredential> cache = new ConcurrentHashMap<>();

    @Autowired
    public TrelloAccess(Zer0Issuer issuer, Zer0Properties props, TenantService tenants, TrelloClient client,
                        Clock clock) {
        this(new Lender() {
            @Override
            public TrelloCredential person(String identityJwt, String scope) throws IOException {
                return issuer.borrowTrello(identityJwt, scope);
            }

            @Override
            public TrelloCredential tenant(String zer0TenantSlug) throws IOException {
                return issuer.borrowTrelloForTenant(zer0TenantSlug);
            }
        }, tenantId -> tenants.findById(tenantId).map(Tenant::slug).map(props::zer0Slug).orElse(null), client, clock);
    }

    public TrelloAccess(Lender lender, LongFunction<String> zer0Tenant, TrelloClient client, Clock clock) {
        this.lender = lender;
        this.zer0Tenant = zer0Tenant;
        this.client = client;
        this.clock = clock;
    }

    /**
     * Trello for the person calling over MCP. Zer0's refusal (no link, scope, role or connection) is a
     * {@link SourceAccessException} carrying Zer0's sentence as is.
     */
    public TrelloSession forPerson(Zer0Tokens.Identity who, boolean write) throws IOException {
        if (who == null || who.token() == null || who.token().isBlank()) {
            throw new SourceAccessException(NO_IDENTITY);
        }
        String scope = write ? WRITE : READ;
        Holder holder = new Holder("person:" + who.tenant() + ":" + who.sub(), scope);
        return session(holder, () -> lender.person(who.token(), scope), "");
    }

    /** Trello for tools0 itself (sync job, Sources page): the tenant's Zer0 slug as the subject, read only. */
    public TrelloSession forTenant(long tenantId) throws IOException {
        String slug = zer0Tenant.apply(tenantId);
        if (slug == null || slug.isBlank()) {
            throw new SourceAccessException("tools0 does not know this workspace's Zer0 tenant, so it cannot borrow "
                    + "Trello from Zer0.");
        }
        Holder holder = new Holder("tenant:" + slug, READ);
        return session(holder, () -> lender.tenant(slug), "Zer0 did not lend Trello to tools0: ");
    }

    /** Drops every cached credential (tests; a reconnect in Zer0 shows at the next call). */
    public void forgetAll() {
        cache.clear();
    }

    private interface Borrow {
        TrelloCredential get() throws IOException;
    }

    private TrelloSession session(Holder holder, Borrow borrow, String refusalPrefix) throws IOException {
        TrelloCredential cached = cache.get(holder);
        if (cached != null && clock.instant().isBefore(cached.expiresAt().minus(MARGIN))) {
            return new TrelloSession(client, cached, () -> cache.remove(holder, cached));
        }
        if (cached != null) {
            cache.remove(holder, cached);
        }
        TrelloCredential fresh;
        try {
            fresh = borrow.get();
        } catch (Zer0Issuer.Refused e) {
            log.info("Zer0 did not lend Trello ({} {}): {}", holder.who().startsWith("tenant:") ? "tenant" : "person",
                    holder.scope(), e.getMessage());
            throw new SourceAccessException(refusalPrefix + e.getMessage());
        } catch (IOException e) {
            log.warn("Could not borrow Trello from Zer0: {}", e.getMessage());
            throw new SourceAccessException("Could not borrow Trello from Zer0 (" + e.getMessage()
                    + "). Try again in a moment.");
        }
        if (clock.instant().isBefore(fresh.expiresAt().minus(MARGIN))) {
            cache.put(holder, fresh);
        }
        TrelloCredential borrowed = fresh;
        return new TrelloSession(client, borrowed, () -> cache.remove(holder, borrowed));
    }
}
