package com.tools0.web.slack;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.tools0.tenant.Tenant;
import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;

/** The public landing page, the redacted health check and the Start checklist. */
class OnboardingTest extends MultiTenantTest {

    Tenant acme;
    MockHttpSession session;

    @BeforeEach
    void installAndSignIn() throws Exception {
        slack.user("UINSTALLER", "Ina", "ina@acme.example");
        slack.user("UBOTACME", "tools0 helper", null);
        install();
        acme = tenants.findBySlackTeamId("T_ACME").orElseThrow();
        session = signInAs(acme.id());
    }

    private String html(String url) throws Exception {
        return mvc.perform(get(url).session(session).accept(HTML)).andReturn().getResponse().getContentAsString();
    }

    // ---- public pages ----

    @Test
    void theLandingPageHasTheInstallButtonAndASignInLinkAndNamesNoCompany() throws Exception {
        String html = mvc.perform(get("/")).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("href=\"/slack/install\"").contains("Add to Slack").contains("href=\"/admin/login\"")
                .contains("Sign in");
        assertThat(html).doesNotContain("smallTech").doesNotContain("Acme").doesNotContain("pending corrections")
                .doesNotContain("documents indexed");
        assertThat(mvc.perform(get("/")).andReturn().getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void healthSaysOnlyStatusAndVersionWithNoTenantNamesOrCounts() throws Exception {
        MvcResult result = mvc.perform(get("/health")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentAsString()).isEqualTo("{\"status\":\"ok\",\"version\":\"dev\"}");
    }

    // ---- the checklist ----

    @Test
    void theStartPageShowsSlackConnectedEverySourceWithALinkAndTheBudget() throws Exception {
        tenants.setMonthlyBudget(acme.id(), new BigDecimal("25"));

        String html = html("/admin/start");

        assertThat(html).contains("Slack is connected").contains("tools0 helper").contains("Acme Inc.");
        for (String anchor : new String[] {"drive", "linear", "trello", "grain", "figma", "slack", "gmail"}) {
            assertThat(html).contains("href=\"/admin/sources#" + anchor + "\"");
        }
        assertThat(html).contains("Google Drive").contains("Linear").contains("Trello").contains("Grain").contains("Figma")
                .contains("Slack history").contains("Gmail").contains("Not set up");
        assertThat(html).contains("/invite @tools0").contains("Try it").contains("Admins");
        assertThat(html).containsPattern("spent \\$<span>0\\.00</span><span> of the \\$<span>25\\.00</span> monthly cap");
        assertThat(html).contains("decided in Zer0").doesNotContain("Add admin").doesNotContain("admins/add");
    }

    @Test
    void startIsFirstInTheNavigationAndEveryAdminPageHasItWithSignOut() throws Exception {
        for (String page : new String[] {"/admin/start", "/admin/sources", "/admin/channels", "/admin/corrections",
                "/admin/insights", "/admin/costs"}) {
            String html = html(page);
            assertThat(html).as(page).contains("href=\"/admin/start\"").contains("action=\"/admin/logout\"");
            assertThat(html.indexOf("href=\"/admin/start\"")).as(page)
                    .isLessThan(html.indexOf("href=\"/admin/sources\""));
        }
    }

    @Test
    void theStartPageShowsAReinstallLinkWhenTools0WasRemovedFromSlack() throws Exception {
        workspaces.markRevoked("T_ACME");

        String html = html("/admin/start");

        assertThat(html).contains("Slack is not connected").contains("href=\"/slack/install\"");
    }

    // ---- admins are managed in Zer0 ----

    @Test
    void theOldAdminEmailFormsAreGone() throws Exception {
        assertThat(mvc.perform(form("/admin/start/admins/add", session).param("email", "x@acme.example")).andReturn()
                .getResponse().getStatus()).isEqualTo(404);
        assertThat(mvc.perform(post("/admin/start/admins/add").param("email", "x@acme.example").accept(HTML))
                .andReturn().getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void installingNoLongerMakesTheInstallerAnAdmin() {
        assertThat(jdbc.sql("SELECT count(*) FROM tenant WHERE id = :t AND admin_emails IS NOT NULL")
                .param("t", acme.id()).query(Long.class).single()).isZero();
    }

    @Test
    void theTeamNameFromSlackIsEscapedOnThePages() throws Exception {
        jdbc.sql("UPDATE tenant SET name = :n WHERE id = :t").param("n", "<img src=x onerror=alert(1)>")
                .param("t", acme.id()).update();

        assertThat(html("/admin/start")).doesNotContain("<img src=x").contains("&lt;img src=x");
    }
}
