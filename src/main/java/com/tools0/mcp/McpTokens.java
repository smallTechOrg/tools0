package com.tools0.mcp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import com.tools0.tenant.TenantService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Bearer tokens for the MCP server. Two kinds are accepted:
 * <ul>
 *   <li>{@code TOOLS0_MCP_TOKEN}, the one setting every smallTech agent has (zer0 spec/agent-standard.md section 3):
 *       the token Zer0 calls with. It acts for the configured tenant ({@code TOOLS0_TENANT_SLUG}, default
 *       {@code smalltech}). Compared in constant time.</li>
 *   <li>Per-tenant tokens an admin creates on the MCP page, stored as SHA-256 hashes; the token is shown once.</li>
 * </ul>
 */
@Component
public class McpTokens {

    public static final String PREFIX = "t0-mcp-";
    /** Tokens issued before the rename to tools0 (docs0) still work. */
    static final String LEGACY_PREFIX = "d0-mcp-";

    public record Token(long id, String name, String hint, String createdBy, Instant createdAt, Instant lastUsedAt,
            Instant revokedAt) {}

    /** A newly created token: the secret is returned only here. */
    public record Created(long id, String secret) {}

    private final JdbcClient jdbc;
    private final TenantService tenants;
    /** SHA-256 of TOOLS0_MCP_TOKEN; null when it is not set. */
    private final byte[] configuredHash;
    private final String configuredTenantSlug;
    private final SecureRandom random = new SecureRandom();

    /** Database tokens only (no TOOLS0_MCP_TOKEN). */
    public McpTokens(JdbcClient jdbc) {
        this(jdbc, null, null, null);
    }

    @Autowired
    public McpTokens(JdbcClient jdbc, TenantService tenants, @Value("${TOOLS0_MCP_TOKEN:}") String configuredToken,
            @Value("${tools0.tenant.slug:smalltech}") String configuredTenantSlug) {
        this.jdbc = jdbc;
        this.tenants = tenants;
        String token = configuredToken == null ? "" : configuredToken.strip();
        this.configuredHash = token.isEmpty() || tenants == null ? null : digest(token);
        this.configuredTenantSlug = configuredTenantSlug == null || configuredTenantSlug.isBlank() ? "smalltech"
                : configuredTenantSlug.strip();
    }

    public Created create(long tenantId, String name, String createdBy) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String secret = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        long id = jdbc.sql("""
                        INSERT INTO mcp_token (tenant_id, name, token_hash, token_hint, created_by)
                        VALUES (:t, :name, :hash, :hint, :by) RETURNING id
                        """)
                .param("t", tenantId)
                .param("name", name)
                .param("hash", hash(secret))
                .param("hint", secret.substring(secret.length() - 4))
                .param("by", createdBy)
                .query(Long.class)
                .single();
        return new Created(id, secret);
    }

    /**
     * The tenant a live token belongs to; marks a database token used. Empty for a missing, unknown or revoked
     * token. {@code TOOLS0_MCP_TOKEN} maps to the configured tenant (empty if that tenant does not exist yet).
     */
    public Optional<Long> tenantFor(String secret) {
        if (secret != null && configuredHash != null && secret.length() <= 1000
                && MessageDigest.isEqual(configuredHash, digest(secret))) {
            return tenants.findBySlug(configuredTenantSlug).map(t -> t.id());
        }
        if (secret == null || !(secret.startsWith(PREFIX) || secret.startsWith(LEGACY_PREFIX)) || secret.length() > 200) {
            return Optional.empty();
        }
        return jdbc.sql("""
                        UPDATE mcp_token SET last_used_at = now()
                        WHERE token_hash = :hash AND revoked_at IS NULL
                        RETURNING tenant_id
                        """)
                .param("hash", hash(secret))
                .query(Long.class)
                .optional();
    }

    public List<Token> list(long tenantId) {
        return jdbc.sql("""
                        SELECT id, name, token_hint, created_by, created_at, last_used_at, revoked_at
                        FROM mcp_token WHERE tenant_id = :t ORDER BY revoked_at NULLS FIRST, created_at DESC
                        """)
                .param("t", tenantId)
                .query((rs, n) -> new Token(rs.getLong("id"), rs.getString("name"), rs.getString("token_hint"),
                        rs.getString("created_by"), instant(rs.getTimestamp("created_at")),
                        instant(rs.getTimestamp("last_used_at")), instant(rs.getTimestamp("revoked_at"))))
                .list();
    }

    public boolean revoke(long tenantId, long id) {
        return jdbc.sql("UPDATE mcp_token SET revoked_at = now() WHERE id = :id AND tenant_id = :t AND revoked_at IS NULL")
                .param("id", id)
                .param("t", tenantId)
                .update() == 1;
    }

    private static Instant instant(java.sql.Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    static String hash(String secret) {
        return HexFormat.of().formatHex(digest(secret));
    }

    private static byte[] digest(String secret) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
