package com.sharkat.aiagent;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("prod")
@AutoConfigureMockMvc
@SpringBootTest(classes = FocusBuddyApplication.class, properties = {
        "spring.config.location=classpath:/application.yml",
        "spring.ai.dashscope.api-key=not-configured",
        "focusbuddy.expiry.enabled=false"
})
class FocusBuddyApplicationTests {
    @Autowired
    private MockMvc http;

    @Test
    void productionExposesHealthAtTheApiContextPath() throws Exception {
        http.perform(get("/api/health").contextPath("/api"))
                .andExpect(status().isOk())
                .andExpect(content().string("ok"));
    }
}
