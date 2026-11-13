package com.sharkat.aiagent.focusbuddy.repository;

import com.sharkat.aiagent.focusbuddy.schedule.ReminderData.Notice;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Repository
public class ScheduleReminderRepository {
    private final JdbcTemplate jdbc;
    private final String users;
    private final String tasks;
    private final String steps;
    private final String blocks;
    private final String days;
    private final String reminders;

    public ScheduleReminderRepository(JdbcTemplate jdbc, @Value("${focusbuddy.database.schema:focusbuddy}") String schema) {
        this.jdbc = jdbc;
        users = FocusBuddySql.table(schema, "app_user");
        tasks = FocusBuddySql.table(schema, "task");
        steps = FocusBuddySql.table(schema, "task_step");
        blocks = FocusBuddySql.table(schema, "schedule_block");
        days = FocusBuddySql.table(schema, "schedule_day");
        reminders = FocusBuddySql.table(schema, "schedule_reminder");
    }

    public int leadMinutes(long userId) {
        return jdbc.queryForObject("SELECT schedule_reminder_lead_minutes FROM " + users + " WHERE id=?",
                Integer.class, userId);
    }

    public void setLead(long userId, int minutes) {
        jdbc.update("UPDATE " + users + " SET schedule_reminder_lead_minutes=? WHERE id=?", minutes, userId);
    }

    public Optional<Notice> due(long userId, Long reminderId, int lead, Instant now, Instant earliest, Instant latest) {
        String dueAt = "COALESCE(r.snoozed_until,r.starts_at-make_interval(mins => ?))";
        var args = new ArrayList<Object>(List.of(lead, userId, utc(earliest), utc(latest), lead, utc(now)));
        String byId = reminderId == null ? "" : " AND r.id=?";
        if (reminderId != null) args.add(reminderId);
        return jdbc.query("SELECT r.id,r.version,b.task_id,b.step_id,t.title,s.description,d.zone,r.starts_at,"
                        + dueAt + " AS due_at FROM " + reminders + " r JOIN " + blocks
                        + " b USING (user_id,day,starts_at) JOIN " + days + " d USING (user_id,day)"
                        + " JOIN " + tasks + " t ON t.user_id=r.user_id AND t.id=b.task_id"
                        + " LEFT JOIN " + steps + " s ON s.user_id=r.user_id AND s.task_id=b.task_id AND s.id=b.step_id"
                        + " WHERE r.user_id=? AND r.status='PENDING' AND r.starts_at>? AND r.starts_at<=?"
                        + " AND " + dueAt + "<=? AND t.status IN ('TODO','IN_PROGRESS')"
                        + " AND (b.step_id IS NULL OR s.status='TODO')" + byId + " ORDER BY due_at,r.id LIMIT 1",
                (row, index) -> new Notice(row.getLong(1), row.getLong(2), row.getLong(3),
                        row.getObject(4, Long.class), row.getString(5), row.getString(6), row.getString(7),
                        row.getObject(8, OffsetDateTime.class).toInstant(), row.getObject(9, OffsetDateTime.class).toInstant()),
                args.toArray()).stream().findFirst();
    }

    public boolean change(long userId, long id, long version, String status, Instant snoozedUntil) {
        return jdbc.update("UPDATE " + reminders + " SET status=?,snoozed_until=?,version=version+1"
                        + " WHERE user_id=? AND id=? AND version=? AND status='PENDING'",
                status, snoozedUntil == null ? null : utc(snoozedUntil), userId, id, version) == 1;
    }

    private static OffsetDateTime utc(Instant value) {
        return value.atOffset(ZoneOffset.UTC);
    }
}
