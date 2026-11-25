package com.sharkat.aiagent.focusbuddy.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/** Loads the repository's business migrations into an isolated test schema. */
public final class BusinessTestMigrations {
    private static final String CONFIRMATION_LEDGER = "V017__agent_task_confirmation_ledger.sql";
    private BusinessTestMigrations() {}

    public static void apply(JdbcTemplate jdbc, String schema, String... excludedMigrations) throws IOException {
        if (!schema.matches("(?:focusbuddy|fb_auth)_[a-z0-9_]+")) {
            throw new IllegalArgumentException("Expected an isolated test schema");
        }
        var excluded = Set.of(excludedMigrations);
        try (var files = Files.list(Path.of("src/main/resources/db/focusbuddy"))) {
            var migrations = files.filter(path -> path.getFileName().toString().matches("V[0-9]{3}__.*\\.sql"))
                    .sorted().toList();
            if (migrations.stream().noneMatch(path -> CONFIRMATION_LEDGER.equals(path.getFileName().toString()))) {
                throw new IllegalStateException("Missing confirmation ledger migration");
            }
            for (var file : migrations) {
                if (!excluded.contains(file.getFileName().toString())) {
                    jdbc.execute(Files.readString(file).replace("focusbuddy", schema));
                }
            }
        }
    }
}
