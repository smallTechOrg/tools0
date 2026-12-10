package com.tools0.source.gmail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The real IAM Credentials signer against a local stand-in for signJwt. */
class IamJwtSignerTest {

    static final String SA = "tools0-workspace@project.iam.gserviceaccount.com";

    HttpServer server;
    final List<String> paths = new ArrayList<>();
    final List<String> authorizations = new ArrayList<>();
    final List<String> bodies = new ArrayList<>();
    volatile int status = 200;
    volatile String reply = "{\"keyId\":\"k1\",\"signedJwt\":\"header.payload.signature\"}";

    IamJwtSigner signer() {
        return new IamJwtSigner("http://127.0.0.1:" + server.getAddress().getPort(), () -> "runtime-token");
    }

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath());
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void signsTheClaimsAsTheServiceAccountWithTheRuntimesToken() throws Exception {
        String jwt = signer().sign(SA, "{\"iss\":\"x\",\"sub\":\"ana@example.com\"}");

        assertThat(jwt).isEqualTo("header.payload.signature");
        assertThat(paths).containsExactly("POST /v1/projects/-/serviceAccounts/"
                + "tools0-workspace%40project.iam.gserviceaccount.com:signJwt");
        assertThat(authorizations).containsExactly("Bearer runtime-token");
        JsonObject body = JsonParser.parseString(bodies.get(0)).getAsJsonObject();
        assertThat(body.get("payload").getAsString()).isEqualTo("{\"iss\":\"x\",\"sub\":\"ana@example.com\"}");
    }

    @Test
    void aRefusedSigningIsAnOperatorSetupProblemNamingNoGoogleText() {
        for (int refused : new int[] {400, 401, 403, 404}) {
            status = refused;
            reply = "{\"error\":{\"message\":\"Permission 'iam.serviceAccounts.signJwt' denied SECRET-BODY\"}}";

            assertThatThrownBy(() -> signer().sign(SA, "{}"))
                    .isInstanceOf(OperatorSetupException.class)
                    .hasMessage(OperatorSetupException.cannotSign(SA))
                    .hasMessageContaining("tools0 server setting").hasMessageContaining("Token Creator")
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("SECRET-BODY"));
        }
    }

    @Test
    void missingRuntimeCredentialsAreAnOperatorSetupProblemToo() {
        IamJwtSigner none = new IamJwtSigner("http://127.0.0.1:1", () -> {
            throw new IllegalStateException("no application default credentials");
        });

        assertThatThrownBy(() -> none.sign(SA, "{}")).isInstanceOf(OperatorSetupException.class);
        assertThat(paths).isEmpty();
    }

    @Test
    void otherFailuresAreOrdinaryErrors() {
        status = 500;
        assertThatThrownBy(() -> signer().sign(SA, "{}")).isExactlyInstanceOf(IOException.class)
                .hasMessage("Google answered HTTP 500");
        status = 200;
        reply = "{}";
        assertThatThrownBy(() -> signer().sign(SA, "{}")).isExactlyInstanceOf(IOException.class);
    }
}
