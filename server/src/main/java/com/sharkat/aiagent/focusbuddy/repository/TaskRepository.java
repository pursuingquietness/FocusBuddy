package com.sharkat.aiagent.focusbuddy.repository;

import com.sharkat.aiagent.focusbuddy.dto.CreateTaskCommand;
import com.sharkat.aiagent.focusbuddy.dto.DeadlineCursor;
import com.sharkat.aiagent.focusbuddy.dto.StepProgress;
import com.sharkat.aiagent.focusbuddy.dto.TaskOrderCursor;
import com.sharkat.aiagent.focusbuddy.dto.StatisticsRange;
import com.sharkat.aiagent.focusbuddy.model.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.Arrays;
import java.util.stream.Collectors;

@Repository
public class TaskRepository {
    private static final String ACTIVE = "status IN ('TODO','IN_PROGRESS')";
    private static final String TERMINAL = "status NOT IN ('TODO','IN_PROGRESS')";
    private final JdbcTemplate jdbc;
    private final String tasks;
    private final String steps;

    public TaskRepository(JdbcTemplate jdbc, @Value("${focusbuddy.database.schema:focusbuddy}") String schema) {
        this.jdbc = jdbc;
        tasks = FocusBuddySql.table(schema, "task");
        steps = FocusBuddySql.table(schema, "task_step");
    }

    public Optional<Task> insertIfAbsent(long userId, CreateTaskCommand command, String fingerprint) {
        // A losing insert waits for the winner, without aborting the PostgreSQL transaction.
        return jdbc.query("INSERT INTO " + tasks
                        + " (user_id,client_request_id,request_fingerprint,title,category,deadline_at,estimated_minutes) VALUES (?,?,?,?,?,?,?)"
                        + " ON CONFLICT (user_id,client_request_id) DO NOTHING RETURNING *", TaskRepository::task,
                userId, command.requestId(), fingerprint, command.title(), command.category(),
                command.deadlineAt(), command.estimatedMinutes()).stream().findFirst();
    }

    public Optional<Task> findByRequestId(long userId, UUID key) {
        return jdbc.query("SELECT * FROM " + tasks + " WHERE user_id=? AND client_request_id=?",
                TaskRepository::task, userId, key).stream().findFirst();
    }

    public Optional<Task> findById(long userId, long taskId) {
        return jdbc.query("SELECT * FROM " + tasks + " WHERE id=? AND user_id=?",
                TaskRepository::task, taskId, userId).stream().findFirst();
    }

    /** Count task rows by the actual completion timestamp, not creation time or event count. */
    public long countCompleted(long userId, StatisticsRange range) {
        return jdbc.queryForObject("SELECT count(*) FROM " + tasks
                        + " WHERE user_id=? AND status='COMPLETED' AND completed_at>=? AND completed_at<?",
                Long.class, userId, range.from(), range.to());
    }

    public Optional<Task> findByIdForShare(long userId, long taskId) {
        return jdbc.query("SELECT * FROM " + tasks + " WHERE id=? AND user_id=? FOR SHARE",
                TaskRepository::task, taskId, userId).stream().findFirst();
    }

    public Optional<Task> findByIdForNoKeyUpdate(long userId, long taskId) {
        return jdbc.query("SELECT * FROM " + tasks + " WHERE id=? AND user_id=? FOR NO KEY UPDATE",
                TaskRepository::task, taskId, userId).stream().findFirst();
    }

    /** One bounded, stable page for a single owner; id order is both newest-first and a keyset cursor. */
    public List<Task> findPage(long userId, Long beforeId, int limit) {
        if (beforeId == null) {
            return jdbc.query("SELECT * FROM " + tasks + " WHERE user_id=? ORDER BY id DESC LIMIT ?",
                    TaskRepository::task, userId, limit);
        }
        return jdbc.query("SELECT * FROM " + tasks + " WHERE user_id=? AND id<? ORDER BY id DESC LIMIT ?",
                TaskRepository::task, userId, beforeId, limit);
    }

    public List<Task> findDeadlinePage(long userId, DeadlineCursor cursor, boolean ascending, int limit) {
        String after = "";
        var args = new ArrayList<Object>();
        args.add(userId);
        if (cursor != null && cursor.deadlineAt() == null) {
            after = " AND deadline_at IS NULL AND id<?";
            args.add(cursor.id());
        } else if (cursor != null) {
            after = " AND (deadline_at " + (ascending ? ">" : "<")
                    + " ? OR (deadline_at=? AND id<?) OR deadline_at IS NULL)";
            args.add(cursor.deadlineAt());
            args.add(cursor.deadlineAt());
            args.add(cursor.id());
        }
        args.add(limit);
        return jdbc.query("SELECT * FROM " + tasks + " WHERE user_id=?" + after
                        + " ORDER BY deadline_at " + (ascending ? "ASC" : "DESC") + " NULLS LAST, id DESC LIMIT ?",
                TaskRepository::task, args.toArray());
    }

