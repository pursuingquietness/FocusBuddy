package com.sharkat.aiagent.focusbuddy.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import com.sharkat.aiagent.focusbuddy.service.FocusSessionService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class FocusBuddyToolConfiguration {
    /** Inject by @Qualifier("focusBuddyTools"); never aggregate legacy tools or MCP providers here. */
    @Bean
    ToolCallback[] focusBuddyTools(BusinessDataService tasks, FocusSessionService sessions, Clock clock,
                                  CurrentUserProvider identity, ObjectMapper mapper, UserPreferenceService preferences,
                                  TaskHistoryService history) {
        // Keep callbacks inside the named array: individual callback beans can enter legacy array injection.
        return new ToolCallback[]{new TaskStatusTool(tasks, sessions, clock, mapper), new CreateMicroTaskTool(tasks, identity, mapper),
                new UserPreferenceTool(preferences, mapper), new RecentTaskRecordsTool(history, mapper)};
    }
}
