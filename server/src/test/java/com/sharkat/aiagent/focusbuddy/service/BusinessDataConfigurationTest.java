package com.sharkat.aiagent.focusbuddy.service;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;

class BusinessDataConfigurationTest {
    @Test
    void ordinaryProfilesDoNotRequireADevelopmentIdentityProvider() {
        new ApplicationContextRunner().withUserConfiguration(BusinessDataConfiguration.class)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(BusinessDataService.class));
    }
}
