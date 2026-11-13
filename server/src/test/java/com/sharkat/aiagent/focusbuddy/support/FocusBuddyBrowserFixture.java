package com.sharkat.aiagent.focusbuddy.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.controller.*;
import com.sharkat.aiagent.focusbuddy.identity.*;
import com.sharkat.aiagent.focusbuddy.repository.*;
import com.sharkat.aiagent.focusbuddy.service.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.*;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.*;
import java.net.InetAddress;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Explicitly launched test-only HTTP server: real production business path, owned schema, no remote model. */
public class FocusBuddyBrowserFixture {
    private static final String SCHEMA = "focusbuddy_ui_it_" + UUID.randomUUID().toString().replace("-", "");
    private static final Path RECEIPT = Path.of("tmp/run/task-workspace-fixture.json");
    private static final Path DROP_RESPONSE = Path.of("tmp/run/task-workspace-drop-response.flag");
    private static final List<Map<String, Object>> REQUESTS = new CopyOnWriteArrayList<>();
    private static final List<String> MODEL_INPUTS = new CopyOnWriteArrayList<>();
    private static final AtomicInteger LOST = new AtomicInteger();
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static long userId;

    public static void main(String[] args) throws Exception {
        if (!"true".equals(System.getenv("FOCUSBUDDY_UI_FIXTURE"))) throw new IllegalStateException("Explicit fixture opt-in required");
        String url = System.getenv("FOCUSBUDDY_TEST_JDBC_URL");
        if (!"jdbc:postgresql://127.0.0.1:5432/sharkat".equals(url)) throw new IllegalStateException("Unexpected database target");
        dataSource = new DriverManagerDataSource(url, System.getenv("FOCUSBUDDY_TEST_JDBC_USERNAME"), System.getenv("FOCUSBUDDY_TEST_JDBC_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        if (!"sharkat".equals(jdbc.queryForObject("SELECT current_database()", String.class))) throw new IllegalStateException("Unexpected connected database");
        if (!SCHEMA.matches("focusbuddy_ui_it_[0-9a-f]{32}")) throw new IllegalStateException("Unsafe schema name");
        try {
            for (String migration : List.of("V001__create_core_tables.sql", "V002__create_user_preference.sql",
                    "V005__task_deadlines.sql", "V006__persistent_task_order.sql")) {
                jdbc.execute(Files.readString(Path.of("src/main/resources/db/focusbuddy", migration)).replace("focusbuddy", SCHEMA));
            }
            userId = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".app_user(display_name) VALUES ('Browser fixture user') RETURNING id", Long.class);
            try (var context = new AnnotationConfigServletWebServerApplicationContext()) {
                context.getEnvironment().setActiveProfiles("focusbuddy-dev");
                context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("fixture", Map.of(
                        "server.address", "127.0.0.1", "server.forward-headers-strategy", "none", "focusbuddy.dev.user-id", userId)));
                context.register(Configuration.class);
                context.refresh();
                record(false);
                System.out.println("Browser fixture ready: http://127.0.0.1:18123/api ; isolated PostgreSQL, fake model; press Enter to close");
                new BufferedReader(new InputStreamReader(System.in)).readLine();
                record(false);
            }
        } finally {
            // The identifier is generated and verified above; never clean the formal schema.
            jdbc.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
            record(true);
        }
    }

