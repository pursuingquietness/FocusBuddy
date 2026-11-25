package com.sharkat.aiagent.focusbuddy.repository;

import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.support.BusinessTestMigrations;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "FOCUSBUDDY_PG_TEST", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AppUserRepositoryPostgresTest {
    private final String schema = "focusbuddy_identity_it_" + UUID.randomUUID().toString().replace("-", "");
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;

    @BeforeAll
    void createIsolatedSchema() throws Exception {
        String url = System.getenv("FOCUSBUDDY_TEST_JDBC_URL");
        assertThat(url).isEqualTo("jdbc:postgresql://127.0.0.1:5432/sharkat");
        dataSource = new DriverManagerDataSource(url, System.getenv("FOCUSBUDDY_TEST_JDBC_USERNAME"),
                System.getenv("FOCUSBUDDY_TEST_JDBC_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("sharkat");
        BusinessTestMigrations.apply(jdbc, schema);
    }

    private void executeScript(String filename) throws Exception {
        String sql = Files.readString(Path.of("src/main/resources/db/focusbuddy", filename))
                .replace("focusbuddy", schema);
        try (Connection connection = dataSource.getConnection()) {
            try (var statement = connection.createStatement()) {
                statement.execute(sql);
            } catch (SQLException failure) {
                // A script uses BEGIN/COMMIT. Explicitly release an aborted transaction before closing.
                try (var rollback = connection.createStatement()) {
                    rollback.execute("ROLLBACK");
                }
                throw failure;
            }
        }
    }

    @Test
    void seedAndRepositoryPreserveGeneratedIdsAndRefuseRepeatedSeed() throws Exception {
        executeScript("dev_seed_users.sql");
        var ids = jdbc.queryForList("SELECT id FROM " + schema + ".app_user ORDER BY id", Long.class);
        assertThat(ids).hasSize(2).doesNotHaveDuplicates();
        AppUserRepository users = new AppUserRepository(jdbc, schema);
        var first = users.findById(ids.getFirst()).orElseThrow();
        var second = users.findById(ids.getLast()).orElseThrow();
        assertThat(first.id()).isEqualTo(ids.getFirst());
        assertThat(first.displayName()).isEqualTo("FocusBuddy Local A");
        assertThat(first.status()).isEqualTo(UserStatus.ACTIVE);
        assertThat(second.displayName()).isEqualTo("FocusBuddy Local B");
        assertThat(users.findById(Long.MAX_VALUE)).isEmpty();

        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", first.id());
        assertThat(users.findById(first.id()).orElseThrow().status()).isEqualTo(UserStatus.DISABLED);
        assertThatThrownBy(() -> executeScript("dev_seed_users.sql")).isInstanceOf(SQLException.class)
                .satisfies(failure -> assertThat(((SQLException) failure).getSQLState()).isEqualTo("P0001"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".app_user", Long.class)).isEqualTo(2L);
        assertThat(users.findById(first.id()).orElseThrow().status()).isEqualTo(UserStatus.DISABLED);
    }

    @Test
    void schemaCannotInjectSql() {
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AppUserRepository(jdbc, "public; DROP SCHEMA public CASCADE"));
    }

    @AfterAll
    void removeOnlyThisTestsSchema() {
        if (jdbc != null) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname=?",
                    Long.class, schema)).isZero();
        }
    }
}
