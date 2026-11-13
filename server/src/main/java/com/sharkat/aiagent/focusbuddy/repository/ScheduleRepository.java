package com.sharkat.aiagent.focusbuddy.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static com.sharkat.aiagent.focusbuddy.schedule.ScheduleData.*;

@Repository
public class ScheduleRepository {
    private static final TypeReference<List<Slot>> WINDOWS = new TypeReference<>() { };
    private static final TypeReference<Draft> DRAFT = new TypeReference<>() { };
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final String days;
    private final String blocks;
    private final String reminders;

    public ScheduleRepository(JdbcTemplate jdbc, ObjectMapper json,
                              @Value("${focusbuddy.database.schema:focusbuddy}") String schema) {
        this.jdbc = jdbc;
        this.json = json;
        days = FocusBuddySql.table(schema, "schedule_day");
        blocks = FocusBuddySql.table(schema, "schedule_block");
        reminders = FocusBuddySql.table(schema, "schedule_reminder");
    }

    public Optional<Day> findDay(long userId, LocalDate date) {
        return jdbc.query("SELECT version,zone,windows,draft,confirmed_basis,dismissed_basis FROM " + days
                        + " WHERE user_id=? AND day=?", (row, index) -> new Day(row.getLong(1), row.getString(2),
                        decode(row.getString(3), WINDOWS), decode(row.getString(4), DRAFT), row.getString(5),
                        row.getString(6)), userId, date).stream().findFirst();
    }

    public boolean saveDay(long userId, LocalDate date, Day day) {
        return jdbc.update("INSERT INTO " + days + " AS existing (user_id,day,version,zone,windows,draft,"
                        + "confirmed_basis,dismissed_basis) VALUES (?,?,?,?,?::jsonb,?::jsonb,?,?)"
                        + " ON CONFLICT (user_id,day) DO UPDATE SET version=EXCLUDED.version,zone=EXCLUDED.zone,"
                        + " windows=EXCLUDED.windows,draft=EXCLUDED.draft,confirmed_basis=EXCLUDED.confirmed_basis,"
                        + " dismissed_basis=EXCLUDED.dismissed_basis WHERE existing.version=EXCLUDED.version-1",
                userId, date, day.version(), day.zone(), encode(day.windows()), encode(day.draft()),
                day.confirmedBasis(), day.dismissedBasis()) == 1;
    }

    public List<Block> confirmed(long userId, LocalDate date) {
        return jdbc.query("SELECT * FROM " + blocks + " WHERE user_id=? AND day=? ORDER BY starts_at",
                ScheduleRepository::block, userId, date);
    }

    public List<Block> otherDays(long userId, LocalDate date, Instant from, Instant to) {
        return jdbc.query("SELECT * FROM " + blocks + " WHERE user_id=? AND day<>? AND starts_at<? AND ends_at>?"
                        + " ORDER BY starts_at", ScheduleRepository::block, userId, date, utc(to), utc(from));
    }

    public void saveBlocks(long userId, LocalDate date, List<Block> before, List<Block> after) {
        for (Block block : before) {
            if (after.contains(block)) continue;
            var replacement = after.stream().filter(candidate -> sameOccurrence(block, candidate)).findFirst();
            if (replacement.isPresent()) {
                // Changing duration or origin does not schedule a new notification.
                var updated = replacement.get();
                jdbc.update("UPDATE " + blocks + " SET ends_at=?,manual=? WHERE user_id=? AND day=? AND starts_at=?",
                        utc(updated.endsAt()), updated.manual(), userId, date, utc(block.startsAt()));
            } else {
                jdbc.update("DELETE FROM " + blocks + " WHERE user_id=? AND day=? AND starts_at=?",
                        userId, date, utc(block.startsAt()));
            }
        }
        for (Block block : after) {
            if (before.stream().anyMatch(previous -> sameOccurrence(previous, block))) continue;
            jdbc.update("WITH new_block AS (INSERT INTO " + blocks + " (user_id,day,starts_at,ends_at,task_id,step_id,manual)"
                            + " VALUES (?,?,?,?,?,?,?) RETURNING user_id,day,starts_at,task_id)"
                            + " INSERT INTO " + reminders + " (user_id,day,starts_at)"
                            + " SELECT user_id,day,starts_at FROM new_block WHERE task_id IS NOT NULL",
                    userId, date, utc(block.startsAt()), utc(block.endsAt()),
                    block.ref() == null ? null : block.ref().taskId(), block.ref() == null ? null : block.ref().stepId(),
                    block.manual());
        }
    }

    private static boolean sameOccurrence(Block first, Block second) {
        return first.startsAt().equals(second.startsAt()) && Objects.equals(first.ref(), second.ref());
    }

    private static Block block(ResultSet row, int index) throws SQLException {
        Long taskId = row.getObject("task_id", Long.class);
        Ref ref = taskId == null ? null : new Ref(taskId, row.getObject("step_id", Long.class));
        return new Block(ref, row.getObject("starts_at", OffsetDateTime.class).toInstant(),
                row.getObject("ends_at", OffsetDateTime.class).toInstant(), row.getBoolean("manual"));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private String encode(Object value) {
        if (value == null) return null;
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Unable to encode schedule", failure);
        }
    }

    private <T> T decode(String value, TypeReference<T> type) {
        if (value == null) return null;
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Unable to read schedule", failure);
        }
    }
}
