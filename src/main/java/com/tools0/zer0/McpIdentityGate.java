package com.tools0.zer0;

import com.tools0.tenant.Tenant;
import com.tools0.tenant.TenantService;
import com.tools0.zer0.Zer0Tokens.Identity;
import com.tools0.zer0.Zer0Tokens.Role;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Who may use tools0 over MCP (contract A). Zer0 sends the per-tenant MCP bearer token (service authentication,
 * unchanged) and, per person, {@code X-Zer0-Identity}. A tool call with the header is always verified: signature,
 * issuer, audience, expiry, typ, then the claim {@code tenant} must map to the tenant the MCP token belongs to, and
 * the person's tools0 role must be high enough for the tool. A call without the header is always refused: there is no
 * anonymous use of tools0 over MCP.
 *
 * <p>This decides who may use tools0 at all. Which documents an answer may use is still decided by the audience
 * the caller sends, exactly as before.
 */
@Component
public class McpIdentityGate {

    public static final String HEADER = "X-Zer0-Identity";
    static final String NO_ACCESS = "You don't have access to tools0. Ask a Zer0 admin.";

    private static final Logger log = LoggerFactory.getLogger(McpIdentityGate.class);

    /**
     * Changing tools (they create or change something outside tools0) need editor; everything else viewer. Trello's
     * tools are not listed: Trello is borrowed from Zer0 (SMA-219), and Zer0 decides who gets {@code trello:write}
     * (the editor role and the agent link), so tools0 does not repeat that rule.
     */
    static final Map<String, Role> REQUIRED = Map.ofEntries(
            Map.entry("linear_create_issue", Role.EDITOR),
            Map.entry("drive_create_file", Role.EDITOR),
            Map.entry("drive_copy_file", Role.EDITOR),
            Map.entry("drive_move_file", Role.EDITOR),
            Map.entry("gmail_save_attachment_to_drive", Role.EDITOR),
            Map.entry("comment_google_doc", Role.EDITOR),
            Map.entry("linear_update_issue", Role.EDITOR),
            Map.entry("linear_comment", Role.EDITOR),
            Map.entry("github_comment", Role.EDITOR),
            Map.entry("github_create_issue", Role.EDITOR));

    /** The outcome: allowed (with the identity, if any) or refused with a plain reason. */
    public record Decision(boolean allowed, Identity identity, String reason) {

        static Decision allow(Identity identity) {
            return new Decision(true, identity, null);
        }

        static Decision refuse(String reason) {
            return new Decision(false, null, reason);
        }
    }

    private final Zer0Properties props;
    private final Zer0Tokens tokens;
    private final TenantService tenants;

    public McpIdentityGate(Zer0Properties props, Zer0Tokens tokens, TenantService tenants) {
        this.props = props;
        this.tokens = tokens;
        this.tenants = tenants;
    }

    public static Role required(String tool) {
        return REQUIRED.getOrDefault(tool == null ? "" : tool, Role.VIEWER);
    }

    /** Decides a tools/call of {@code tool} for the MCP token's tenant, given the identity header (may be null). */
    public Decision check(long tenantId, String tool, String header) {
        if (header == null || header.isBlank()) {
            log.info("MCP identity: tenant={} tool={} decision=refused reason=no identity", tenantId, tool);
            return Decision.refuse("tools0 needs to know who is asking (no Zer0 identity was sent). "
                    + "Ask a Zer0 admin.");
        }
        Identity who;
        try {
            who = tokens.verifyIdentity(header.strip());
        } catch (Zer0Tokens.Invalid e) {
            log.info("MCP identity: tenant={} tool={} decision=refused reason={}", tenantId, tool, e.getMessage());
            return Decision.refuse("Your Zer0 identity could not be verified, so tools0 can't answer. Try again, or "
                    + "ask a Zer0 admin.");
        }
        Optional<String> ownSlug = tenants.findById(tenantId).map(Tenant::slug);
        String mapped = props.tools0Slug(who.tenant());
        if (ownSlug.isEmpty() || !ownSlug.get().equals(mapped)) {
            log.info("MCP identity: sub={} tenant={} tool={} decision=refused reason=tenant mismatch (token tenant={})",
                    who.sub(), who.tenant(), tool, tenantId);
            return Decision.refuse("You don't have access to tools0 for this workspace. Ask a Zer0 admin.");
        }
        Role needed = required(tool);
        if (!who.atLeast(needed)) {
            log.info("MCP identity: sub={} tenant={} tool={} decision=refused reason=needs {}", who.sub(),
                    who.tenant(), tool, needed.label());
            return Decision.refuse(needed == Role.VIEWER ? NO_ACCESS
                    : "You need the " + needed.label() + " role for tools0 to do that. Ask a Zer0 admin.");
        }
        log.info("MCP identity: sub={} tenant={} tool={} decision=allowed", who.sub(), who.tenant(), tool);
        return Decision.allow(who);
    }
}
