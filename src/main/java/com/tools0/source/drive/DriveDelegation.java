package com.tools0.source.drive;

import com.tools0.source.gmail.GmailConnection;
import com.tools0.source.gmail.HttpGmailClient;
import com.tools0.source.gmail.TokenSource;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Drive writes as the person asking (SMA-185): Google Workspace domain-wide delegation, scope {@code drive}, subject =
 * the caller's email from the verified Zer0 identity. The key is the tenant's own pasted key if it has one, else
 * tools0's own service account (see {@link GmailConnection#keyJson}).
 *
 * <p>Security: only an email on one of the tenant's verified Workspace domains (proved at "Check access", stored per
 * tenant) is ever impersonated; anyone else, and any tenant that has not passed the check, gets today's OAuth grant.
 * Tokens are cached until shortly before they expire and never logged.
 */
@Component
public class DriveDelegation {

    private static final Duration REFRESH_BEFORE_EXPIRY = Duration.ofMinutes(2);

    private final GmailConnection gmail;
    private final TokenSource tokens;
    private final Clock clock;
    private final Map<String, TokenSource.Token> cache = new ConcurrentHashMap<>();

    @Autowired
    public DriveDelegation(GmailConnection gmail, TokenSource tokens) {
        this(gmail, tokens, Clock.systemUTC());
    }

    DriveDelegation(GmailConnection gmail, TokenSource tokens, Clock clock) {
        this.gmail = gmail;
        this.tokens = tokens;
        this.clock = clock;
    }

    /** The tenant's verified Workspace domains, lowercase. */
    public List<String> domains(long tenantId) {
        return gmail.domains(tenantId);
    }

    /** True when a key can act for the tenant and at least one domain is verified. */
    public boolean active(long tenantId) {
        return gmail.hasAccess(tenantId) && !gmail.domains(tenantId).isEmpty();
    }

    /**
     * The email to act as for this caller, or empty (use the OAuth grant): no key, no verified email, or an email
     * outside the tenant's verified Workspace domains.
     */
    public Optional<String> actAs(long tenantId, String email) {
        if (!active(tenantId) || !gmail.onVerifiedDomain(tenantId, email)) {
            return Optional.empty();
        }
        return Optional.of(email.strip().toLowerCase(Locale.ROOT));
    }

    /** A Drive token that acts as {@code subject}. Throws a SourceAccessException with a plain message on refusal. */
    public String token(long tenantId, String subject) throws IOException {
        String keyJson = gmail.keyJson(tenantId);
        String cacheKey = tenantId + "|" + subject + "|" + keyJson.hashCode();
        TokenSource.Token cached = cache.get(cacheKey);
        if (cached != null && cached.expiresAt().minus(REFRESH_BEFORE_EXPIRY).isAfter(clock.instant())) {
            return cached.value();
        }
        cache.remove(cacheKey);
        TokenSource.Token fresh = tokens.token(keyJson, subject, HttpGmailClient.DRIVE_SCOPE);
        if (fresh.expiresAt() != null) {
            cache.put(cacheKey, fresh);
        }
        return fresh.value();
    }
}
