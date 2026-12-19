package com.sharkat.aiagent.focusbuddy.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

import static com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanData.*;

@Repository
public class TodayPlanRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final String plans;
    private final String requests;

    public TodayPlanRepository(
            JdbcTemplate jdbc,
            ObjectMapper json,
            @Value("${focusbuddy.database.schema:focusbuddy}") String schema
    ) {
        this.jdbc = jdbc;
        this.json = json;
        this.plans = FocusBuddySql.table(schema, "today_plan");
        this.requests = FocusBuddySql.table(schema, "today_plan_request");
    }

    public Optional<DayRecord> findDay(long userId, LocalDate date) {
        return jdbc.query(
                "SELECT version,zone,budget_minutes,preference_text,confirmed_plan,draft_plan FROM " + plans
                        + " WHERE user_id=? AND day=?",
                (row, index) -> new DayRecord(
                        row.getLong(1),
                        row.getString(2),
                        row.getInt(3),
                        row.getString(4),
                        decode(row.getString(5)),
                        decode(row.getString(6))
                ),
                userId, date
        ).stream().findFirst();
    }

    public boolean saveDay(long userId, LocalDate date, DayRecord day) {
        return jdbc.update(
                "INSERT INTO " + plans + " AS existing (user_id,day,zone,version,budget_minutes,preference_text,"
                        + "confirmed_plan,draft_plan,updated_at) VALUES (?,?,?,?,?,?,?::jsonb,?::jsonb,clock_timestamp())"
                        + " ON CONFLICT (user_id,day) DO UPDATE SET zone=EXCLUDED.zone,version=EXCLUDED.version,"
                        + " budget_minutes=EXCLUDED.budget_minutes,preference_text=EXCLUDED.preference_text,"
                        + " confirmed_plan=EXCLUDED.confirmed_plan,draft_plan=EXCLUDED.draft_plan,"
                        + " updated_at=clock_timestamp() WHERE existing.version=EXCLUDED.version-1",
                userId,
                date,
                day.zone(),
                day.version(),
                day.budgetMinutes(),
                day.preferenceText() == null ? "" : day.preferenceText(),
                encode(day.confirmed()),
                encode(day.draft())
        ) == 1;
    }

    public Optional<SavedRequest> findRequest(long userId, UUID requestId) {
        return jdbc.query(
                "SELECT request_digest,day FROM " + requests + " WHERE user_id=? AND request_id=?",
                (row, index) -> new SavedRequest(row.getString(1), row.getObject(2, LocalDate.class)),
                userId, requestId
        ).stream().findFirst();
    }

    public boolean saveRequest(long userId, UUID requestId, String digest, LocalDate day) {
        return jdbc.update(
                "INSERT INTO " + requests + " (user_id,request_id,request_digest,day) VALUES (?,?,?,?)"
                        + " ON CONFLICT (user_id,request_id) DO NOTHING",
                userId, requestId, digest, day
        ) == 1;
    }

    public record SavedRequest(String digest, LocalDate day) { }

    private String encode(PlanDocument value) {
        if (value == null) return null;
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Unable to encode today plan", failure);
        }
    }

    private PlanDocument decode(String value) {
        if (value == null) return null;
        try {
            return json.readValue(value, PlanDocument.class);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Unable to read today plan", failure);
        }
    }
}
