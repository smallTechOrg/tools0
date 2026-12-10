package com.tools0.source.gmail;

import com.tools0.config.Tools0Properties;
import com.tools0.crypto.TokenCipher;
import com.tools0.knowledge.DocumentStore;
import com.tools0.source.Source;
import com.tools0.source.SourceAccessException;
import com.tools0.source.SourceCredential;
import com.tools0.source.SourceCredentialRepository;
import com.tools0.source.SourceRepository;
import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A tenant's link to Gmail: the stored service account key (encrypted, as pasted) and the chosen
 * mailboxes in {@code source.config}. Reads and writes only the database; never calls Google.
 */
@Service
public class GmailConnection {

    public static final String KIND = "GMAIL";
    public static final String NAME = "Gmail";
    /** The source as a whole; every document carries restricted = true. */
    public static final String VISIBILITY = "SHARED";
    static final String MAILBOXES = "mailboxes";
    static final String ADMIN_EMAIL = "adminEmail";
    static final String DOMAINS = "domains";
    /** Consumer mail is never a Workspace domain. */
    static final java.util.Set<String> CONSUMER_DOMAINS = java.util.Set.of("gmail.com", "googlemail.com");

    private static final Logger log = LoggerFactory.getLogger(GmailConnection.class);
    private static final Gson GSON = new Gson();

    private final TokenCipher cipher;
    private final SourceRepository sources;
    private final SourceCredentialRepository credentials;
    private final DocumentStore documents;
    private final Tools0Properties props;

    @org.springframework.beans.factory.annotation.Autowired
    public GmailConnection(TokenCipher cipher, SourceRepository sources, SourceCredentialRepository credentials,
                           DocumentStore documents, Tools0Properties props) {
        this.cipher = cipher;
        this.props = props;
        this.sources = sources;
        this.credentials = credentials;
        this.documents = documents;
    }

    /** Without tools0's own service account (a tenant must bring its own key). */
    public GmailConnection(TokenCipher cipher, SourceRepository sources, SourceCredentialRepository credentials,
                           DocumentStore documents) {
        this(cipher, sources, credentials, documents, null);
    }

    /** False when TOOLS0_ENCRYPTION_KEY is not set: a key cannot be stored safely. */
    public boolean canStoreSecrets() {
        return cipher.available();
    }

    public Optional<Source> source(long tenantId) {
        return sources.find(tenantId, KIND, NAME);
    }

    /** The stored credential (account name = the service account's email), if a key is stored. */
    public Optional<SourceCredential> credential(long tenantId) {
        return source(tenantId).flatMap(s -> credentials.find(tenantId, s.id()));
    }

    /** Who the stored key belongs to (email and numeric client ID); empty when there is no readable key. */
    public Optional<GmailKey> account(long tenantId) {
        try {
            return GmailKey.parse(keyJson(tenantId));
        } catch (SourceAccessException e) {
            return Optional.empty();
        }
    }

    /** The decrypted key file. Throws when nothing is stored or it cannot be read. Never log or show it. */
    public String keyJson(long tenantId) throws SourceAccessException {
        if (credential(tenantId).isEmpty() && platformKey().isPresent()) {
            return GmailKey.KEYLESS_PREFIX + platformKey().orElseThrow().email();
        }
        SourceCredential credential = credential(tenantId).orElseThrow(() -> new SourceAccessException(
                "Gmail is not connected. Paste a service account key on the Sources page."));
        try {
            String json = cipher.decrypt(credential.encryptedSecret());
            if (json == null || json.isBlank()) {
                throw new IllegalArgumentException("empty");
            }
            return json;
        } catch (IllegalArgumentException | IllegalStateException | NullPointerException e) {
            throw new SourceAccessException(
                    "The stored service account key cannot be read. Paste the key again on the Sources page.");
        }
    }

    /** Stores the key (already checked with {@link GmailKey#parse}) encrypted, replacing any earlier one. */
    @Transactional
    public void connect(long tenantId, GmailKey account, String keyJson) {
        Source source = sources.findOrCreate(tenantId, KIND, NAME, VISIBILITY);
        credentials.saveSecret(tenantId, source.id(), account.email(), cipher.encrypt(keyJson));
        log.info("Gmail key stored for tenant {} (source {})", tenantId, source.id());
    }

    /** Deletes the key and the mailbox choice, and marks every mail document deleted. */
    @Transactional
    public void disconnect(long tenantId) {
        Optional<Source> source = source(tenantId);
        if (source.isEmpty()) {
            return;
        }
        long id = source.get().id();
        credentials.delete(tenantId, id);
        sources.setConfigList(tenantId, id, MAILBOXES, "[]");
        sources.setConfigList(tenantId, id, DOMAINS, "[]");
        sources.setConfigText(tenantId, id, ADMIN_EMAIL, null);
        int removed = documents.markAllDeleted(tenantId, id);
        log.info("Gmail disconnected for tenant {} (source {}), {} documents removed", tenantId, id, removed);
    }

