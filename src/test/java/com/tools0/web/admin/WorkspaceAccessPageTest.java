package com.tools0.web.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tools0.IntegrationTest;
import com.tools0.source.drive.DriveDelegation;
import com.tools0.source.gmail.FakeGmailClient;
import com.tools0.source.gmail.FakeTokenSource;
import com.tools0.source.gmail.GmailClient.DirectoryUser;
import com.tools0.source.gmail.GmailConnection;
import com.tools0.source.gmail.GmailConnector;
import com.tools0.source.gmail.HttpGmailClient;
import com.tools0.source.gmail.Mailbox;
import com.tools0.source.gmail.TestKeys;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** SMA-185: self-serve Workspace delegation with tools0's own service account, from the Sources page. */
@AutoConfigureMockMvc
@Import({FakeGoogleConfig.class, FakeToolClientsConfig.class})
@TestPropertySource(properties = "tools0.encryption-key=dG9vbHMwLXRlc3Qta2V5LTMyLWJ5dGVzLWxvbmchISE=")
class WorkspaceAccessPageTest extends IntegrationTest {

    /** The signed-in test admin is admin-<tenant id>@example.test. */
    static final String ADMIN = "admin-1@example.test";

    @DynamicPropertySource
    static void platformKey(DynamicPropertyRegistry registry) {
        registry.add("tools0.google.delegation-service-account", () -> TestKeys.EMAIL);
        registry.add("tools0.google.delegation-client-id", () -> TestKeys.CLIENT_ID);
    }

    @Autowired MockMvc mvc;
    @Autowired FakeTokenSource tokenSource;
    @Autowired FakeGmailClient gmailApi;
    @Autowired GmailConnection gmail;
    @Autowired GmailConnector connector;
    @Autowired DriveDelegation delegation;

    MockHttpSession session;

    @BeforeEach
    void setUp() {
        tokenSource.reset();
        gmailApi.reset();
        session = new MockHttpSession();
    }

    @Test
    void theSectionShowsToolsZerosClientIdAndTheExactScopeList() throws Exception {
        String html = page();

        assertThat(html).contains("id=\"workspace\"", "id=\"workspace-client-id\"", "value=\"" + TestKeys.CLIENT_ID + "\"",
                "value=\"https://www.googleapis.com/auth/drive,https://www.googleapis.com/auth/gmail.readonly,"
                        + "https://www.googleapis.com/auth/admin.directory.user.readonly\"",
                "Domain-wide delegation", "action=\"/admin/sources/workspace/check\"", "name=\"adminEmail\"",
                "Drive uses the connected account", "tools0's service account");
        assertThat(html).doesNotContain("PRIVATE KEY")
                .doesNotContain("id=\"workspace-unavailable\"");
    }

    @Test
    void checkAccessTestsEveryScopeStoresTheDomainsAndTurnsDelegationOn() throws Exception {
        gmailApi.directory.add(new DirectoryUser("ana@example.test", "Ana"));
        gmailApi.directory.add(new DirectoryUser("raj@example.org", "Raj")); // a second domain of the same Workspace

        String html = follow(check("admin-1@example.test"));

        assertThat(tokenSource.requests).containsExactly(
                ADMIN + "|" + HttpGmailClient.DRIVE_SCOPE, ADMIN + "|" + HttpGmailClient.GMAIL_SCOPE,
                ADMIN + "|" + HttpGmailClient.DIRECTORY_SCOPE);
        assertThat(gmail.domains(tenant.id())).containsExactlyInAnyOrder("example.test", "example.org");
        assertThat(gmail.adminEmail(tenant.id())).contains(ADMIN);
        assertThat(delegation.actAs(tenant.id(), "ana@example.test")).contains("ana@example.test");
        assertThat(html).contains("id=\"workspace-check\"", "Drive acts as the person", "example.org");
        assertThat(html).doesNotContain("Not authorised");
        assertThat(html).contains("Workspace delegation is active");
    }

    @Test
    void aScopeTheAdminDidNotAuthoriseIsReportedAndDriveStaysOnTheConnectedAccountMessage() throws Exception {
        tokenSource.unauthorisedScopes.add(HttpGmailClient.DRIVE_SCOPE);

        String html = follow(check(ADMIN));

        assertThat(html).contains("Not authorised. Add this scope to tools0&#39;s client in the Admin console.");
        assertThat(gmail.domains(tenant.id())).containsExactly("example.test"); // Gmail scope works: domain proved
        assertThat(delegation.active(tenant.id())).isTrue();
    }

    @Test
    void whenNothingIsAuthorisedNoDomainIsStoredAndNobodyCanBeImpersonated() throws Exception {
        tokenSource.unauthorisedScopes.addAll(List.of(HttpGmailClient.DRIVE_SCOPE, HttpGmailClient.GMAIL_SCOPE,
                HttpGmailClient.DIRECTORY_SCOPE));

        String html = follow(check(ADMIN));

        assertThat(gmail.domains(tenant.id())).isEmpty();
        assertThat(delegation.actAs(tenant.id(), ADMIN)).isEmpty();
        assertThat(html).contains("did not accept tools0").contains("Drive uses the connected account");
    }

