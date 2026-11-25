package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.repository.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class BusinessDataConfiguration {
    // Ordinary profiles do not yet have a trusted identity provider. Keep their startup unchanged.
    @Bean
    BusinessDataService businessDataService(CurrentUserProvider identity, AppUserRepository users, TaskRepository tasks,
                                           FocusSessionRepository sessions, TaskEventRepository events,
                                           PlatformTransactionManager transactionManager,
                                           AgentTaskConfirmationRepository confirmations) {
        return new BusinessDataService(identity, users, tasks, sessions, events, transactionManager, confirmations);
    }

    // Server time is the only timer authority; tests replace this bean with a fixed clock.
    @Bean
    Clock focusBuddyClock() {
        return Clock.systemUTC();
    }

    @Bean
    FocusSessionService focusSessionService(CurrentUserProvider identity, AppUserRepository users, TaskRepository tasks,
                                           FocusSessionRepository sessions, TaskEventRepository events,
                                           PlatformTransactionManager transactionManager, Clock focusBuddyClock) {
        return new FocusSessionService(identity, users, tasks, sessions, events, transactionManager, focusBuddyClock);
    }
}
