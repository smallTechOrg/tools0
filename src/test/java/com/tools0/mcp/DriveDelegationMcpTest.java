package com.tools0.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tools0.IntegrationTest;
import com.tools0.source.SyncService;
import com.tools0.source.drive.DriveClient;
import com.tools0.source.drive.DriveConnection;
import com.tools0.source.drive.DriveDelegation;
import com.tools0.source.drive.DriveText;
import com.tools0.source.drive.FakeDriveClient;
import com.tools0.source.gmail.FakeTokenSource;
import com.tools0.source.gmail.GmailConnection;
import com.tools0.source.gmail.GmailKey;
import com.tools0.source.gmail.GoogleTokenSource;
import com.tools0.source.gmail.TestKeys;
import com.tools0.web.admin.FakeGoogleConfig;
import com.tools0.zer0.FakeZer0;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** SMA-185: Drive writes act as the requesting user through Workspace domain-wide delegation. */
@AutoConfigureMockMvc
@Import(FakeGoogleConfig.class)
@TestPropertySource(properties = {
        "tools0.google.oauth-client-id=client-id-1",
        "tools0.google.oauth-client-secret=client-secret-1",
        "tools0.encryption-key=dG9vbHMwLXRlc3Qta2V5LTMyLWJ5dGVzLWxvbmchISE="
})
class DriveDelegationMcpTest extends IntegrationTest {

    static final FakeZer0 ZER0 = FakeZer0.shared();
    /** The email FakeZer0's identity carries. */
    static final String CALLER = "ina@smalltech.in";
    static final Instant T0 = Instant.parse("2026-03-01T09:00:00Z");

    @DynamicPropertySource
    static void zer0(DynamicPropertyRegistry registry) {
        registry.add("tools0.zer0.issuer", () -> ZER0.issuer);
    }

    @Autowired MockMvc mvc;
    @Autowired McpTokens tokens;
    @Autowired FakeDriveClient drive;
    @Autowired FakeTokenSource tokenSource;
    @Autowired DriveConnection driveConnection;
    @Autowired GmailConnection gmail;
    @Autowired DriveDelegation delegation;
    @Autowired SyncService syncService;

