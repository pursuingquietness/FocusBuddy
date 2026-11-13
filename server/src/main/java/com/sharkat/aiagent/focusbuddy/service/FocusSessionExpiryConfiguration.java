package com.sharkat.aiagent.focusbuddy.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Bounded expiry scheduling for FocusBuddy. Disabling {@code focusbuddy.expiry.enabled}
 * also removes the job, so the timer still works through the lazy expiry in user actions.
 */
@Configuration(proxyBeanMethods = false)
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@ConditionalOnProperty(prefix = "focusbuddy.expiry", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableScheduling
public class FocusSessionExpiryConfiguration {
}
