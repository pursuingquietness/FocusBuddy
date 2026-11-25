package com.sharkat.aiagent.focusbuddy.repository;

import com.sharkat.aiagent.focusbuddy.model.UserPreference;
import com.sharkat.aiagent.focusbuddy.support.BusinessTestMigrations;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "FOCUSBUDDY_PG_TEST", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserPreferenceRepositoryPostgresTest {
    private static final String MIGRATION = "V002__create_user_preference.sql";
    private static final List<String> CORE_TABLES = List.of("app_user", "task", "task_step", "focus_session", "task_event");
    private List<String> originalTables;
    private final String schema = "focusbuddy_pref_it_" + UUID.randomUUID().toString().replace("-", "");
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private Map<String, List<String>> originalCoreData;
    private long originalUser;

    @BeforeAll
    void migrateOnlyThisTestsSchema() throws Exception {
        String url = System.getenv("FOCUSBUDDY_TEST_JDBC_URL");
        assertThat(url).isEqualTo("jdbc:postgresql://127.0.0.1:5432/sharkat");
        dataSource = new DriverManagerDataSource(url, System.getenv("FOCUSBUDDY_TEST_JDBC_USERNAME"),
                System.getenv("FOCUSBUDDY_TEST_JDBC_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("sharkat");
        BusinessTestMigrations.apply(jdbc, schema, MIGRATION);
        originalUser = newUser();
        long task = jdbc.queryForObject("INSERT INTO " + schema + ".task(user_id,client_request_id,request_fingerprint,title)"
                        + " VALUES (?,?,?,?) RETURNING id", Long.class, originalUser, UUID.randomUUID(), "a".repeat(64), "Existing task");
        jdbc.update("INSERT INTO " + schema + ".task_step(task_id,user_id,step_order,description) VALUES (?,?,1,'Existing step')",
                task, originalUser);
        jdbc.update("INSERT INTO " + schema + ".focus_session(task_id,user_id,duration_seconds,remaining_seconds) VALUES (?,?,60,60)",
                task, originalUser);
        jdbc.update("INSERT INTO " + schema + ".task_event(task_id,user_id,event_type,actor_type,payload_json)"
                + " VALUES (?,?,'TASK_CREATED','USER','{}'::jsonb)", task, originalUser);
        originalCoreData = coreData();
        originalTables = tableNames();
        Path migration = Path.of("src/main/resources/db/focusbuddy", MIGRATION);
        assertThat(migration).as("independent preference migration").isRegularFile();
        executeScript(MIGRATION);
    }

    @Test
    void migrationAddsOnlyPreferencesAndPreservesAllFivePopulatedCoreTables() {
        assertThat(coreData()).isEqualTo(originalCoreData);
        assertThat(originalTables).containsAll(CORE_TABLES).contains("agent_candidate_slot").doesNotContain("user_preference");
        assertThat(tableNames()).containsAll(originalTables).contains("user_preference").hasSize(originalTables.size() + 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".user_preference WHERE user_id=?",
                Long.class, originalUser)).isZero();
    }

    private List<String> tableNames() {
        return jdbc.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema=?"
                + " AND table_type='BASE TABLE'", String.class, schema);
    }

    @Test
    void migrationRejectsReapplicationWithoutChangingExistingRows() {
        var preferencesBefore = jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + schema + ".user_preference t ORDER BY id", String.class);
        assertThatThrownBy(() -> executeScript(MIGRATION)).isInstanceOfSatisfying(SQLException.class,
                failure -> assertThat(failure.getSQLState()).isEqualTo("42P07"));
        assertThat(coreData()).isEqualTo(originalCoreData);
        assertThat(jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + schema + ".user_preference t ORDER BY id", String.class))
                .isEqualTo(preferencesBefore);
    }

    @Test
    void databaseEnforcesPerUserKeyUniquenessAndForeignKey() {
        long userA = newUser();
        long userB = newUser();
        insert(userA, "reply_style", "简短 😀", "USER");
        insert(userB, "reply_style", "详细", "USER");
        assertThatThrownBy(() -> insert(userA, "reply_style", "different", "USER"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(Long.MAX_VALUE, "reply_style", "short", "USER"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".user_preference WHERE user_id IN (?,?)",
                Long.class, userA, userB)).isEqualTo(2);
    }

    @Test
    void databaseRejectsMissingBlankOversizedOrInferredPreferenceData() {
        long owner = newUser();
        for (String key : new String[] {null, "", " \t\n", "k".repeat(65)}) {
            assertThatThrownBy(() -> insert(owner, key, "short", "USER"))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
        for (String value : new String[] {null, "", " \t\n", "v".repeat(1001)}) {
            assertThatThrownBy(() -> insert(owner, "reply_style", value, "USER"))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
        for (String source : new String[] {null, "", "MODEL", "INFERRED"}) {
            assertThatThrownBy(() -> insert(owner, "reply_style", "short", source))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> jdbc.update("INSERT INTO " + schema
                        + ".user_preference(user_id,pref_key,pref_value,source,updated_at) VALUES (?,? ,?,'USER',NULL)",
                owner, "reply_style", "short")).isInstanceOf(DataIntegrityViolationException.class);
        insert(owner, "k".repeat(64), "值".repeat(1000), "USER");
    }

    @Test
    void saveAndEditRoundTripAllFieldsAndRefreshDatabaseTimestampWithoutDuplicatingKey() {
        long owner = newUser();
        var repository = new UserPreferenceRepository(jdbc, schema);
        var saved = repository.save(owner, "reply_style", "简短 😀");
        assertThat(saved.id()).isPositive();
        assertThat(saved.userId()).isEqualTo(owner);
        assertThat(saved.prefKey()).isEqualTo("reply_style");
        assertThat(saved.prefValue()).isEqualTo("简短 😀");
        assertThat(saved.source()).isEqualTo("USER");
        assertThat(saved.updatedAt()).isNotNull();
        assertThat(repository.findByKey(owner, "reply_style")).contains(saved);

        OffsetDateTime previous = OffsetDateTime.parse("2000-01-01T08:00:00+08:00");
        jdbc.update("UPDATE " + schema + ".user_preference SET updated_at=? WHERE user_id=?", previous, owner);
        assertThat(repository.findByKey(owner, "reply_style").orElseThrow().updatedAt().toInstant()).isEqualTo(previous.toInstant());
        var edited = repository.save(owner, "reply_style", "详细说明");
        assertThat(edited.id()).isEqualTo(saved.id());
        assertThat(edited.prefValue()).isEqualTo("详细说明");
        assertThat(edited.source()).isEqualTo("USER");
        assertThat(edited.updatedAt().toInstant()).isAfter(previous.toInstant());
        assertThat(repository.findByKey(owner, "reply_style")).contains(edited);
        assertThat(repository.findAllByUserId(owner)).containsExactly(edited);
    }

    @Test
    void queriesEditsAndDeletesAlwaysStayWithinOneOwner() {
        long userA = newUser();
        long userB = newUser();
        var repository = new UserPreferenceRepository(jdbc, schema);
        assertThat(repository.findByKey(userA, "reply_style")).isEmpty();
        assertThat(repository.findAllByUserId(userA)).isEmpty();
        var other = repository.save(userB, "reply_style", "详细");
        var own = repository.save(userA, "reply_style", "简短");
        var timer = repository.save(userA, "focus_minutes", "5");
        assertThat(repository.findAllByUserId(userA)).extracting(UserPreference::prefKey)
                .containsExactly("focus_minutes", "reply_style");
        assertThat(repository.findByKey(userA, "reply_style")).contains(own);
        assertThat(repository.deleteByKey(userA, "missing")).isZero();
        assertThat(repository.deleteByKey(userA, "reply_style")).isEqualTo(1);
        assertThat(repository.deleteByKey(userA, "reply_style")).isZero();
        assertThat(repository.findByKey(userB, "reply_style")).contains(other);
        assertThat(repository.findAllByUserId(userA)).containsExactly(timer);
        assertThat(repository.deleteAllByUserId(userA)).isEqualTo(1);
        assertThat(repository.deleteAllByUserId(userA)).isZero();
        assertThat(repository.findAllByUserId(userA)).isEmpty();
        assertThat(repository.findAllByUserId(userB)).containsExactly(other);
    }

    @Test
    void boundKeyAndValueCannotBecomeSql() {
        long owner = newUser();
        var repository = new UserPreferenceRepository(jdbc, schema);
        String key = "reply'; DELETE FROM app_user; --";
        String value = "'; DROP SCHEMA public CASCADE; --";
        var saved = repository.save(owner, key, value);
        assertThat(repository.findByKey(owner, key)).contains(saved);
        assertThat(saved.prefValue()).isEqualTo(value);
        assertThat(repository.deleteByKey(owner, "' OR '1'='1")).isZero();
        assertThat(repository.findByKey(owner, key)).contains(saved);
        assertThat(repository.deleteByKey(owner, key)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".app_user WHERE id=?", Long.class, owner)).isEqualTo(1);
    }

    @Test
    void repositoryWritesParticipateInCallerTransactionAndRollBackTogether() {
        long owner = newUser();
        var repository = new UserPreferenceRepository(jdbc, schema);
        var original = repository.save(owner, "reply_style", "简短");
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        transactions.executeWithoutResult(status -> {
            repository.save(owner, "reply_style", "详细");
            repository.save(owner, "focus_minutes", "5");
            repository.deleteByKey(owner, "reply_style");
            status.setRollbackOnly();
        });
        assertThat(repository.findAllByUserId(owner)).containsExactly(original);
        transactions.executeWithoutResult(status -> {
            repository.deleteAllByUserId(owner);
            status.setRollbackOnly();
        });
        assertThat(repository.findAllByUserId(owner)).containsExactly(original);
    }

    @Test
    void concurrentSavesKeepOneRowForSameUserAndKey() throws Exception {
        long owner = newUser();
        var repository = new UserPreferenceRepository(jdbc, schema);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> {
                ready.countDown();
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return repository.save(owner, "reply_style", "简短");
            });
            var second = executor.submit(() -> {
                ready.countDown();
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return repository.save(owner, "reply_style", "详细");
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var savedA = first.get(10, TimeUnit.SECONDS);
            var savedB = second.get(10, TimeUnit.SECONDS);
            assertThat(savedA.id()).isEqualTo(savedB.id());
            assertThat(repository.findAllByUserId(owner)).singleElement().satisfies(saved -> {
                assertThat(saved.id()).isEqualTo(savedA.id());
                assertThat(saved.prefValue()).isIn("简短", "详细");
            });
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void schemaCannotInjectSql() {
        assertThatIllegalArgumentException().isThrownBy(() ->
                new UserPreferenceRepository(jdbc, "public; DROP SCHEMA public CASCADE"));
    }

    private long newUser() {
        return jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('Preference test') RETURNING id",
                Long.class);
    }

    private void insert(long owner, String key, String value, String source) {
        jdbc.update("INSERT INTO " + schema + ".user_preference(user_id,pref_key,pref_value,source) VALUES (?,?,?,?)",
                owner, key, value, source);
    }

    private Map<String, List<String>> coreData() {
        Map<String, List<String>> data = new LinkedHashMap<>();
        for (String table : CORE_TABLES) {
            data.put(table, jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + schema + "." + table
                    + " t WHERE " + (table.equals("app_user") ? "id" : "user_id") + "=? ORDER BY id", String.class, originalUser));
        }
        return data;
    }

    private void executeScript(String filename) throws Exception {
        String sql = Files.readString(Path.of("src/main/resources/db/focusbuddy", filename)).replace("focusbuddy", schema);
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            try {
                statement.execute(sql);
            } catch (SQLException failure) {
                statement.execute("ROLLBACK");
                throw failure;
            }
        }
    }

    @AfterAll
    void removeOnlyThisTestsSchema() {
        if (jdbc != null) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname=?", Long.class, schema)).isZero();
        }
    }
}
