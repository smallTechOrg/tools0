package com.tools0.zer0;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Talks to Zer0: OIDC discovery ({@code {iss}/.well-known/openid-configuration}), the JWKS it names (cached for at
 * most an hour, fetched again once when a token names an unknown {@code kid}), and the token endpoint for the
 * admin sign-in. Nothing here logs a token, a code or the client secret.
 */
@Component
public class Zer0Issuer {

    private static final Logger log = LoggerFactory.getLogger(Zer0Issuer.class);
    static final Duration CACHE_FOR = Duration.ofHours(1);
    /** An unknown kid triggers at most one JWKS fetch in this interval, so forged kids cannot hammer Zer0. */
    static final Duration MIN_REFETCH = Duration.ofSeconds(10);
    static final Duration TIMEOUT = Duration.ofSeconds(10);
    static final int MAX_BODY = 256 * 1024;

    /** The endpoints Zer0's discovery document names. */
    public record Discovery(String authorizationEndpoint, String tokenEndpoint, String jwksUri) {}

    private record Keys(Map<String, PublicKey> byKid, Instant fetchedAt) {}

    private final Zer0Properties props;
    private final Clock clock;
    private final HttpClient http;
    private volatile Discovery discovery;
    private volatile Instant discoveredAt;
    private volatile Keys keys;