    @Test
    void whenToolsZerosOwnAccountCannotBeUsedTheMessageSaysItIsTheOperatorsToFix() throws Exception {
        tokenSource.operatorProblem = true;

        String html = follow(check(ADMIN));

        assertThat(html).contains("tools0 server setting").contains("class=\"card msg error\"")
                .doesNotContain("id=\"workspace-check\"");
        assertThat(gmail.domains(tenant.id())).isEmpty();
    }

    @Test
    void theAdminMustBeOnTheDomainOfThePersonSignedInAndNeverAPersonalAccount() throws Exception {
        for (String email : List.of("boss@rival.com", "someone@gmail.com", "not-an-email")) {
            String html = follow(check(email));
            assertThat(html).as(email).contains("class=\"card msg error\"");
        }
        assertThat(tokenSource.requests).isEmpty(); // Google was never asked
        assertThat(gmail.domains(tenant.id())).isEmpty();
    }

    @Test
    void aTenantWithToolsZerosKeyCanNeverActAsAnotherTenantsPeopleOrReadTheirMail() throws Exception {
        long rival = tenants.create("rival", "Rival").id();
        gmail.setDomains(rival, List.of("rival.com"));
        follow(check(ADMIN)); // this tenant is verified for example.test only

        assertThat(delegation.actAs(tenant.id(), "bob@rival.com")).isEmpty();
        assertThat(delegation.actAs(rival, "ana@example.test")).isEmpty();
        assertThat(gmail.mayActAs(tenant.id(), "bob@rival.com")).isFalse();
        assertThat(gmail.mayActAs(rival, "ana@example.test")).isFalse();

        // Saving a foreign mailbox is refused; a sync of one that got in anyway skips it.
        MvcResult saved = mvc.perform(form("/admin/sources/gmail/mailboxes").param("newMailboxes", "bob@rival.com"))
                .andReturn();
        assertThat(follow(saved)).contains("is not on a domain verified");
        assertThat(gmail.mailboxes(tenant.id())).isEmpty();
        gmail.setMailboxes(tenant.id(), List.of(new Mailbox("bob@rival.com", List.of()),
                new Mailbox("ana@example.test", List.of())));
        gmailApi.put("bob@rival.com", "t1", "h1", "Secret", "rival data", Instant.now());
        gmailApi.put("ana@example.test", "t2", "h1", "Mine", "own data", Instant.now());
        long sourceId = gmail.accessSourceId(tenant.id()).orElseThrow();

        connector.sync(tenant.id(), sourceId);

        assertThat(gmailApi.threadsRead).containsExactly("ana@example.test:t2");
        assertThat(connector.notes(tenant.id())).containsKey("bob@rival.com");
    }

    @Test
    void gmailWorksWithToolsZerosKeyOnceDomainsAreVerified() throws Exception {
        assertThat(gmail.hasAccess(tenant.id())).isFalse();
        follow(check(ADMIN));

        assertThat(gmail.hasAccess(tenant.id())).isTrue();
        assertThat(gmail.usesOwnKey(tenant.id())).isFalse();
        assertThat(gmail.keyJson(tenant.id())).isEqualTo("tools0-keyless:" + TestKeys.EMAIL);
        String html = page();
        assertThat(html).contains("id=\"gmail-connected\"").contains("authorised under Google Workspace access")
                .doesNotContain("id=\"gmail-delegation\"").doesNotContain(TestKeys.KEY_FRAGMENT);
    }

    @Test
    void aTenantsOwnKeyWinsOverToolsZerosAndIsShownInstead() throws Exception {
        String own = TestKeys.json().replace(TestKeys.CLIENT_ID, "998877665544332211000");
        gmail.connect(tenant.id(), com.tools0.source.gmail.GmailKey.parse(own).orElseThrow(), own);

        assertThat(gmail.usesOwnKey(tenant.id())).isTrue();
        assertThat(gmail.keyJson(tenant.id())).isEqualTo(own);
        assertThat(page()).contains("value=\"998877665544332211000\"").contains("Using your own service account");
    }

    // ---- helpers ---------------------------------------------------------------------------

    private String page() throws Exception {
        return mvc.perform(get("/admin/sources").session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private String follow(MvcResult redirect) throws Exception {
        String location = redirect.getResponse().getRedirectedUrl();
        return mvc.perform(get(java.net.URI.create(location.contains("#") ? location.substring(0, location.indexOf('#'))
                : location)).session(session)).andReturn().getResponse().getContentAsString();
    }

    private MvcResult check(String adminEmail) throws Exception {
        return mvc.perform(form("/admin/sources/workspace/check").param("adminEmail", adminEmail)).andReturn();
    }

    private MockHttpServletRequestBuilder form(String path) throws Exception {
        page();
        return post(path).session(session).param("_csrf", (String) session.getAttribute("tools0.csrf"));
    }
}