    /** The chosen mailboxes, in the order they were saved. */
    public List<Mailbox> mailboxes(long tenantId) {
        return source(tenantId).map(s -> {
            try {
                List<Mailbox> list = GSON.fromJson(sources.configList(tenantId, s.id(), MAILBOXES),
                        new TypeToken<List<Mailbox>>() {}.getType());
                return list == null ? List.<Mailbox>of() : list.stream().filter(m -> Mailbox.valid(m.email())).toList();
            } catch (JsonParseException e) {
                return List.<Mailbox>of();
            }
        }).orElse(List.of());
    }

    /** Replaces the selection. */
    public void setMailboxes(long tenantId, List<Mailbox> mailboxes) {
        Source source = sources.findOrCreate(tenantId, KIND, NAME, VISIBILITY);
        sources.setConfigList(tenantId, source.id(), MAILBOXES, GSON.toJson(mailboxes));
    }

    /** The administrator tools0 acts as for the directory import, if one was given. */
    public Optional<String> adminEmail(long tenantId) {
        return source(tenantId).map(s -> sources.configText(tenantId, s.id(), ADMIN_EMAIL)).filter(e -> !e.isBlank());
    }

    public void setAdminEmail(long tenantId, String email) {
        Source source = sources.findOrCreate(tenantId, KIND, NAME, VISIBILITY);
        sources.setConfigText(tenantId, source.id(), ADMIN_EMAIL, email);
    }

    // ---- tools0's own service account and the tenant's verified Workspace domains (SMA-185) ----

    /**
     * Who tools0's own (keyless) service account is, from deployment config: its email and numeric client ID. Empty
     * when either is not set or looks wrong.
     */
    public Optional<GmailKey> platformKey() {
        Tools0Properties.Google google = props == null ? null : props.google();
        if (google == null || google.delegationServiceAccount() == null || google.delegationClientId() == null) {
            return Optional.empty();
        }
        String email = google.delegationServiceAccount().strip();
        String clientId = google.delegationClientId().strip();
        if (!Mailbox.valid(email) || !email.endsWith(".iam.gserviceaccount.com") || !clientId.matches("[0-9]{5,40}")) {
            return Optional.empty();
        }
        return Optional.of(new GmailKey(email, clientId));
    }

    /** True when the tenant pasted a key of its own (the "advanced" option); it wins over tools0's. */
    public boolean usesOwnKey(long tenantId) {
        return credential(tenantId).isPresent();
    }

    /** The service account that acts for this tenant: its own key, else tools0's. */
    public Optional<GmailKey> effectiveAccount(long tenantId) {
        return usesOwnKey(tenantId) ? account(tenantId) : platformKey();
    }

    /** True when some key can act for the tenant: its own, or tools0's together with a verified domain. */
    public boolean hasAccess(long tenantId) {
        return usesOwnKey(tenantId) || platformKey().isPresent() && !domains(tenantId).isEmpty();
    }

    /** The Gmail source's id when {@link #hasAccess}; empty otherwise. */
    public Optional<Long> accessSourceId(long tenantId) {
        if (!hasAccess(tenantId)) {
            return Optional.empty();
        }
        return credential(tenantId).map(SourceCredential::sourceId).or(() -> source(tenantId).map(Source::id));
    }

    /**
     * The Workspace domains this tenant proved at "Check access" (lowercase). Only these may be impersonated. Empty
     * until a check has passed.
     */
    public List<String> domains(long tenantId) {
        return source(tenantId).map(s -> {
            try {
                List<String> list = GSON.fromJson(sources.configList(tenantId, s.id(), DOMAINS),
                        new TypeToken<List<String>>() {}.getType());
                return list == null ? List.<String>of() : list.stream().filter(d -> d != null && !d.isBlank()).toList();
            } catch (JsonParseException e) {
                return List.<String>of();
            }
        }).orElse(List.of());
    }

    /** Replaces the verified domains (consumer domains are never stored). */
    public void setDomains(long tenantId, java.util.Collection<String> domains) {
        Source source = sources.findOrCreate(tenantId, KIND, NAME, VISIBILITY);
        java.util.Set<String> clean = new LinkedHashSet<>();
        for (String d : domains) {
            String domain = d == null ? "" : d.strip().toLowerCase(Locale.ROOT);
            if (!domain.isEmpty() && !CONSUMER_DOMAINS.contains(domain)) {
                clean.add(domain);
            }
        }
        sources.setConfigList(tenantId, source.id(), DOMAINS, GSON.toJson(clean));
    }

    /** True when the address is on one of this tenant's verified Workspace domains. */
    public boolean onVerifiedDomain(long tenantId, String email) {
        if (!Mailbox.valid(email)) {
            return false;
        }
        String address = email.strip().toLowerCase(Locale.ROOT);
        return domains(tenantId).contains(address.substring(address.lastIndexOf('@') + 1));
    }

    /**
     * May tools0 act as this mailbox for the tenant? With the tenant's own key: yes (Google only lets that key act
     * for domains its admin approved). With tools0's key: only on a verified domain of this tenant.
     */
    public boolean mayActAs(long tenantId, String email) {
        return usesOwnKey(tenantId) || onVerifiedDomain(tenantId, email);
    }
}