    @Autowired
    public Zer0Issuer(Zer0Properties props, Clock clock) {
        this(props, clock, HttpClient.newBuilder().connectTimeout(TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    Zer0Issuer(Zer0Properties props, Clock clock, HttpClient http) {
        this.props = props;
        this.clock = clock;
        this.http = http;
    }

    public Zer0Properties properties() {
        return props;
    }

    /** The discovery document, fetched on first use and again after an hour. */
    public synchronized Discovery discovery() throws IOException {
        Instant now = clock.instant();
        if (discovery != null && discoveredAt.plus(CACHE_FOR).isAfter(now)) {
            return discovery;
        }
        if (!props.enabled()) {
            throw new IOException("TOOLS0_ZER0_ISSUER is not set");
        }
        JsonObject doc = getJson(props.issuerUrl() + "/.well-known/openid-configuration");
        String iss = text(doc, "issuer");
        if (iss != null && !stripSlash(iss).equals(props.issuerUrl())) {
            throw new IOException("Zer0 discovery names another issuer");
        }
        Discovery found = new Discovery(text(doc, "authorization_endpoint"), text(doc, "token_endpoint"),
                text(doc, "jwks_uri"));
        if (found.jwksUri() == null) {
            throw new IOException("Zer0 discovery has no jwks_uri");
        }
        discovery = found;
        discoveredAt = now;
        return found;
    }

    /**
     * The RSA key for this kid. Uses the cached JWKS while it is fresh; an unknown kid fetches the JWKS once more
     * (at most every {@link #MIN_REFETCH}).
     */
    public Optional<PublicKey> key(String kid) throws IOException {
        Instant now = clock.instant();
        Keys current = keys;
        if (current == null || !current.fetchedAt().plus(CACHE_FOR).isAfter(now)) {
            current = fetchKeys(now);
        }
        PublicKey key = current.byKid().get(kid);
        if (key == null && current.fetchedAt().plus(MIN_REFETCH).isBefore(now)) {
            current = fetchKeys(now);
            key = current.byKid().get(kid);
        }
        return Optional.ofNullable(key);
    }

    private synchronized Keys fetchKeys(Instant now) throws IOException {
        Keys current = keys;
        // Another thread may have just fetched.
        if (current != null && !current.fetchedAt().isBefore(now)) {
            return current;
        }
        JsonObject jwks = getJson(discovery().jwksUri());
        Map<String, PublicKey> byKid = new HashMap<>();
        if (jwks.get("keys") != null && jwks.get("keys").isJsonArray()) {
            for (JsonElement element : jwks.getAsJsonArray("keys")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject jwk = element.getAsJsonObject();
                String kid = text(jwk, "kid");
                if (kid == null || !"RSA".equals(text(jwk, "kty"))
                        || (text(jwk, "use") != null && !"sig".equals(text(jwk, "use")))) {
                    continue;
                }
                try {
                    BigInteger n = new BigInteger(1, Base64.getUrlDecoder().decode(text(jwk, "n")));
                    BigInteger e = new BigInteger(1, Base64.getUrlDecoder().decode(text(jwk, "e")));
                    byKid.put(kid, KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(n, e)));
                } catch (Exception ex) {
                    log.warn("Zer0 JWKS: skipped key {} ({})", kid, ex.getClass().getSimpleName());
                }
            }
        }
        Keys fresh = new Keys(Map.copyOf(byKid), now);
        keys = fresh;
        log.info("Zer0 JWKS fetched: {} key(s)", byKid.size());
        return fresh;
    }

    /**
     * Exchanges an authorization code at the token endpoint (client_secret_basic, PKCE verifier) and returns the
     * {@code id_token}. Any failure is an IOException with a reason that holds no secret.
     */
    public String exchangeCode(String code, String redirectUri, String codeVerifier) throws IOException {
        String tokenEndpoint = discovery().tokenEndpoint();
        if (tokenEndpoint == null) {
            throw new IOException("Zer0 discovery has no token_endpoint");
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", redirectUri);
        form.put("code_verifier", codeVerifier);
        String basic = Base64.getEncoder().encodeToString((formEncode(props.clientId().strip()) + ":"
                + formEncode(props.clientSecret().strip())).getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(URI.create(tokenEndpoint)).timeout(TIMEOUT)
                .header("Authorization", "Basic " + basic)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form(form))).build();
        HttpResponse<String> response = send(request);
        if (response.statusCode() != 200) {
            JsonObject error = parse(response.body());
            String reason = error == null ? null : text(error, "error");
            throw new IOException("Zer0 token endpoint answered " + response.statusCode()
                    + (reason == null ? "" : " (" + reason.replaceAll("[^a-z_]", "") + ")"));
        }
        JsonObject body = parse(response.body());
        String idToken = body == null ? null : text(body, "id_token");
        if (idToken == null) {
            throw new IOException("Zer0 token endpoint returned no id_token");
        }
        return idToken;
    }

    /** A GitHub token borrowed from Zer0 (SMA-202). {@code account} is the connected GitHub organisation. */
    public record GitHubToken(String value, Instant expiresAt, String account) {

        @Override
        public String toString() {
            return "GitHubToken[account=" + account + ", expiresAt=" + expiresAt + "]";
        }
    }

    /** Zer0 refused to lend (no link, scope, role or connection); the message is Zer0's plain sentence. */
    public static final class Refused extends IOException {
        public Refused(String message) {
            super(message);
        }
    }

    /**
     * Trades the person's X-Zer0-Identity at Zer0's token endpoint (RFC 8693, audience github) for a GitHub
     * installation token with these scopes ({@code github:read}, {@code github:write}). Zer0 checks the agent link,
     * the scopes and the person's role on every call.
     */
    public GitHubToken borrowGitHub(String identityJwt, String scope) throws IOException {
        JsonObject body = exchange(personForm(identityJwt, "github", scope), false);
        String token = text(body, "access_token");
        if (token == null) {
            throw new IOException("Zer0 lent no GitHub token");
        }
        return new GitHubToken(token, clock.instant().plusSeconds(expiresIn(body)), text(body, "github_account"));
    }

    /** Subject token type of a background borrow: the subject is a Zer0 tenant slug, not a person (SMA-219). */
    public static final String TENANT_SUBJECT = "urn:zer0:params:oauth:token-type:tenant";

    /**
     * Trello's API key and a token borrowed from Zer0 (SMA-219). {@code account} is the Trello username Zer0 is
     * connected as. Never printed: {@link #toString} hides the key and token.
     */
    public record TrelloCredential(String key, String token, String account, Instant expiresAt) {

        @Override
        public String toString() {
            return "TrelloCredential[account=" + account + ", expiresAt=" + expiresAt + "]";
        }
    }

    /**
     * Trades the person's X-Zer0-Identity at Zer0's token endpoint (RFC 8693, audience trello) for Trello's key and
     * token with this scope ({@code trello:read} or {@code trello:write}). Zer0 checks the tools0 → trello agent link,
     * the scope and the person's role on every call.
     */
    public TrelloCredential borrowTrello(String identityJwt, String scope) throws IOException {
        requireZer0();
        return trello(exchange(personForm(identityJwt, "trello", scope), true));
    }

    /**
     * The background borrow for the sync job and the Sources page: the subject is the Zer0 tenant itself, and Zer0
     * lends only {@code trello:read} this way.
     */
    public TrelloCredential borrowTrelloForTenant(String zer0TenantSlug) throws IOException {
        requireZer0();
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange");
        form.put("subject_token", zer0TenantSlug);
        form.put("subject_token_type", TENANT_SUBJECT);
        form.put("requested_token_type", "urn:ietf:params:oauth:token-type:access_token");
        form.put("audience", "trello");
        form.put("scope", "trello:read");
        return trello(exchange(form, true));
    }

    private void requireZer0() throws Refused {
        if (!props.enabled()) {
            throw new Refused("Trello comes from Zer0, and Zer0 is not configured here (TOOLS0_ZER0_ISSUER is not "
                    + "set).");
        }
    }

    private TrelloCredential trello(JsonObject body) throws IOException {
        String token = text(body, "access_token");
        String key = text(body, "trello_key");
        if (token == null || token.isBlank() || key == null || key.isBlank()) {
            throw new IOException("Zer0 lent no Trello key and token");
        }
        return new TrelloCredential(key, token, text(body, "trello_account"),
                clock.instant().plusSeconds(expiresIn(body)));
    }

    private static Map<String, String> personForm(String identityJwt, String audience, String scope) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange");
        form.put("subject_token", identityJwt);
        form.put("subject_token_type", "urn:ietf:params:oauth:token-type:jwt");
        form.put("requested_token_type", "urn:ietf:params:oauth:token-type:access_token");
        form.put("audience", audience);
        form.put("scope", scope);
        return form;
    }

    private static long expiresIn(JsonObject body) {
        try {
            return body.has("expires_in") ? body.get("expires_in").getAsLong() : 300;
        } catch (RuntimeException e) {
            return 300;
        }
    }

    /**
     * One token exchange at Zer0 (client_secret_basic). A 400 with an {@code error_description} is Zer0's refusal
     * and becomes {@link Refused} with that sentence; with {@code anyStatusRefuses} (Trello) any error status that
     * carries a description does, and {@code temporarily_unavailable} without one gets a plain sentence too.
     */
    private JsonObject exchange(Map<String, String> form, boolean anyStatusRefuses) throws IOException {
        String tokenEndpoint = discovery().tokenEndpoint();
        if (tokenEndpoint == null) {
            throw new IOException("Zer0 discovery has no token_endpoint");
        }
        String basic = Base64.getEncoder().encodeToString((formEncode(strip(props.clientId())) + ":"
                + formEncode(strip(props.clientSecret()))).getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(URI.create(tokenEndpoint)).timeout(TIMEOUT)
                .header("Authorization", "Basic " + basic)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form(form))).build();
        HttpResponse<String> response = send(request);
        JsonObject body = parse(response.body());
        if (response.statusCode() != 200) {
            String description = body == null ? null : text(body, "error_description");
            if (description != null && !description.isBlank()
                    && (response.statusCode() == 400 || anyStatusRefuses)) {
                throw new Refused(description);
            }
            if (anyStatusRefuses && body != null && "temporarily_unavailable".equals(text(body, "error"))) {
                throw new Refused("Zer0 cannot lend Trello right now. Try again in a moment.");
            }
            throw new IOException("Zer0 token endpoint answered " + response.statusCode());
        }
        if (body == null) {
            throw new IOException("Zer0 answered with something other than a JSON object");
        }
        return body;
    }

