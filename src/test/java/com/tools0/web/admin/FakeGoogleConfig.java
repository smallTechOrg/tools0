package com.tools0.web.admin;

import com.tools0.source.drive.FakeDriveClient;
import com.tools0.source.gmail.FakeTokenSource;
import com.tools0.source.drive.FakeGoogleOAuth;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** Replaces the two Google network edges with fakes in a full application context. */
@TestConfiguration
public class FakeGoogleConfig {

    @Bean
    @Primary
    FakeDriveClient fakeDriveClient() {
        return new FakeDriveClient();
    }

    @Bean
    @Primary
    FakeGoogleOAuth fakeGoogleOAuth() {
        return new FakeGoogleOAuth();
    }

    @Bean
    @Primary
    FakeTokenSource fakeTokenSource() {
        return new FakeTokenSource();
    }
}
