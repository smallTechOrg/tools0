package com.tools0.source.gmail;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * {@link JwtSigner} on the IAM Credentials API: {@code POST /v1/projects/-/serviceAccounts/{SA}:signJwt}, authenticated
 * with the runtime's Application Default Credentials (the Cloud Run service account, scope cloud-platform). The
 * runtime account needs roles/iam.serviceAccountTokenCreator on the signing service account. Never logs a token or
 * Google's error body.
 */
@Component
public class IamJwtSigner implements JwtSigner {

    public static final String IAM_BASE = "https://iamcredentials.googleapis.com";
    private static final String CLOUD_PLATFORM = "https://www.googleapis.com/auth/cloud-platform";
    private static final Logger log = LoggerFactory.getLogger(IamJwtSigner.class);
    private static final Gson GSON = new Gson();

    private final String base;
    private final Supplier<String> accessToken;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    @Autowired
    public IamJwtSigner() {
        this(IAM_BASE, IamJwtSigner::applicationDefaultToken);
    }

    /** For tests: another base URL and a fixed way of getting the caller's token. */
    IamJwtSigner(String base, Supplier<String> accessToken) {
        this.base = base;
        this.accessToken = accessToken;
    }

    @Override
    public String sign(String serviceAccount, String claimsJson) throws IOException {
        String token;
        try {
            token = accessToken.get();
        } catch (RuntimeException e) {
            log.warn("tools0 has no usable Google runtime credentials: {}", e.getClass().getSimpleName());
            throw new OperatorSetupException(OperatorSetupException.cannotSign(serviceAccount));
        }
        JsonObject body = new JsonObject();
        body.addProperty("payload", claimsJson);
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/v1/projects/-/serviceAccounts/"
                        + URLEncoder.encode(serviceAccount, StandardCharsets.UTF_8) + ":signJwt"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body))).build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Google call interrupted");
        } catch (IOException e) {
            throw new IOException("Could not reach Google (" + e.getClass().getSimpleName() + ")");
        }
        int status = response.statusCode();
        if (status == 401 || status == 403 || status == 404 || status == 400) {
            log.warn("IAM signJwt refused for the Workspace service account: HTTP {}", status);
            throw new OperatorSetupException(OperatorSetupException.cannotSign(serviceAccount));
        }
        if (status / 100 != 2) {
            throw new IOException("Google answered HTTP " + status);
        }
        try {
            JsonObject reply = GSON.fromJson(response.body(), JsonObject.class);
            String signed = reply == null || !reply.has("signedJwt") ? null : reply.get("signedJwt").getAsString();
            if (signed == null || signed.isBlank()) {
                throw new IOException("Google sent a reply tools0 could not read");
            }
            return signed;
        } catch (RuntimeException e) {
            throw new IOException("Google sent a reply tools0 could not read");
        }
    }

    private static String applicationDefaultToken() {
        try {
            GoogleCredentials credentials = GoogleCredentials.getApplicationDefault().createScoped(List.of(CLOUD_PLATFORM));
            credentials.refreshIfExpired();
            return credentials.getAccessToken().getTokenValue();
        } catch (IOException e) {
            throw new IllegalStateException("no application default credentials");
        }
    }
}
