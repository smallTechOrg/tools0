package com.tools0.zer0;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Verifies tokens Zer0 signs (contract v1): RS256 with a key from Zer0's JWKS, {@code iss}, {@code aud},
 * {@code exp}/{@code iat} with 60 s skew, and per kind {@code typ} (identity header) or {@code nonce} (ID token).
 * A failure is a {@link Invalid} with a short reason that never contains the token.
 */
@Component
public class Zer0Tokens {

    public static final String IDENTITY_TYP = "zer0-identity";
    static final Duration SKEW = Duration.ofSeconds(60);
    static final Duration MAX_IDENTITY_LIFETIME = Duration.ofSeconds(300);
    static final Duration MAX_ID_TOKEN_LIFETIME = Duration.ofMinutes(10);
    static final int MAX_TOKEN_LENGTH = 16 * 1024;
    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{1,30}");

    /** A verified person: who, which Zer0 tenant, and their roles for tools0 there. */
    public record Identity(String sub, String email, String name, String tenant, List<String> roles,
            String slackUserId, String token) {

        /** Without the raw token (tests, sign-in). */
        public Identity(String sub, String email, String name, String tenant, List<String> roles, String slackUserId) {
            this(sub, email, name, tenant, roles, slackUserId, null);
        }

        /** The raw identity JWT is never printed. */
        @Override
        public String toString() {
            return "Identity[sub=" + sub + ", tenant=" + tenant + ", roles=" + roles + "]";
        }

        /** True when the person holds at least this role (viewer < editor < admin). */
        public boolean atLeast(Role needed) {
            return Role.highest(roles).map(r -> r.ordinal() >= needed.ordinal()).orElse(false);
        }
    }

    /** Zer0's agent roles in order. */
    public enum Role {
        VIEWER, EDITOR, ADMIN;

        public static Optional<Role> parse(String value) {
            if (value == null) {
                return Optional.empty();
            }
            return switch (value.strip()) {
                case "viewer" -> Optional.of(VIEWER);
                case "editor" -> Optional.of(EDITOR);
                case "admin" -> Optional.of(ADMIN);
                default -> Optional.empty();
            };
        }

        public static Optional<Role> highest(List<String> roles) {
            return roles == null ? Optional.empty()
                    : roles.stream().map(Role::parse).flatMap(Optional::stream).max(Enum::compareTo);
        }

