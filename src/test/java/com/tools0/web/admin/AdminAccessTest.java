package com.tools0.web.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tools0.IntegrationTest;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The plain test profile: no Zer0, no Google OAuth client, no encryption key. The only way into /admin and the status
 * page is a Zer0 session: no password, no "this machine" shortcut. With one (as a Zer0 sign-in leaves it) the
 * Sources page explains the setup.
 */
@AutoConfigureMockMvc
class AdminAccessTest extends IntegrationTest {

    @Autowired
    MockMvc mvc;

    private static MockHttpServletRequestBuilder anonymous(String remoteAddress, MockHttpServletRequestBuilder request) {
        return request.header(TestAdmin.ANONYMOUS, "1").with(r -> {
            r.setRemoteAddr(remoteAddress);
            return r;
        });
    }

    @Test
    void withoutASessionNobodyGetsInNotEvenThisMachine() throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString("admin:x".getBytes(StandardCharsets.UTF_8));
        for (String remote : new String[] {"127.0.0.1", "::1", "203.0.113.9", "10.0.0.5"}) {
            for (String path : new String[] {"/", "/admin/sources", "/admin/sources/google/connect",
                    "/admin/sources/google/callback", "/admin", "/admin/", "/admin/anything/else", "/admin/model"}) {
                mvc.perform(anonymous(remote, get(path))).andExpect(status().isUnauthorized());
                mvc.perform(anonymous(remote, get(path)).header("Authorization", basic))
                        .andExpect(status().isUnauthorized());
            }
            mvc.perform(anonymous(remote, post("/admin/sources/disconnect"))).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void aBrowserWithoutASessionIsSentToTheSignInPage() throws Exception {
        mvc.perform(anonymous("127.0.0.1", get("/admin/sources")).accept("text/html"))
                .andExpect(redirectedUrl("/admin/login"));
    }

    @Test
    void withoutZer0TheSignInPageSaysSoAndNamesTheSettings() throws Exception {
        String html = mvc.perform(anonymous("127.0.0.1", get("/admin/login"))).andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("not connected to Zer0").contains("TOOLS0_ZER0_ISSUER");
        mvc.perform(anonymous("127.0.0.1", get("/auth/zer0/login"))).andExpect(status().isNotFound());
    }

    @Test
    void healthStaysOpenAndDetailedWhenNotHosted() throws Exception {
        String health = mvc.perform(anonymous("203.0.113.9", get("/health"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(health).contains("\"status\":\"ok\"").contains("\"Google Drive\":{")
                .contains("\"state\":\"OFF\"");
    }

    @Test
    void theStatusPageLinksToSourcesForASignedInAdmin() throws Exception {
        String status = mvc.perform(get("/")).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
        assertThat(status).contains("<a href=\"/admin/sources\">Sources</a>");
        assertThat(status).contains("not connected — connect it on the Sources page");
    }

    @Test
    void setupIncompleteNamesEveryMissingSettingAndTheRedirectUriAndOffersNoConnectButton() throws Exception {
        String html = mvc.perform(get("/admin/sources")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("id=\"setup-incomplete\"")
                .contains("<code>TOOLS0_GOOGLE_OAUTH_CLIENT_ID</code>")
                .contains("<code>TOOLS0_GOOGLE_OAUTH_CLIENT_SECRET</code>")
                .contains("<code>TOOLS0_ENCRYPTION_KEY</code>")
                .contains("openssl rand -base64 32")
                .contains("<code>http://localhost:8080/admin/sources/google/callback</code>");
        assertThat(html).doesNotContain("Connect Google Drive").doesNotContain("/admin/sources/google/connect")
                .doesNotContain("id=\"not-connected\"").doesNotContain("id=\"connected\"");
    }

    @Test
    void connectingIsNotPossibleUntilSetupIsComplete() throws Exception {
        mvc.perform(get("/admin/sources/google/connect")).andExpect(status().isFound())
                .andExpect(redirectedUrl("/admin/sources"));
    }
}
