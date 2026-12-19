package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanData.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TodayPlanControllerTest {

    private WebApplicationContextRunner runner() {
        return new WebApplicationContextRunner()
                .withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("focusbuddy-dev"))
                .withUserConfiguration(WebConfig.class, TodayPlanController.class);
    }

    private MockMvc mvc(WebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    private View sampleView() {
        var date = LocalDate.parse("2035-06-15");
        return new View(date, 1L, "Asia/Shanghai", 60, "", List.of(), null, null, "b1", false);
    }

    @Test
    void endpointsDelegateAndValidateUuidAndUnknownFields() {
        UUID key = UUID.randomUUID();
        runner().run(context -> {
            var service = context.getBean(TodayPlanService.class);
            when(service.get(LocalDate.parse("2035-06-15"), "Asia/Shanghai")).thenReturn(sampleView());
            when(service.generate(eq(LocalDate.parse("2035-06-15")), any(), any())).thenReturn(sampleView());
            when(service.adjust(eq(LocalDate.parse("2035-06-15")), any(), any())).thenReturn(sampleView());
            when(service.confirm(eq(LocalDate.parse("2035-06-15")), any(), any())).thenReturn(sampleView());
            when(service.estimate(eq(LocalDate.parse("2035-06-15")), eq("Asia/Shanghai"), any())).thenReturn(sampleView());

            var client = mvc(context);
            client.perform(get("/api/focusbuddy/today-plan/2035-06-15?zone=Asia/Shanghai").contextPath("/api"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.budgetMinutes").value(60));

            client.perform(post("/api/focusbuddy/today-plan/2035-06-15/generate").contextPath("/api")
                            .header("Idempotency-Key", key.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"version\":1,\"basis\":\"b1\",\"zone\":\"Asia/Shanghai\",\"budgetMinutes\":60,\"preferenceText\":\"Redis\"}"))
                    .andExpect(status().isOk());

            client.perform(post("/api/focusbuddy/today-plan/2035-06-15/generate").contextPath("/api")
                            .header("Idempotency-Key", "not-a-uuid")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"version\":1,\"basis\":\"b1\",\"zone\":\"Asia/Shanghai\",\"budgetMinutes\":60}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_TODAY_PLAN"));

            client.perform(post("/api/focusbuddy/today-plan/2035-06-15/adjust").contextPath("/api")
                            .header("Idempotency-Key", key.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"version\":1,\"basis\":\"b1\",\"zone\":\"Asia/Shanghai\",\"instruction\":\"只剩一小时了\"}"))
                    .andExpect(status().isOk());

            client.perform(put("/api/focusbuddy/today-plan/2035-06-15/estimate?zone=Asia/Shanghai").contextPath("/api")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"ref\":{\"taskId\":1,\"stepId\":11},\"minutes\":15,\"previousMinutes\":null}"))
                    .andExpect(status().isOk());

            client.perform(post("/api/focusbuddy/today-plan/2035-06-15/confirm").contextPath("/api")
                            .header("Idempotency-Key", key.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"version\":1,\"basis\":\"b1\",\"zone\":\"Asia/Shanghai\",\"unexpected\":true}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        });
    }

    @Test
    void mapsConflictAndForbiddenToConsistentApiErrors() {
        runner().run(context -> {
            var service = context.getBean(TodayPlanService.class);
            when(service.confirm(any(), any(), any())).thenThrow(new BusinessDataException(BusinessDataException.Reason.CONFLICT));
            mvc(context).perform(post("/api/focusbuddy/today-plan/2035-06-15/confirm").contextPath("/api")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"version\":1,\"basis\":\"b1\",\"zone\":\"Asia/Shanghai\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("TODAY_PLAN_CONFLICT"));
        });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfig {
        @Bean
        TodayPlanService todayPlanService() {
            return mock(TodayPlanService.class);
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper().findAndRegisterModules();
        }
    }
}