    private static String strip(String value) {
        return value == null ? "" : value.strip();
    }

    private JsonObject getJson(String url) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT)
                .header("Accept", "application/json").GET().build();
        HttpResponse<String> response = send(request);
        if (response.statusCode() != 200) {
            throw new IOException("Zer0 answered " + response.statusCode() + " for " + URI.create(url).getPath());
        }
        JsonObject body = parse(response.body());
        if (body == null) {
            throw new IOException("Zer0 answered with something other than a JSON object");
        }
        return body;
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException {
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.body() != null && response.body().length() > MAX_BODY) {
                throw new IOException("Zer0 answer too large");
            }
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while calling Zer0");
        } catch (IllegalArgumentException e) {
            throw new IOException("Bad Zer0 URL");
        }
    }

    private static JsonObject parse(String body) {
        try {
            JsonElement parsed = JsonParser.parseString(body == null ? "" : body);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    static String text(JsonObject object, String field) {
        JsonElement value = object.get(field);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    static String form(Map<String, String> params) {
        return params.entrySet().stream().map(e -> formEncode(e.getKey()) + "=" + formEncode(e.getValue()))
                .collect(Collectors.joining("&"));
    }

    static String formEncode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static String stripSlash(String url) {
        String out = url.strip();
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }
}
