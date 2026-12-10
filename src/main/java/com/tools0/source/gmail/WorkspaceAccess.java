package com.tools0.source.gmail;

import com.tools0.source.SourceAccessException;
import com.tools0.source.gmail.GmailClient.DirectoryUser;
import java.io.IOException;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Self-serve onboarding of Google Workspace domain-wide delegation (SMA-185). A tenant admin authorises tools0's
 * service account client (or a key of their own) in their Admin console, then "Check access" test-impersonates the
 * admin's email for each scope and records which Workspace domains it proved. Only those domains are ever
 * impersonated afterwards (Drive writes, Gmail sync, Gmail tools).
 *
 * <p>Domain proof: the signed-in tools0 admin (verified by Zer0) must have the email domain the check is for, and
 * Google must give a token for that email, which only happens when that domain's admin authorised the client. The
 * domains stored are the admin email's domain plus the domains of the people the Workspace directory lists (the same
 * Google customer), never a consumer domain.
 */
@Service
public class WorkspaceAccess {

    /** The scopes tools0 asks the admin to authorise, in the order shown. */
    public static final List<String> SCOPES = List.of(HttpGmailClient.DRIVE_SCOPE, HttpGmailClient.GMAIL_SCOPE,
            HttpGmailClient.DIRECTORY_SCOPE);

    public static final String NOT_AUTHORISED = "Not authorised. Add this scope to tools0's client in the Admin console.";
    public static final String NO_KEY = "No service account is set up for tools0 yet. Ask the tools0 operator, or "
            + "use your own service account under Gmail.";

    private static final Logger log = LoggerFactory.getLogger(WorkspaceAccess.class);

    /** One scope's outcome. */
    public record ScopeResult(String scope, boolean ok, String text) implements Serializable {}

    /** What a check found. {@code domains} is what was stored (empty when nothing could be proved). */
    public record Result(String adminEmail, List<ScopeResult> scopes, List<String> domains) implements Serializable {

        public boolean verified() {
            return !domains.isEmpty();
        }
    }

    /** The check could not run at all (a bad email, a domain that is not the admin's, no key); nothing was stored. */
    public static class Refused extends Exception {
        public Refused(String message) {
            super(message);
        }
    }

    private final GmailConnection connection;
    private final TokenSource tokens;
    private final GmailClient client;

    public WorkspaceAccess(GmailConnection connection, TokenSource tokens, GmailClient client) {
        this.connection = connection;
        this.tokens = tokens;
        this.client = client;
    }

    /**
     * Checks every scope for {@code adminEmail} and stores the proved domains (replacing earlier ones) and the email.
     * {@code signedInEmail} is the verified email of the person using the Sources page.
     */
    public Result check(long tenantId, String adminEmail, String signedInEmail) throws Refused, IOException {
        if (!Mailbox.valid(adminEmail)) {
            throw new Refused("Type the email of a Google Workspace administrator first.");
        }
        String admin = adminEmail.strip().toLowerCase(Locale.ROOT);
        String domain = domainOf(admin);
        if (GmailConnection.CONSUMER_DOMAINS.contains(domain)) {
            throw new Refused("That is a personal Google account. Use an administrator of your Google Workspace.");
        }
        if (!Mailbox.valid(signedInEmail) || !domainOf(signedInEmail.strip().toLowerCase(Locale.ROOT)).equals(domain)) {
            throw new Refused("The administrator must be on the same domain as the email you are signed in to "
                    + "tools0 with (" + domain + "). Nothing was saved.");
        }
        String key;
        try {
            key = connection.keyJson(tenantId);
        } catch (SourceAccessException e) {
            throw new Refused(NO_KEY);
        }
        List<ScopeResult> results = new ArrayList<>();
        for (String scope : SCOPES) {
            try {
                tokens.token(key, admin, scope);
                results.add(new ScopeResult(scope, true, "OK"));
            } catch (GmailClient.KeyRejectedException | OperatorSetupException e) {
                throw e; // concerns every scope, and is not the company's to fix: no per-scope rows

            } catch (SourceAccessException e) {
                String text = e.getMessage() != null && e.getMessage().contains("authorised") ? NOT_AUTHORISED
                        : e.getMessage();
                results.add(new ScopeResult(scope, false, text));
            } catch (IOException | RuntimeException e) {
                log.warn("Workspace access check failed for one scope: {}", e.getClass().getSimpleName());
                results.add(new ScopeResult(scope, false, "Could not reach Google. Try again in a moment."));
            }
        }
        connection.setAdminEmail(tenantId, admin);
        if (results.stream().noneMatch(ScopeResult::ok)) {
            connection.setDomains(tenantId, List.of());
            return new Result(admin, results, List.of());
        }
        Set<String> domains = new LinkedHashSet<>();
        domains.add(domain);
        if (results.get(SCOPES.indexOf(HttpGmailClient.DIRECTORY_SCOPE)).ok()) {
            try {
                for (DirectoryUser user : client.directory(key, admin)) {
                    if (user.email() != null && Mailbox.valid(user.email())) {
                        domains.add(domainOf(user.email().strip().toLowerCase(Locale.ROOT)));
                    }
                }
            } catch (IOException | RuntimeException e) {
                log.warn("Workspace directory could not be read for the domain list: {}", e.getClass().getSimpleName());
            }
        }
        connection.setDomains(tenantId, domains);
        return new Result(admin, results, connection.domains(tenantId));
    }

    private static String domainOf(String email) {
        return email.substring(email.lastIndexOf('@') + 1);
    }
}
