package com.sharkat.aiagent.focusbuddy.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic entry point for natural timer expiry. It only asks the service for one bounded batch per
 * run; the service does the locking and conditional update, so overlapping or repeated scans cannot
 * produce duplicate events. The app does not guarantee a notification after the browser is closed.
 */
@Component
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@ConditionalOnProperty(prefix = "focusbuddy.expiry", name = "enabled", havingValue = "true", matchIfMissing = true)
public class FocusSessionExpiryJob {
    private static final Logger log = LoggerFactory.getLogger(FocusSessionExpiryJob.class);

    private final FocusSessionService sessions;
    private final int batchSize;

    public FocusSessionExpiryJob(FocusSessionService sessions,
                                 @Value("${focusbuddy.expiry.batch-size:50}") int batchSize) {
        if (batchSize <= 0) throw new IllegalArgumentException("Invalid expiry batch size");
        this.sessions = sessions;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${focusbuddy.expiry.fixed-delay-ms:60000}",
            initialDelayString = "${focusbuddy.expiry.initial-delay-ms:30000}")
    public void expireDueSessions() {
        try {
            int expired = sessions.expireDueSessions(batchSize);
            if (expired > 0) {
                log.info("Focus session expiry scan settled {} due session(s)", expired);
            }
        } catch (RuntimeException failure) {
            log.warn("Focus session expiry scan failed ({}); retrying next round", failure.getClass().getSimpleName());
        }
    }
}