    String token;

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM mcp_token").update();
        drive.reset();
        tokenSource.reset();
        drive.folder("projects", "Projects", DriveClient.MY_DRIVE);
        drive.putIn(FakeDriveClient.MAIN, "orig-1", "Pricing plan", DriveText.GOOGLE_DOC, T0, "Plans and prices");
        token = tokens.create(tenant.id(), "Zer0", "test").secret();
    }

    @AfterEach
    void letSyncFinish() {
        await().atMost(15, TimeUnit.SECONDS).until(() -> driveConnection.source(tenant.id())
                .map(s -> !syncService.isRunning(tenant.id(), s.id())).orElse(true));
    }

    private void connectOauth() {
        driveConnection.connect(tenant.id(), "asha@example.com", "refresh-token-1");
    }

    /** The tenant pasted its own key and passed "Check access" for these domains. */
    private void delegate(String... domains) {
        gmail.connect(tenant.id(), GmailKey.parse(TestKeys.json()).orElseThrow(), TestKeys.json());
        gmail.setDomains(tenant.id(), List.of(domains));
    }

    private JsonObject call(String tool, Map<String, Object> args) throws Exception {
        String body = mvc.perform(post("/mcp").header("Authorization", "Bearer " + token)
                        .header("X-Zer0-Identity", ZER0.mint(ZER0.identityClaims("smalltech", "editor")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                                + tool + "\",\"arguments\":" + new Gson().toJson(args) + "}}"))
                .andReturn().getResponse().getContentAsString();
        return JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("result");
    }

    private JsonObject ok(String tool, Map<String, Object> args) throws Exception {
        JsonObject result = call(tool, args);
        assertThat(result.get("isError").getAsBoolean()).as(result.toString()).isFalse();
        return result.getAsJsonObject("structuredContent");
    }

    private String error(String tool, Map<String, Object> args) throws Exception {
        JsonObject result = call(tool, args);
        assertThat(result.get("isError").getAsBoolean()).as(result.toString()).isTrue();
        return result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
    }

    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void aFileSharedOnlyWithTheCallerCanBeCopiedAndTheCopyIsTheirs() throws Exception {
        connectOauth();
        delegate("smalltech.in");
        drive.sharedOnlyWith.put("orig-1", Set.of(CALLER));

        JsonObject copy = ok("drive_copy_file", args("file_id", "orig-1", "name", "Pricing v2"));

        assertThat(drive.actors).containsExactly(CALLER);
        assertThat(drive.owners.get(copy.get("file_id").getAsString())).isEqualTo(CALLER);
    }

    @Test
    void withoutDelegationTheSameCopyFailsAsTheConnectedAccountAndNothingImpersonates() throws Exception {
        connectOauth();
        drive.sharedOnlyWith.put("orig-1", Set.of(CALLER));

        assertThat(error("drive_copy_file", args("file_id", "orig-1"))).contains("has no file or folder with that id");

        assertThat(drive.actors).containsExactly("oauth");
        assertThat(tokenSource.requests).isEmpty();
    }

    @Test
    void createAndMoveAlsoActAsTheCaller() throws Exception {
        connectOauth();
        delegate("smalltech.in");

        JsonObject made = ok("drive_create_file", args("kind", "doc", "name", "Plan"));
        ok("drive_move_file", args("file_id", made.get("file_id").getAsString(), "folder_id", "projects"));

        assertThat(drive.actors).containsExactly(CALLER, CALLER);
        assertThat(drive.owners.get(made.get("file_id").getAsString())).isEqualTo(CALLER);
    }

    @Test
    void aCallerOutsideTheWorkspaceDomainFallsBackToTheOauthGrant() throws Exception {
        connectOauth();
        delegate("other-company.com");

        ok("drive_copy_file", args("file_id", "orig-1"));

        assertThat(drive.actors).containsExactly("oauth");
        assertThat(delegation.actAs(tenant.id(), CALLER)).isEmpty();
    }

    @Test
    void aKeyWithoutAVerifiedDomainNeverImpersonatesAnyone() throws Exception {
        connectOauth();
        gmail.connect(tenant.id(), GmailKey.parse(TestKeys.json()).orElseThrow(), TestKeys.json());

        ok("drive_copy_file", args("file_id", "orig-1"));

        assertThat(drive.actors).containsExactly("oauth");
    }

    @Test
    void delegationWorksWithoutAnyDriveConnect() throws Exception {
        delegate("smalltech.in");

        JsonObject copy = ok("drive_copy_file", args("file_id", "orig-1"));

        assertThat(drive.actors).containsExactly(CALLER);
        assertThat(copy.get("index").getAsString()).isEqualTo("not_indexed");
    }

    @Test
    void withNeitherDelegationNorAGrantTheToolSaysDriveIsNotConnected() throws Exception {
        assertThat(error("drive_copy_file", args("file_id", "orig-1")))
                .isEqualTo("Google Drive is not connected in tools0. An admin can connect it on tools0's Sources page.");
    }

    @Test
    void anUnapprovedDriveScopeGivesAMessageNamingTheScopeToAdd() throws Exception {
        connectOauth();
        delegate("smalltech.in");
        drive.delegationRefusal = new FakeDriveClient.DelegationRefusal(GoogleTokenSource.driveDelegation(CALLER));

        String message = error("drive_copy_file", args("file_id", "orig-1"));

        assertThat(message).contains("https://www.googleapis.com/auth/drive", "Domain-wide delegation", CALLER);
    }

    @Test
    void oneTenantsDomainsNeverLetItActAsAnotherTenantsPeople() throws Exception {
        long other = tenants.create("rival", "Rival").id();
        // Tenant A (smalltech) is verified for smalltech.in; tenant B for rival.com. Both have a key.
        delegate("smalltech.in");
        gmail.connect(other, GmailKey.parse(TestKeys.json()).orElseThrow(), TestKeys.json());
        gmail.setDomains(other, List.of("rival.com"));

        assertThat(delegation.actAs(tenant.id(), CALLER)).contains(CALLER);
        assertThat(delegation.actAs(tenant.id(), "bob@rival.com")).isEmpty();
        assertThat(delegation.actAs(other, "bob@rival.com")).contains("bob@rival.com");
        assertThat(delegation.actAs(other, CALLER)).isEmpty();
        assertThat(gmail.mayActAs(other, CALLER)).isTrue(); // own key: Google itself scopes it to the key's domains
        assertThat(delegation.domains(tenant.id())).containsExactly("smalltech.in");
    }

    @Test
    void consumerDomainsAreNeverStoredOrImpersonated() {
        delegate("gmail.com", "googlemail.com", "smalltech.in");

        assertThat(gmail.domains(tenant.id())).containsExactly("smalltech.in");
        assertThat(delegation.actAs(tenant.id(), "someone@gmail.com")).isEqualTo(Optional.empty());
    }
}
