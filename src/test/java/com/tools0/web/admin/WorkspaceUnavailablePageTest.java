package com.tools0.web.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.tools0.IntegrationTest;
import com.tools0.source.drive.DriveDelegation;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

/** SMA-185: with no service account configured the section says so, and Drive keeps the OAuth grant. */
@AutoConfigureMockMvc
@Import({FakeGoogleConfig.class, FakeToolClientsConfig.class})
class WorkspaceUnavailablePageTest extends IntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired DriveDelegation delegation;

    @Test
    void theSectionExplainsThereIsNoServiceAccountAndDelegationIsOff() throws Exception {
        String html = mvc.perform(get("/admin/sources")).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("id=\"workspace-unavailable\"", "TOOLS0_GOOGLE_DELEGATION_SERVICE_ACCOUNT")
                .doesNotContain("id=\"workspace-client-id\"");
        assertThat(delegation.active(tenant.id())).isFalse();
    }
}