    public List<RankedTask> findRankedPage(long userId, boolean random, TaskOrderCursor cursor, int limit) {
        String rank = "CASE WHEN " + TERMINAL + " THEN id ELSE COALESCE(" + rankColumn(random) + ", id) END";
        String tuple = "(" + TERMINAL + "), (" + rank + "), id";
        String boundary = cursor == null ? "" : " AND (" + tuple + ") > (?, ?, ?)";
        Object[] args = cursor == null ? new Object[]{userId, limit}
                : new Object[]{userId, cursor.terminal(), cursor.rank(), cursor.id(), limit};
        return jdbc.query("SELECT *, (" + TERMINAL + ") AS terminal, " + rank + " AS rank FROM " + tasks
                        + " WHERE user_id=?" + boundary + " ORDER BY " + tuple + " LIMIT ?",
                (row, index) -> new RankedTask(task(row, index), row.getBoolean("terminal"), row.getLong("rank")), args);
    }

    public List<Rank> findActiveRanks(long userId, boolean random) {
        return jdbc.query("SELECT id, COALESCE(" + rankColumn(random) + ", id) AS rank FROM " + tasks
                        + " WHERE user_id=? AND " + ACTIVE + " ORDER BY rank, id",
                (row, i) -> new Rank(row.getLong("id"), row.getLong("rank")), userId);
    }

    public boolean saveRanks(long userId, boolean random, List<Rank> ranks) {
        if (ranks.isEmpty()) return true;
        var args = ranks.stream().map(rank -> new Object[]{rank.rank(), userId, rank.id()}).toList();
        var changed = jdbc.batchUpdate("UPDATE " + tasks + " SET " + rankColumn(random)
                + "=? WHERE user_id=? AND id=? AND " + ACTIVE, args);
        return Arrays.stream(changed).allMatch(count -> count == 1 || count == Statement.SUCCESS_NO_INFO);
    }

    public StepOrdering stepOrdering(long userId, long taskId) {
        return jdbc.queryForObject("SELECT step_order_version, step_flexible_links, step_custom_order, step_random_order FROM "
                        + tasks + " WHERE user_id=? AND id=?",
                (row, i) -> new StepOrdering(row.getLong(1), row.getInt(2), readOrder(row, 3), readOrder(row, 4)),
                userId, taskId);
    }

    public boolean saveStepOrdering(long userId, long taskId, StepOrdering order) {
        return jdbc.update("UPDATE " + tasks + " SET step_flexible_links=?, step_custom_order=?::bigint[],"
                        + " step_random_order=?::bigint[], step_order_version=step_order_version+1"
                        + " WHERE user_id=? AND id=? AND step_order_version=? AND " + ACTIVE,
                order.links(), arrayLiteral(order.customIds()), arrayLiteral(order.randomIds()),
                userId, taskId, order.version()) == 1;
    }

    private static String rankColumn(boolean random) {
        return random ? "random_rank" : "custom_rank";
    }

    private static List<Long> readOrder(ResultSet row, int column) throws SQLException {
        var array = row.getArray(column);
        return array == null ? null : Arrays.asList((Long[]) array.getArray());
    }

    private static String arrayLiteral(List<Long> ids) {
        return ids == null ? null : ids.stream().map(String::valueOf).collect(Collectors.joining(",", "{", "}"));
    }

    public Map<Long, StepProgress> countStepsByTaskIds(long userId, List<Long> taskIds) {
        if (taskIds == null || taskIds.isEmpty()) return Map.of();
        var progress = new HashMap<Long, StepProgress>();
        jdbc.query("SELECT task_id, COUNT(*) FILTER (WHERE status = 'COMPLETED') AS completed_count,"
                        + " COUNT(*) AS total_count FROM " + steps
                        + " WHERE user_id=? AND task_id = ANY(?::bigint[]) GROUP BY task_id",
                row -> {
                    progress.put(row.getLong("task_id"),
                            new StepProgress(row.getInt("completed_count"), row.getInt("total_count")));
                }, userId, arrayLiteral(taskIds));
        return Map.copyOf(progress);
    }

