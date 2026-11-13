package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.identity.LocalIdentityConfiguration;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.UserPreferenceRepository;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.model.UserPreference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "FOCUSBUDDY_PG_TEST", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserPreferenceApiPostgresTest {
    private static final String ENDPOINT = "/api/focusbuddy/preferences";
    private final String schema = "focusbuddy_pref_api_it_" + UUID.randomUUID().toString().replace("-", "");
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private DriverManagerDataSource dataSource;
    private UserPreferenceRepository preferences;
    private long userA;
    private long userB;

    @BeforeAll
    void migrateOnlyThisTestsSchema() throws Exception {
        String url = System.getenv("FOCUSBUDDY_TEST_JDBC_URL");
        assertThat(url).isEqualTo("jdbc:postgresql://127.0.0.1:5432/sharkat");
        dataSource = new DriverManagerDataSource(url, System.getenv("FOCUSBUDDY_TEST_JDBC_USERNAME"),
                System.getenv("FOCUSBUDDY_TEST_JDBC_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("sharkat");
        for (String file : List.of("V001__create_core_tables.sql", "V002__create_user_preference.sql")) {
            try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
                try {
                    statement.execute(Files.readString(Path.of("src/main/resources/db/focusbuddy", file)).replace("focusbuddy", schema));
                } catch (Exception failure) {
                    statement.execute("ROLLBACK");
                    throw failure;
                }
            }
        }
        preferences = new UserPreferenceRepository(jdbc, schema);
    }

    @BeforeEach
    void createFreshUserIdentities() {
        userA = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('Preference HTTP A') RETURNING id", Long.class);
        userB = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('Preference HTTP B') RETURNING id", Long.class);
    }

    private WebApplicationContextRunner runner(long userId) {
        return runner(userId, preferences);
    }

    private WebApplicationContextRunner runner(long userId, UserPreferenceRepository repository) {
        return new WebApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("focusbuddy-dev"))
                .withUserConfiguration(WebConfiguration.class, LocalIdentityConfiguration.class, UserPreferenceService.class,
                        UserPreferenceController.class, UserPreferenceExceptionHandler.class)
                .withBean(AppUserRepository.class, () -> new AppUserRepository(jdbc, schema))
                .withBean(UserPreferenceRepository.class, () -> repository)
                .withBean(ObjectMapper.class, () -> json)
                .withBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(dataSource))
                .withPropertyValues("server.address=127.0.0.1", "server.forward-headers-strategy=none", "focusbuddy.dev.user-id=" + userId);
    }

    private MockMvc mvc(WebApplicationContext context) {
        assertThat(context).isNotNull();
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    private MockHttpServletRequestBuilder request() {
        return get(ENDPOINT).contextPath("/api").with(servlet -> {
            servlet.setRemoteAddr("127.0.0.1");
            servlet.setLocalAddr("127.0.0.1");
            return servlet;
        });
    }

    private MockHttpServletRequestBuilder write(String body) {
        return put(ENDPOINT).contextPath("/api").contentType("application/json").content(body).with(servlet -> {
            servlet.setRemoteAddr("127.0.0.1");
            servlet.setLocalAddr("127.0.0.1");
            return servlet;
        });
    }

    private MockHttpServletRequestBuilder remove(String key) {
        return delete(ENDPOINT).contextPath("/api").param("key", key).with(servlet -> {
            servlet.setRemoteAddr("127.0.0.1");
            servlet.setLocalAddr("127.0.0.1");
            return servlet;
        });
    }

    @Test
    void deleteIsVisibleToFreshServiceContextsAndPreservesOtherKeysOwnersAndCoreHistory() {
        preferences.save(userA, "reply_style", "简短");
        var legacy = preferences.save(userA, "focus_minutes", "5");
        var other = preferences.save(userB, "reply_style", "详细");
        long task = jdbc.queryForObject("INSERT INTO " + schema + ".task(user_id,client_request_id,request_fingerprint,title)"
                        + " VALUES (?,?,?,?) RETURNING id", Long.class, userA, UUID.randomUUID(), "b".repeat(64), "Keep task history");
        jdbc.update("INSERT INTO " + schema + ".task_step(task_id,user_id,step_order,description)"
                + " VALUES (?,?,1,'First step'),(?,?,2,'Second step')", task, userA, task, userA);
        jdbc.update("INSERT INTO " + schema + ".focus_session(task_id,user_id,duration_seconds,remaining_seconds) VALUES (?,?,60,60)",
                task, userA);
        jdbc.update("INSERT INTO " + schema + ".task_event(task_id,user_id,event_type,actor_type,payload_json)"
                + " VALUES (?,?,'TASK_CREATED','USER','{}'::jsonb)", task, userA);
        var before = coreRows();
        runner(userA).run(context -> {
            var client = mvc(context);
            client.perform(remove("reply_style")).andExpect(status().isNoContent())
                    .andExpect(header().string("Cache-Control", "no-store")).andExpect(content().string(""));
            client.perform(remove("reply_style")).andExpect(status().isNoContent());
            client.perform(request()).andExpect(status().isOk())
                    .andExpect(content().json("[{\"key\":\"focus_minutes\",\"value\":\"5\",\"source\":\"USER\"}]"));
        });
        assertThat(preferences.findAllByUserId(userA)).containsExactly(legacy);
        assertThat(preferences.findAllByUserId(userB)).containsExactly(other);
        assertThat(coreRows()).isEqualTo(before);
        // A new request context creates fresh identity/service instances over the same persistent rows.
        runner(userA).run(context -> {
            var client = mvc(context);
            client.perform(request()).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].key").value("focus_minutes"));
            client.perform(remove("focus_minutes")).andExpect(status().isNoContent());
        });
        runner(userA).run(context -> mvc(context).perform(request()).andExpect(status().isOk()).andExpect(content().json("[]")));
        assertThat(preferences.findAllByUserId(userB)).containsExactly(other);
        assertThat(coreRows()).isEqualTo(before);
    }

    @Test
    void deleteCannotSelectAnotherOwnerAndCannotBypassTheDisabledUserCheck() {
        var other = preferences.save(userB, "reply_style", "详细");
        runner(userA).run(context -> {
            var client = mvc(context);
            client.perform(remove("reply_style").header("X-User-Id", userB)).andExpect(status().isNoContent());
            client.perform(remove("reply_style").param("user_id", Long.toString(userB))).andExpect(status().isBadRequest());
            client.perform(remove("reply_style' OR 1=1 --")).andExpect(status().isNoContent());
            client.perform(remove("reply_style").header("Forwarded", "for=127.0.0.1")).andExpect(status().isForbidden());
            jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
            client.perform(remove("reply_style")).andExpect(status().isForbidden());
        });
        assertThat(preferences.findAllByUserId(userA)).isEmpty();
        assertThat(preferences.findAllByUserId(userB)).containsExactly(other);
    }

    private Map<String, List<String>> coreRows() {
        var rows = new LinkedHashMap<String, List<String>>();
        for (String table : List.of("app_user", "task", "task_step", "focus_session", "task_event")) {
            rows.put(table, jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + schema + "." + table + " t ORDER BY id", String.class));
        }
        return rows;
    }

    @Test
    void createThenEditPreservesIdSourceAndOtherOwnersWhileRefreshingDatabaseTime() {
        var other = preferences.save(userB, "reply_style", "简短");
        runner(userA).run(context -> {
            var client = mvc(context);
            client.perform(write("{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.source").value("USER"))
                    .andExpect(header().string("Cache-Control", "no-store"));
            var first = preferences.findByKey(userA, "reply_style").orElseThrow();
            assertThat(first.updatedAt()).isNotNull();
            OffsetDateTime oldTime = OffsetDateTime.parse("2000-01-01T00:00:00Z");
            jdbc.update("UPDATE " + schema + ".user_preference SET updated_at=? WHERE user_id=?", oldTime, userA);
            client.perform(write("{\"key\":\"reply_style\",\"value\":\"详细\",\"source\":\"USER\"}").header("X-User-Id", userB))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.value").value("详细"));
            var edited = preferences.findByKey(userA, "reply_style").orElseThrow();
            assertThat(edited.id()).isEqualTo(first.id());
            assertThat(edited.updatedAt().toInstant()).isAfter(oldTime.toInstant());
            assertThat(edited.source()).isEqualTo("USER");
            assertThat(preferences.findAllByUserId(userA)).containsExactly(edited);
            assertThat(preferences.findAllByUserId(userB)).containsExactly(other);
            client.perform(request()).andExpect(status().isOk())
                    .andExpect(content().json("[{\"key\":\"reply_style\",\"value\":\"详细\",\"source\":\"USER\"}]"));
        });
    }

    @Test
    void rejectedWriteCannotOverwriteAnExistingChoiceOrItsSourceAndTime() {
        var original = preferences.save(userA, "reply_style", "详细");
        runner(userA).run(context -> {
            var client = mvc(context);
            for (String body : List.of(
                    "{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"MODEL\"}",
                    "{\"key\":\"focus_minutes\",\"value\":\"5\",\"source\":\"USER\"}",
                    "{\"key\":\"reply_style\",\"value\":\"其他\",\"source\":\"USER\"}",
                    "{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\",\"user_id\":" + userB + "}")) {
                client.perform(write(body)).andExpect(status().isBadRequest());
            }
            client.perform(write("{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\"}")
                    .header("Forwarded", "for=127.0.0.1")).andExpect(status().isForbidden());
            jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
            client.perform(write("{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\"}"))
                    .andExpect(status().isForbidden());
        });
        assertThat(preferences.findAllByUserId(userA)).containsExactly(original);
        assertThat(preferences.findAllByUserId(userB)).isEmpty();
    }

    @Test
    void activeUserLockKeepsDisablingFromRacingAnInFlightWrite() {
        var enteredSave = new CountDownLatch(1);
        var releaseSave = new CountDownLatch(1);
        var blockingRepository = new UserPreferenceRepository(jdbc, schema) {
            @Override
            public UserPreference save(long userId, String key, String value) {
                enteredSave.countDown();
                try {
                    if (!releaseSave.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test did not release save");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(failure);
                }
                return super.save(userId, key, value);
            }
        };
        runner(userA, blockingRepository).run(context -> {
            var client = mvc(context);
            var worker = Executors.newSingleThreadExecutor();
            try {
                var saved = worker.submit(() -> client.perform(write("{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\"}"))
                        .andExpect(status().isOk()));
                try {
                    assertThat(enteredSave.await(5, TimeUnit.SECONDS)).isTrue();
                    try (var connection = dataSource.getConnection(); var statement = connection.createStatement();
                         var disable = connection.prepareStatement("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?")) {
                        connection.setAutoCommit(false);
                        try {
                            statement.execute("SET LOCAL lock_timeout='250ms'");
                            disable.setLong(1, userA);
                            assertThatThrownBy(disable::executeUpdate)
                                    .isInstanceOfSatisfying(SQLException.class,
                                            failure -> assertThat(failure.getSQLState()).isEqualTo("55P03"));
                        } finally {
                            connection.rollback();
                        }
                    }
                } finally {
                    releaseSave.countDown();
                }
                saved.get(10, TimeUnit.SECONDS);
                assertThat(preferences.findByKey(userA, "reply_style").orElseThrow().prefValue()).isEqualTo("简短");
                jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
                client.perform(write("{\"key\":\"reply_style\",\"value\":\"详细\",\"source\":\"USER\"}"))
                        .andExpect(status().isForbidden());
            } finally {
                releaseSave.countDown();
                worker.shutdownNow();
            }
        });
    }

    @Test
    void currentUsersReadTheirOwnSavedValuesWithoutChangingAnyPreferenceRows() {
        preferences.save(userA, "reply_style", "简短 😀");
        preferences.save(userA, "focus_minutes", "5");
        preferences.save(userB, "reply_style", "详细");
        var before = jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + schema + ".user_preference t ORDER BY id", String.class);
        runner(userA).run(context -> {
            var response = mvc(context).perform(request().header("X-User-Id", userB))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn();
            assertThat(json.readTree(response.getResponse().getContentAsByteArray())).isEqualTo(json.readTree("""
                    [{"key":"focus_minutes","value":"5","source":"USER"},
                     {"key":"reply_style","value":"简短 😀","source":"USER"}]
                    """));
        });
        runner(userB).run(context -> mvc(context).perform(request()).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].value").value("详细")));
        assertThat(jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + schema + ".user_preference t ORDER BY id", String.class))
                .isEqualTo(before);
    }

    @Test
    void emptyCurrentUserCannotSelectOtherUsersSavedPreferences() {
        preferences.save(userB, "reply_style", "Only user B");
        runner(userA).run(context -> {
            var client = mvc(context);
            client.perform(request()).andExpect(status().isOk()).andExpect(content().json("[]"));
            client.perform(request().param("user_id", Long.toString(userB))).andExpect(status().isBadRequest());
            client.perform(request().param("userId", Long.toString(userB))).andExpect(status().isBadRequest());
            client.perform(request().header("Forwarded", "for=127.0.0.1")).andExpect(status().isForbidden());
        });
        assertThat(preferences.findAllByUserId(userA)).isEmpty();
        assertThat(preferences.findAllByUserId(userB)).hasSize(1);
    }

    @Test
    void disablingOrDeletingTheCurrentUserTakesEffectOnTheNextRequest() {
        runner(userA).run(context -> {
            var client = mvc(context);
            client.perform(request()).andExpect(status().isOk()).andExpect(content().json("[]"));
            jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
            client.perform(request()).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
            jdbc.update("DELETE FROM " + schema + ".app_user WHERE id=?", userA);
            client.perform(request()).andExpect(status().isForbidden());
        });
    }

    @AfterAll
    void removeOnlyThisTestsSchema() {
        if (jdbc != null) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname=?", Long.class, schema)).isZero();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfiguration { }
}
