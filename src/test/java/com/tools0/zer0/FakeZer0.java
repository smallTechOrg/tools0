package com.tools0.zer0;

import com.google.gson.Gson;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A local stand-in for Zer0: RSA keys generated here, OIDC discovery, JWKS and a token endpoint that checks
 * client_secret_basic and PKCE (S256) the way the contract says, on a loopback HTTP server. Tests mint tokens with
 * {@link #mint}. One shared instance, so Spring contexts can point at it.
 */
public final class FakeZer0 {

    public static final String CLIENT_ID = "tools0";
    public static final String CLIENT_SECRET = "zer0-client-secret-1";
    private static final Gson GSON = new Gson();
    private static FakeZer0 shared;

    /** A code Zer0 handed out: the ID token it stands for and the PKCE challenge it was bound to. */
    record Grant(String idToken, String challenge, String redirectUri) {}

    private final HttpServer server;
    public final String issuer;
    private final Map<String, KeyPair> published = new ConcurrentHashMap<>();
    public final KeyPair key;
    public final AtomicInteger jwksFetches = new AtomicInteger();
    private final Map<String, Grant> grants = new ConcurrentHashMap<>();
    public volatile int tokenStatus = 0;
    public volatile String lastTokenAuthorization;
    public volatile Map<String, String> lastTokenForm;
    /** SMA-202: when set, the token exchange for audience github answers 400 with this description. */
    public volatile String githubRefusal;
    /** SMA-219: the key and token lent for audience trello, and how long they last. */
    public static final String TRELLO_KEY = "trello-key-abc";
    public static final String TRELLO_TOKEN = "trello-token-xyz";
    public volatile long trelloExpiresIn = 300;
    /** When set, the token exchange for audience trello answers {@link #trelloRefusalStatus} with this description. */
    public volatile String trelloRefusal;
    public volatile int trelloRefusalStatus = 400;
    /** Every token exchange form for audience trello, oldest first. */
    public final List<Map<String, String>> trelloForms = new java.util.concurrent.CopyOnWriteArrayList<>();

    private FakeZer0() throws IOException {
        key = newKey();
        published.put("k1", key);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        issuer = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/.well-known/openid-configuration", ex -> reply(ex, 200, GSON.toJson(Map.of(
                "issuer", issuer,
                "authorization_endpoint", issuer + "/authorize",
                "token_endpoint", issuer + "/token",
                "jwks_uri", issuer + "/.well-known/jwks.json"))));
        server.createContext("/.well-known/jwks.json", ex -> {
            jwksFetches.incrementAndGet();
            List<Map<String, String>> keys = new ArrayList<>();
            published.forEach((kid, pair) -> {
                RSAPublicKey pub = (RSAPublicKey) pair.getPublic();
                keys.add(Map.of("kty", "RSA", "use", "sig", "alg", "RS256", "kid", kid,
                        "n", b64(unsigned(pub.getModulus().toByteArray())),
                        "e", b64(unsigned(pub.getPublicExponent().toByteArray()))));
            });
            reply(ex, 200, GSON.toJson(Map.of("keys", keys)));
        });
        server.createContext("/token", this::token);
        server.start();
    }

    public static synchronized FakeZer0 shared() {
        if (shared == null) {
            try {
                shared = new FakeZer0();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
        return shared;
    }

    /** Back to one published key, no grants, a working token endpoint. */
    public void reset() {
        published.keySet().removeIf(kid -> !kid.equals("k1"));
        grants.clear();
        tokenStatus = 0;
        githubRefusal = null;
        trelloExpiresIn = 300;
        trelloRefusal = null;
        trelloRefusalStatus = 400;
        trelloForms.clear();
        lastTokenAuthorization = null;
        lastTokenForm = null;
    }

    public static KeyPair newKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Publishes another key in the JWKS (key rotation). */
    public void publish(String kid, KeyPair pair) {
        published.put(kid, pair);
    }

    /** A signed JWT with these claims. */
    public static String mint(Map<String, Object> claims, String kid, PrivateKey signer) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", "RS256");
        header.put("typ", "JWT");
        header.put("kid", kid);
        String signingInput = b64(GSON.toJson(header).getBytes(StandardCharsets.UTF_8)) + "."
                + b64(GSON.toJson(claims).getBytes(StandardCharsets.UTF_8));
        try {
            Signature rs256 = Signature.getInstance("SHA256withRSA");
            rs256.initSign(signer);
            rs256.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + b64(rs256.sign());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Signed with the published key k1. */
    public String mint(Map<String, Object> claims) {
        return mint(claims, "k1", key.getPrivate());
    }

    /** The claims of a valid identity header for tools0. */
    public Map<String, Object> identityClaims(String tenant, String... roles) {
        long now = Instant.now().getEpochSecond();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer);
        claims.put("aud", "tools0");
        claims.put("sub", "u_8f3a");
        claims.put("email", "ina@smalltech.in");
        claims.put("name", "Ina");
        claims.put("tenant", tenant);
        claims.put("roles", List.of(roles));
        claims.put("typ", "zer0-identity");
        claims.put("iat", now);
        claims.put("exp", now + 300);
        claims.put("jti", "j-" + now);
        return claims;
    }

    /** The claims of a valid ID token for tools0's client. */
    public Map<String, Object> idTokenClaims(String nonce, String tenant, String... roles) {
        long now = Instant.now().getEpochSecond();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer);
        claims.put("aud", CLIENT_ID);
        claims.put("sub", "u_8f3a");
        claims.put("email", "ina@smalltech.in");
        claims.put("email_verified", true);
        claims.put("name", "Ina");
        claims.put("nonce", nonce);
        claims.put("tenant", tenant);
        claims.put("roles", List.of(roles));
        claims.put("iat", now);
        claims.put("exp", now + 600);
        return claims;
    }

    /** What Zer0 does after the person signed in: hands out a one-time code bound to this challenge. */
    public String issueCode(String idToken, String codeChallenge, String redirectUri) {
        String code = "code-" + grants.size() + "-" + System.nanoTime();
        grants.put(code, new Grant(idToken, codeChallenge, redirectUri));
        return code;
    }

    private void token(HttpExchange ex) throws IOException {
        String authorization = ex.getRequestHeaders().getFirst("Authorization");
        Map<String, String> form = form(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        // A Sources page render borrows Trello in the background; that exchange is recorded in trelloForms only, so
        // lastTokenForm stays the sign-in or GitHub exchange a test looks at.
        if (!"trello".equals(form.get("audience"))) {
            lastTokenAuthorization = authorization;
            lastTokenForm = form;
        }
        if (tokenStatus != 0) {
            reply(ex, tokenStatus, "{\"error\":\"server_error\"}");
            return;
        }
        String expectedBasic = "Basic " + Base64.getEncoder().encodeToString(
                (CLIENT_ID + ":" + CLIENT_SECRET).getBytes(StandardCharsets.UTF_8));
        if (!expectedBasic.equals(authorization)) {
            reply(ex, 401, "{\"error\":\"invalid_client\"}");
            return;
        }
        if ("urn:ietf:params:oauth:grant-type:token-exchange".equals(form.get("grant_type"))
                && "github".equals(form.get("audience"))) {
            if (githubRefusal != null) {
                reply(ex, 400, GSON.toJson(Map.of("error", "invalid_target", "error_description", githubRefusal)));
                return;
            }
            reply(ex, 200, GSON.toJson(Map.of("access_token", "ghs_borrowed", "issued_token_type",
                    "urn:ietf:params:oauth:token-type:access_token", "token_type", "Bearer", "expires_in", 3600,
                    "scope", form.getOrDefault("scope", ""), "github_account", "smallTechOrg")));
            return;
        }
        if ("urn:ietf:params:oauth:grant-type:token-exchange".equals(form.get("grant_type"))
                && "trello".equals(form.get("audience"))) {
            trelloForms.add(form);
            if (trelloRefusal != null) {
                reply(ex, trelloRefusalStatus, GSON.toJson(Map.of("error", "invalid_target",
                        "error_description", trelloRefusal)));
                return;
            }
            reply(ex, 200, GSON.toJson(Map.of("access_token", TRELLO_TOKEN, "trello_key", TRELLO_KEY,
                    "issued_token_type", "urn:ietf:params:oauth:token-type:access_token", "token_type", "Bearer",
                    "expires_in", trelloExpiresIn, "scope", form.getOrDefault("scope", ""),
                    "trello_account", "asharao")));
            return;
        }
        Grant grant = grants.remove(form.getOrDefault("code", ""));
        if (!"authorization_code".equals(form.get("grant_type")) || grant == null
                || !grant.redirectUri().equals(form.get("redirect_uri"))
                || !grant.challenge().equals(s256(form.getOrDefault("code_verifier", "")))) {
            reply(ex, 400, "{\"error\":\"invalid_grant\"}");
            return;
        }
        reply(ex, 200, GSON.toJson(Map.of("id_token", grant.idToken(), "token_type", "Bearer")));
    }

    static String s256(String verifier) {
        try {
            return b64(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static Map<String, String> form(String body) {
        Map<String, String> params = new LinkedHashMap<>();
        if (body == null || body.isEmpty()) {
            return params;
        }
        for (String pair : body.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                continue;
            }
            params.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return params;
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] unsigned(byte[] bytes) {
        if (bytes.length > 1 && bytes[0] == 0) {
            byte[] out = new byte[bytes.length - 1];
            System.arraycopy(bytes, 1, out, 0, out.length);
            return out;
        }
        return bytes;
    }
}