    public record RankedTask(Task task, boolean terminal, long rank) { }
    public record Rank(long id, long rank) { }
    public record StepOrdering(long version, int links, List<Long> customIds, List<Long> randomIds) { }

    /** Schedule reads use the same persisted ranks and DDL tie-breaks as the task views. */
    public List<ScheduleInput> scheduleInputs(long userId, String taskMode, boolean ascending, String stepMode,
                                              List<Long> historicalIds) {
        String taskOrder = switch (taskMode) {
            case "custom", "random" -> "COALESCE(t." + rankColumn("random".equals(taskMode)) + ",t.id),t.id";
            default -> "t.deadline_at " + (ascending ? "ASC" : "DESC") + " NULLS LAST,t.id DESC";
        };
        String stepOrder = switch (stepMode) {
            case "custom" -> "array_position(t.step_custom_order,s.id),s.step_order";
            case "random" -> "array_position(t.step_random_order,s.id),s.step_order";
            default -> "s.step_order";
        };
        return jdbc.query("SELECT t.id,t.title,t.status,t.deadline_at,t.estimated_minutes,"
                        + " s.id,s.description,s.status,s.deadline_at,s.estimated_minutes FROM " + tasks + " t LEFT JOIN "
                        + steps + " s ON s.user_id=t.user_id AND s.task_id=t.id WHERE t.user_id=?"
                        + " AND (t.status IN ('TODO','IN_PROGRESS') OR t.id=ANY(?::bigint[]))"
                        + " ORDER BY " + taskOrder + "," + stepOrder,
                (row, index) -> new ScheduleInput(row.getLong(1), row.getString(2), row.getString(3),
                        instant(row, 4), row.getObject(5, Integer.class), row.getObject(6, Long.class),
                        row.getString(7), row.getString(8), instant(row, 9), row.getObject(10, Integer.class)),
                userId, arrayLiteral(historicalIds));
    }

    /** One owned task only. Keep unset estimates distinct from actual user estimates. */
    public List<ScheduleInput> executionSteps(long userId, long taskId) {
        return jdbc.query("SELECT t.id,t.title,t.status,t.deadline_at,t.estimated_minutes,"
                        + " s.id,s.description,s.status,s.deadline_at,s.estimated_minutes FROM " + tasks + " t JOIN "
                        + steps + " s ON s.user_id=t.user_id AND s.task_id=t.id WHERE t.user_id=? AND t.id=?"
                        + " AND t.status IN ('TODO','IN_PROGRESS') ORDER BY s.step_order",
                (row, index) -> new ScheduleInput(row.getLong(1), row.getString(2), row.getString(3),
                        instant(row, 4), row.getObject(5, Integer.class), row.getLong(6),
                        row.getString(7), row.getString(8), instant(row, 9), row.getObject(10, Integer.class)),
                userId, taskId);
    }

    public boolean setScheduleEstimate(long userId, long taskId, Long stepId, Integer minutes, Integer previous) {
        if (stepId == null) {
            return jdbc.update("UPDATE " + tasks + " SET estimated_minutes=? WHERE user_id=? AND id=? AND "
                            + ACTIVE + " AND estimated_minutes IS NOT DISTINCT FROM ?",
                    minutes, userId, taskId, previous) == 1;
        }
        return jdbc.update("UPDATE " + steps + " s SET estimated_minutes=? WHERE s.user_id=? AND s.task_id=? AND s.id=?"
                        + " AND s.status='TODO' AND s.estimated_minutes IS NOT DISTINCT FROM ? AND EXISTS (SELECT 1 FROM "
                        + tasks + " t WHERE t.user_id=s.user_id AND t.id=s.task_id AND t.status IN ('TODO','IN_PROGRESS'))",
                minutes, userId, taskId, stepId, previous) == 1;
    }