    private static void record(boolean cleaned) throws Exception {
        var report = new LinkedHashMap<String, Object>();
        if (Files.exists(RECEIPT)) {
            var previous = JSON.readValue(Files.readString(RECEIPT), LinkedHashMap.class);
            if (SCHEMA.equals(previous.get("schema"))) report.putAll(previous);
        }
        report.put("schema", SCHEMA);
        report.put("userId", userId);
        report.put("requests", REQUESTS);
        report.put("modelInputs", MODEL_INPUTS);
        report.put("simulatedLostResponses", LOST.get());
        report.put("schemaCleaned", cleaned);
        if (!cleaned) {
            var counts = new LinkedHashMap<String, Object>();
            for (String table : List.of("task", "task_step", "task_event", "focus_session")) {
                counts.put(table, jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + "." + table, Long.class));
            }
            report.put("counts", counts);
            report.put("tasks", jdbc.queryForList("SELECT id,title,status,client_request_id FROM " + SCHEMA + ".task ORDER BY id"));
        } else {
            report.put("remainingSchemaCount", jdbc.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname=?", Long.class, SCHEMA));
        }
        Files.writeString(RECEIPT, JSON.writeValueAsString(report));
    }

    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({LocalIdentityConfiguration.class, BusinessDataConfiguration.class, TaskController.class,
            TaskExceptionHandler.class, TaskSuggestionController.class, TaskSuggestionExceptionHandler.class,
            LocalIdentityController.class, UserPreferenceController.class, UserPreferenceExceptionHandler.class,
            UserPreferenceService.class})
    static class Configuration implements WebMvcConfigurer {
        @Bean TomcatServletWebServerFactory servletFactory() throws Exception {
            var factory = new TomcatServletWebServerFactory(18123);
            factory.setAddress(InetAddress.getByName("127.0.0.1"));
            factory.setContextPath("/api");
            return factory;
        }
        @Bean DispatcherServlet dispatcherServlet() { return new DispatcherServlet(); }
        @Bean ServletRegistrationBean<DispatcherServlet> dispatcherRegistration(DispatcherServlet servlet) { return new ServletRegistrationBean<>(servlet, "/"); }
        @Bean ObjectMapper objectMapper() { return JSON; }
        @Bean AppUserRepository users() { return new AppUserRepository(jdbc, SCHEMA); }
        @Bean TaskRepository tasks() { return new TaskRepository(jdbc, SCHEMA); }
        @Bean FocusSessionRepository sessions() { return new FocusSessionRepository(jdbc, SCHEMA); }
        @Bean TaskEventRepository events() { return new TaskEventRepository(jdbc, SCHEMA, JSON); }
        @Bean UserPreferenceRepository preferences() { return new UserPreferenceRepository(jdbc, SCHEMA); }
        @Bean PlatformTransactionManager transactions() { return new DataSourceTransactionManager(dataSource); }
        @Bean(destroyMethod = "shutdownNow") ExecutorService workers() { return new TaskSuggestionConfiguration().taskSuggestionWorkers(); }
        @Bean TaskSuggestionService suggestionService(CurrentUserProvider identity, ExecutorService workers) {
            return new TaskSuggestionService(identity, description -> {
                MODEL_INPUTS.add(description);
                if (description.contains("模拟AI失败")) throw new IllegalStateException("simulated provider failure");
                return """
                        {"title":"组会准备","steps":["打开论文文件","写下一句核心结论"],"suggestedFirstStep":"打开论文文件",
                         "suggestedTimeboxSeconds":120,"reason":"先从一个小动作开始","evidenceRecordIds":[]}
                        """;
            }, JSON, workers, Duration.ofSeconds(2));
        }
        @Override public void addCorsMappings(CorsRegistry registry) {
            registry.addMapping("/**").allowedOrigins("http://127.0.0.1:3001").allowedMethods("GET", "POST", "OPTIONS").allowedHeaders("*");
        }
        @Bean FilterRegistrationBean<Filter> evidenceFilter() {
            Filter filter = (request, response, chain) -> {
                var http = (HttpServletRequest) request;
                var outgoing = (HttpServletResponse) response;
                boolean save = "POST".equals(http.getMethod()) && http.getRequestURI().equals("/api/focusbuddy/tasks");
                if (save && Files.exists(DROP_RESPONSE)) {
                    var cached = new ContentCachingResponseWrapper(outgoing);
                    chain.doFilter(request, cached);
                    if (cached.getStatus() == 200) {
                        Files.delete(DROP_RESPONSE);
                        LOST.incrementAndGet();
                        outgoing.reset();
                        outgoing.setStatus(503);
                        outgoing.setContentType("application/json");
                        outgoing.getWriter().write("{\"code\":\"TEST_RESPONSE_LOST\"}");
                    } else cached.copyBodyToResponse();
                } else chain.doFilter(request, response);
                REQUESTS.add(Map.of("method", http.getMethod(), "path", http.getRequestURI(),
                        "key", Objects.toString(http.getHeader("Idempotency-Key"), ""), "status", outgoing.getStatus()));
                try { record(false); } catch (Exception failure) { throw new ServletException("Could not record fixture evidence", failure); }
            };
            return new FilterRegistrationBean<>(filter);
        }
    }
}
