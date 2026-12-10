package com.tools0.source.gmail;

import com.tools0.source.SourceAccessException;
import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.ServiceAccountCredentials;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Domain-wide delegation: signs a request with the service account's private key and asks Google
 * for a token that acts as {@code subject}. Google's refusals are turned into plain messages; the
 * raw text of an exception is never passed on (it can quote the request).
 */
@Component
public class GoogleTokenSource implements TokenSource {

    private static final Logger log = LoggerFactory.getLogger(GoogleTokenSource.class);

    private static final java.time.Duration JWT_LIFETIME = java.time.Duration.ofMinutes(50);
    private static final com.google.gson.Gson GSON = new com.google.gson.Gson();

    private final String tokenUri;
    private final JwtSigner signer;
    private final java.time.Clock clock;
    private final java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(15)).build();

    /** Key-based only (no signer for a keyless account); used by the live check. */
    public GoogleTokenSource() {
        this(GmailKey.TOKEN_URI, null, java.time.Clock.systemUTC());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GoogleTokenSource(JwtSigner signer) {
        this(GmailKey.TOKEN_URI, signer, java.time.Clock.systemUTC());
    }

    /** For tests that run a token endpoint of their own: production always uses Google's. */
    GoogleTokenSource(String tokenUri) {
        this(tokenUri, null, java.time.Clock.systemUTC());
    }

    GoogleTokenSource(String tokenUri, JwtSigner signer, java.time.Clock clock) {
        this.tokenUri = tokenUri;
        this.signer = signer;
        this.clock = clock;
    }

    @Override
    public Token token(String keyJson, String subject, String scope) throws IOException {
        if (keyJson != null && keyJson.startsWith(GmailKey.KEYLESS_PREFIX)) {
            return keylessToken(keyJson.substring(GmailKey.KEYLESS_PREFIX.length()), subject, scope);
        }
        ServiceAccountCredentials credentials;
        try {
            credentials = credentials(keyJson, tokenUri, subject, scope);
        } catch (IOException | RuntimeException e) {
            throw new GmailClient.KeyRejectedException(HttpGmailClient.KEY_REJECTED);
        }
        try {
            AccessToken token = credentials.refreshAccessToken();
            Instant expires = token.getExpirationTime() == null ? Instant.now().plusSeconds(45 * 60)
                    : token.getExpirationTime().toInstant();
            return new Token(token.getTokenValue(), expires);
        } catch (IOException | RuntimeException e) {
            throw refused(subject, scope, e);
        }
    }

    /**
     * tools0's own service account, no key: the claims are signed by Google (IAM Credentials signJwt, as tools0's
     * runtime) and exchanged for an access token that acts as {@code subject}.
     */
    private Token keylessToken(String serviceAccount, String subject, String scope) throws IOException {
        if (signer == null) {
            throw new OperatorSetupException(OperatorSetupException.cannotSign(serviceAccount));
        }
        long now = clock.instant().getEpochSecond();
        com.google.gson.JsonObject claims = new com.google.gson.JsonObject();
        claims.addProperty("iss", serviceAccount);
        claims.addProperty("sub", subject);
        claims.addProperty("scope", scope);
        claims.addProperty("aud", GmailKey.TOKEN_URI);
        claims.addProperty("iat", now);
        claims.addProperty("exp", now + JWT_LIFETIME.toSeconds());
        String jwt = signer.sign(serviceAccount, GSON.toJson(claims));
        String form = "grant_type=" + java.net.URLEncoder.encode("urn:ietf:params:oauth:grant-type:jwt-bearer",
                StandardCharsets.UTF_8) + "&assertion=" + java.net.URLEncoder.encode(jwt, StandardCharsets.UTF_8);
        java.net.http.HttpResponse<String> response;
        try {
            response = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(tokenUri))
                    .timeout(java.time.Duration.ofSeconds(30))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(form)).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Google call interrupted");
        } catch (IOException e) {
            throw new IOException("Could not reach Google (" + e.getClass().getSimpleName() + ")");
        }
        com.google.gson.JsonObject reply;
        try {
            reply = GSON.fromJson(response.body(), com.google.gson.JsonObject.class);
        } catch (RuntimeException e) {
            reply = null;
        }
        if (response.statusCode() / 100 != 2 || reply == null || !reply.has("access_token")) {
            // Only Google's error code and description are looked at (to pick a plain message), never passed on.
            String code = reply != null && reply.has("error") ? reply.get("error").getAsString() : "";
            String description = reply != null && reply.has("error_description")
                    ? reply.get("error_description").getAsString() : "";
            throw refused(subject, scope, new IOException(code + " " + description));
        }
        long seconds = reply.has("expires_in") ? reply.get("expires_in").getAsLong() : 45 * 60;
        return new Token(reply.get("access_token").getAsString(), clock.instant().plusSeconds(seconds));
    }

    /**
     * The credentials for one subject. The token endpoint is always Google's, whatever the stored key says, so a
     * key can never make the server call another host.
     */
    static ServiceAccountCredentials credentials(String keyJson, String tokenUri, String subject, String scope)
            throws IOException {
        ServiceAccountCredentials credentials = ServiceAccountCredentials
                .fromStream(new ByteArrayInputStream(keyJson.getBytes(StandardCharsets.UTF_8)));
        credentials = credentials.toBuilder().setTokenServerUri(java.net.URI.create(tokenUri)).build();
        return (ServiceAccountCredentials) credentials.createScoped(List.of(scope)).createDelegated(subject);
    }

    /** The message when the admin has not approved the Drive scope for tools0's service account. */
    public static String driveDelegation(String email) {
        return "Google Drive access as " + email + " isn't authorised yet. In the Google Admin console, open "
                + "Security > API controls > Domain-wide delegation and add " + HttpGmailClient.DRIVE_SCOPE
                + " to tools0's service account client.";
    }

    /** Turns a failed token request into the message an admin can act on. */
    static IOException refused(String subject, Exception e) {
        return refused(subject, HttpGmailClient.GMAIL_SCOPE, e);
    }

    /** As above; a refusal of a Drive token names the Drive scope the admin has to add. */
    static IOException refused(String subject, String scope, Exception e) {
        StringBuilder text = new StringBuilder();
        for (Throwable t = e; t != null && text.length() < 4000; t = t.getCause() == t ? null : t.getCause()) {
            text.append(' ').append(t.getMessage());
            if (t instanceof com.google.api.client.http.HttpResponseException http) {
                text.append(' ').append(http.getContent()); // Google's error code is in the body
            }
        }
        String all = text.toString().toLowerCase(Locale.ROOT);
        if (all.contains("unauthorized_client")) {
            return new SourceAccessException(HttpGmailClient.DRIVE_SCOPE.equals(scope)
                    ? driveDelegation(subject) : HttpGmailClient.delegation(subject));
        }
        if (all.contains("invalid_grant")) {
            if (all.contains("invalid jwt") || all.contains("signature") || all.contains("iat") && all.contains("exp")) {
                return new GmailClient.KeyRejectedException(HttpGmailClient.KEY_REJECTED);
            }
            return new SourceAccessException(HttpGmailClient.cannotImpersonate(subject));
        }
        if (all.contains("invalid_client") || all.contains("invalid_scope") && !all.contains("unauthorized")) {
            return new GmailClient.KeyRejectedException(HttpGmailClient.KEY_REJECTED);
        }
        log.warn("Google would not give a token: {}", e.getClass().getSimpleName());
        return new IOException("Could not get access from Google (" + e.getClass().getSimpleName() + ")");
    }
}