    private static Instant instant(ResultSet row, int column) throws SQLException {
        var value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    public record ScheduleInput(long taskId, String title, String taskStatus, Instant taskDeadline, Integer taskEstimate,
                                Long stepId, String description, String stepStatus, Instant stepDeadline,
                                Integer stepEstimate) { }

    public TaskStep insertStep(long userId, long taskId, int order, String description, OffsetDateTime deadlineAt) {
        return insertStep(userId, taskId, order, description, deadlineAt, null);
    }

    public TaskStep insertStep(long userId, long taskId, int order, String description, OffsetDateTime deadlineAt,
                               Integer estimatedMinutes) {
        return jdbc.queryForObject("INSERT INTO " + steps
                        + " (user_id,task_id,step_order,description,deadline_at,estimated_minutes) VALUES (?,?,?,?,?,?) RETURNING *",
                TaskRepository::step, userId, taskId, order, description, deadlineAt, estimatedMinutes);
    }

    public List<TaskStep> findSteps(long userId, long taskId) {
        return jdbc.query("SELECT * FROM " + steps + " WHERE task_id=? AND user_id=? ORDER BY step_order",
                TaskRepository::step, taskId, userId);
    }

    public Optional<TaskStep> findStep(long userId, long taskId, long stepId) {
        return jdbc.query("SELECT * FROM " + steps + " WHERE id=? AND task_id=? AND user_id=?",
                TaskRepository::step, stepId, taskId, userId).stream().findFirst();
    }

    public Optional<Task> updateDeadline(long userId, long taskId, long version, OffsetDateTime deadlineAt) {
        return jdbc.query("UPDATE " + tasks
                        + " SET deadline_at=?, version=version+1, updated_at=clock_timestamp()"
                        + " WHERE user_id=? AND id=? AND version=? AND status IN ('TODO','IN_PROGRESS') RETURNING *",
                TaskRepository::task, deadlineAt, userId, taskId, version).stream().findFirst();
    }

    public boolean updateStepDeadline(long userId, long taskId, long stepId, OffsetDateTime previous,
                                      OffsetDateTime deadlineAt) {
        return jdbc.update("UPDATE " + steps + " SET deadline_at=?, updated_at=clock_timestamp()"
                        + " WHERE user_id=? AND task_id=? AND id=? AND deadline_at IS NOT DISTINCT FROM ?",
                deadlineAt, userId, taskId, stepId, previous) == 1;
    }

    /** Version-guarded completion; only TODO or IN_PROGRESS can move to COMPLETED. */
    public Optional<Task> complete(long userId, long taskId, long version) {
        return jdbc.query("UPDATE " + tasks + " SET status='COMPLETED', completed_at=CURRENT_TIMESTAMP,"
                        + " version=version+1, updated_at=CURRENT_TIMESTAMP"
                        + " WHERE id=? AND user_id=? AND version=? AND status IN ('TODO','IN_PROGRESS') RETURNING *",
                TaskRepository::task, taskId, userId, version).stream().findFirst();
    }

    /** Version-guarded cancellation; only TODO or IN_PROGRESS can move to CANCELLED. */
    public Optional<Task> cancel(long userId, long taskId, long version) {
        return jdbc.query("UPDATE " + tasks + " SET status='CANCELLED', updated_at=CURRENT_TIMESTAMP,"
                        + " version=version+1"
                        + " WHERE id=? AND user_id=? AND version=? AND status IN ('TODO','IN_PROGRESS') RETURNING *",
                TaskRepository::task, taskId, userId, version).stream().findFirst();
    }

    /** task_step has no version column, so the TODO status predicate is the concurrency guard. */
    public Optional<TaskStep> completeStep(long userId, long taskId, long stepId) {
        return jdbc.query("UPDATE " + steps + " SET status='COMPLETED', completed_at=CURRENT_TIMESTAMP,"
                        + " updated_at=CURRENT_TIMESTAMP WHERE id=? AND task_id=? AND user_id=? AND status='TODO' RETURNING *",
                TaskRepository::step, stepId, taskId, userId).stream().findFirst();
    }

    private static Task task(ResultSet row, int index) throws SQLException {
        return new Task(row.getLong("id"), row.getLong("user_id"), row.getObject("client_request_id", UUID.class),
                row.getString("request_fingerprint"), row.getString("title"), row.getString("category"),
                TaskStatus.valueOf(row.getString("status")), row.getObject("completed_at", OffsetDateTime.class),
                row.getLong("version"), row.getObject("created_at", OffsetDateTime.class),
                row.getObject("updated_at", OffsetDateTime.class), row.getObject("deadline_at", OffsetDateTime.class),
                row.getObject("estimated_minutes", Integer.class));
    }

    private static TaskStep step(ResultSet row, int index) throws SQLException {
        return new TaskStep(row.getLong("id"), row.getLong("task_id"), row.getLong("user_id"),
                row.getInt("step_order"), row.getString("description"), StepStatus.valueOf(row.getString("status")),
                row.getObject("completed_at", OffsetDateTime.class), row.getObject("created_at", OffsetDateTime.class),
                row.getObject("updated_at", OffsetDateTime.class), row.getObject("deadline_at", OffsetDateTime.class),
                row.getObject("estimated_minutes", Integer.class));
    }
}