        public String label() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** The token is not acceptable; {@link #getMessage()} says why in a few words. */
    public static class Invalid extends Exception {
        public Invalid(String reason) {
            super(reason);
        }
    }

    private final Zer0Issuer issuer;
    private final Clock clock;

    public Zer0Tokens(Zer0Issuer issuer, Clock clock) {
        this.issuer = issuer;
        this.clock = clock;
    }

    /** An {@code X-Zer0-Identity} header: {@code aud} = tools0, {@code typ} = zer0-identity. */
    public Identity verifyIdentity(String jwt) throws Invalid {
        JsonObject claims = verify(jwt, Zer0Properties.AGENT, MAX_IDENTITY_LIFETIME);
        if (!IDENTITY_TYP.equals(text(claims, "typ"))) {
            throw new Invalid("wrong typ");
        }
        Identity who = identity(claims);
        // Kept so tools can trade it at Zer0 for borrowed access (SMA-202: GitHub), never logged.
        return new Identity(who.sub(), who.email(), who.name(), who.tenant(), who.roles(), who.slackUserId(), jwt);
    }

    /** An ID token from the sign-in: {@code aud} = our client id, and the nonce we sent. */
    public Identity verifyIdToken(String jwt, String expectedNonce) throws Invalid {
        String clientId = issuer.properties().clientId();
        JsonObject claims = verify(jwt, clientId == null ? "" : clientId.strip(), MAX_ID_TOKEN_LIFETIME);
        String nonce = text(claims, "nonce");
        if (expectedNonce == null || nonce == null || !java.security.MessageDigest.isEqual(
                nonce.getBytes(StandardCharsets.UTF_8), expectedNonce.getBytes(StandardCharsets.UTF_8))) {
            throw new Invalid("nonce mismatch");
        }
        JsonElement verified = claims.get("email_verified");
        if (verified != null && verified.isJsonPrimitive() && !verified.getAsBoolean()) {
            throw new Invalid("email not verified");
        }
        return identity(claims);
    }

    private JsonObject verify(String jwt, String audience, Duration maxLifetime) throws Invalid {
        if (!issuer.properties().enabled()) {
            throw new Invalid("Zer0 is not configured");
        }
        if (jwt == null || jwt.isBlank() || jwt.length() > MAX_TOKEN_LENGTH) {
            throw new Invalid("malformed token");
        }
        String[] parts = jwt.strip().split("\\.", -1);
        if (parts.length != 3) {
            throw new Invalid("malformed token");
        }
        JsonObject header = decode(parts[0]);
        JsonObject claims = decode(parts[1]);
        byte[] signature;
        try {
            signature = Base64.getUrlDecoder().decode(parts[2]);
        } catch (IllegalArgumentException e) {
            throw new Invalid("malformed token");
        }
        if (!"RS256".equals(text(header, "alg"))) {
            throw new Invalid("unsupported alg");
        }
        String kid = text(header, "kid");
        if (kid == null) {
            throw new Invalid("no kid");
        }
        PublicKey key;
        try {
            key = issuer.key(kid).orElseThrow(() -> new Invalid("unknown kid"));
        } catch (IOException e) {
            throw new Invalid("Zer0 keys unavailable");
        }
        try {
            Signature rs256 = Signature.getInstance("SHA256withRSA");
            rs256.initVerify(key);
            rs256.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!rs256.verify(signature)) {
                throw new Invalid("bad signature");
            }
        } catch (GeneralSecurityException e) {
            throw new Invalid("bad signature");
        }
        String iss = text(claims, "iss");
        if (iss == null || !stripSlash(iss).equals(issuer.properties().issuerUrl())) {
            throw new Invalid("wrong iss");
        }
        if (!audienceMatches(claims.get("aud"), audience)) {
            throw new Invalid("wrong aud");
        }
        Instant now = clock.instant();
        Long exp = number(claims, "exp");
        Long iat = number(claims, "iat");
        if (exp == null || iat == null) {
            throw new Invalid("missing exp or iat");
        }
        if (!Instant.ofEpochSecond(exp).plus(SKEW).isAfter(now)) {
            throw new Invalid("expired");
        }
        if (Instant.ofEpochSecond(iat).minus(SKEW).isAfter(now)) {
            throw new Invalid("issued in the future");
        }
        if (exp - iat > maxLifetime.toSeconds() || exp < iat) {
            throw new Invalid("lifetime too long");
        }
        if (text(claims, "sub") == null || text(claims, "sub").isBlank()) {
            throw new Invalid("no sub");
        }
        String tenant = text(claims, "tenant");
        if (tenant == null || !SLUG.matcher(tenant).matches()) {
            throw new Invalid("no valid tenant");
        }
        return claims;
    }

    private static boolean audienceMatches(JsonElement aud, String expected) {
        if (aud == null || expected == null || expected.isEmpty()) {
            return false;
        }
        if (aud.isJsonPrimitive()) {
            return expected.equals(aud.getAsString());
        }
        if (aud.isJsonArray()) {
            for (JsonElement e : aud.getAsJsonArray()) {
                if (e.isJsonPrimitive() && expected.equals(e.getAsString())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Identity identity(JsonObject claims) {
        List<String> roles = new ArrayList<>();
        if (claims.get("roles") instanceof JsonArray array) {
            for (JsonElement e : array) {
                if (e.isJsonPrimitive()) {
                    roles.add(e.getAsString());
                }
            }
        }
        return new Identity(text(claims, "sub"), text(claims, "email"), text(claims, "name"), text(claims, "tenant"),
                List.copyOf(roles), text(claims, "slack_user_id"));
    }

    private static JsonObject decode(String part) throws Invalid {
        try {
            JsonElement parsed = JsonParser.parseString(
                    new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) {
                throw new Invalid("malformed token");
            }
            return parsed.getAsJsonObject();
        } catch (RuntimeException e) {
            throw new Invalid("malformed token");
        }
    }

    private static String text(JsonObject object, String field) {
        JsonElement value = object.get(field);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    private static Long number(JsonObject object, String field) {
        JsonElement value = object.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            return null;
        }
        return value.getAsLong();
    }

    private static String stripSlash(String url) {
        String out = url.strip();
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }
}
