package com.sharkat.aiagent.focusbuddy.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.dto.CreationEventPayload;
import com.sharkat.aiagent.focusbuddy.dto.StepCompletionPayload;
import com.sharkat.aiagent.focusbuddy.dto.TaskCancellationPayload;
import com.sharkat.aiagent.focusbuddy.dto.TaskCompletionPayload;
import com.sharkat.aiagent.focusbuddy.dto.UserReportedPayload;
import com.sharkat.aiagent.focusbuddy.dto.TaskHistoryQuery;
import com.sharkat.aiagent.focusbuddy.dto.StatisticsRange;
import com.sharkat.aiagent.focusbuddy.dto.StatisticsResponse;
import com.sharkat.aiagent.focusbuddy.model.NotStartedFeedbackEvidence;
import com.sharkat.aiagent.focusbuddy.model.TaskEvent;
import com.sharkat.aiagent.focusbuddy.model.TaskEventDetails;
import com.sharkat.aiagent.focusbuddy.model.TaskHistoryEntry;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class TaskEventRepository {
    private final JdbcTemplate jdbc;
    private final String table;
    private final String tasks;
    private final String steps;
    private final String sessions;
    private final ObjectMapper json;

    public TaskEventRepository(JdbcTemplate jdbc, @Value("${focusbuddy.database.schema:focusbuddy}") String schema,
                               ObjectMapper json) {
        this.jdbc = jdbc;
        this.table = FocusBuddySql.table(schema, "task_event");
        this.tasks = FocusBuddySql.table(schema, "task");
        this.steps = FocusBuddySql.table(schema, "task_step");
        this.sessions = FocusBuddySql.table(schema, "focus_session");
        this.json = json;
    }

    public TaskEvent insertTaskCreated(long userId, CreationEventPayload.TaskCreated payload) {
        return insert(userId, payload.taskId(), null, "TASK_CREATED", "USER", payload);
    }

    public TaskEvent insertSessionCreated(long userId, CreationEventPayload.SessionCreated payload) {
        return insert(userId, payload.taskId(), payload.sessionId(), "SESSION_CREATED", "USER", payload);
    }

    public TaskEvent insertSessionEvent(long userId, long taskId, long sessionId, String eventType, Object payload) {
        return insert(userId, taskId, sessionId, eventType, "USER", payload);
    }

    /** Timer expiry is bookkeeping performed by the service, not a direct user action. */
    public TaskEvent insertSystemSessionEvent(long userId, long taskId, long sessionId, String eventType, Object payload) {
        return insert(userId, taskId, sessionId, eventType, "SYSTEM", payload);
    }

    public TaskEvent insertStepCompleted(long userId, long taskId, StepCompletionPayload payload) {
        return insert(userId, taskId, null, "STEP_COMPLETED", "USER", payload);
    }

    public TaskEvent insertTaskCompleted(long userId, long taskId, TaskCompletionPayload payload) {
        return insert(userId, taskId, null, "TASK_COMPLETED", "USER", payload);
    }

    public TaskEvent insertTaskCancelled(long userId, long taskId, TaskCancellationPayload payload) {
        return insert(userId, taskId, null, "TASK_CANCELLED", "USER", payload);
    }

    /** Only an explicit user statement creates this event; timer events never derive it. */
    public TaskEvent insertUserReported(long userId, long taskId, Long sessionId, UserReportedPayload payload) {
        String type = payload.reportedStarted() ? "USER_REPORTED_STARTED" : "USER_REPORTED_NOT_STARTED";
        return insert(userId, taskId, sessionId, type, "USER", payload);
    }

    public Optional<TaskEvent> findFeedbackRequest(long userId, UUID key) {
        return jdbc.query("SELECT * FROM " + table + " WHERE user_id=? AND feedback_request_id=?",
                this::map, userId, key).stream().findFirst();
    }

    public TaskEvent insertFeedbackRequest(long userId, long taskId, Long sessionId, UserReportedPayload payload, UUID key) {
        String type = payload.reportedStarted() ? "USER_REPORTED_STARTED" : "USER_REPORTED_NOT_STARTED";
        try {
            return jdbc.query("INSERT INTO " + table
                            + " (user_id,task_id,session_id,event_type,actor_type,payload_json,feedback_request_id)"
                            + " VALUES (?,?,?,?,'USER',?::jsonb,?)"
                            + " ON CONFLICT (user_id,feedback_request_id) WHERE feedback_request_id IS NOT NULL"
                            + " DO NOTHING RETURNING *",
                    this::map, userId, taskId, sessionId, type, json.writeValueAsString(payload), key)
                    .stream().findFirst().orElseGet(() -> findFeedbackRequest(userId, key).orElseThrow());
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot serialize feedback", failure);
        }
    }

    public List<TaskEvent> findFeedback(long userId, long taskId, int limit) {
        return jdbc.query("SELECT * FROM " + table
                        + " WHERE user_id=? AND task_id=?"
                        + " AND event_type IN ('USER_REPORTED_STARTED','USER_REPORTED_NOT_STARTED')"
                        + " ORDER BY id DESC LIMIT ?",
                this::map, userId, taskId, limit);
    }

    /** Filter valid user statements before LIMIT; never interpret a timer event as feedback. */
    public List<TaskHistoryEntry> findRecentFeedback(long userId, String category, int limit) {
        var query = new TaskHistoryQuery(category, limit);
        return jdbc.query(feedbackSelect() + " AND t.category=? ORDER BY e.created_at DESC,e.id DESC LIMIT ?",
                this::mapHistory, userId, query.category(), query.limit());
    }

    /** Revalidate one reference with the same owner, payload and association filters as history retrieval. */
    public Optional<TaskHistoryEntry> findFeedbackEvidence(long userId, long eventId) {
        return jdbc.query(feedbackSelect() + " AND e.id=?", this::mapHistory, userId, eventId).stream().findFirst();
    }

    public Optional<NotStartedFeedbackEvidence> findNotStartedFeedbackEvidence(long userId, long eventId) {
        return jdbc.query("SELECT e.id,e.task_id,s.step_id,e.session_id,e.created_at,e.event_type" + feedbackFrom()
                        + " AND e.id=? AND e.event_type='USER_REPORTED_NOT_STARTED' AND t.status IN ('TODO','IN_PROGRESS')"
                        + " AND (s.step_id IS NULL OR EXISTS (SELECT 1 FROM " + steps + " step"
                        + " WHERE step.id=s.step_id AND step.task_id=s.task_id AND step.user_id=s.user_id))",
                (row, index) -> new NotStartedFeedbackEvidence(row.getLong("id"), row.getLong("task_id"),
                        row.getObject("step_id", Long.class), row.getObject("session_id", Long.class),
                        row.getObject("created_at", OffsetDateTime.class), row.getString("event_type")),
                userId, eventId).stream().findFirst();
    }

    private String feedbackSelect() {
        return "SELECT e.id AS event_id,e.created_at AS event_time,e.event_type,"
                + " t.id AS task_id,t.category,t.title AS task_title,t.status AS task_status,"
                + " (e.event_type='USER_REPORTED_STARTED') AS reported_started,"
                + " e.session_id,s.duration_seconds AS planned_duration_seconds" + feedbackFrom();
    }

    private String feedbackFrom() {
        return " FROM " + table + " e JOIN " + tasks + " t ON t.id=e.task_id AND t.user_id=e.user_id"
                + " LEFT JOIN " + sessions + " s ON s.id=e.session_id AND s.task_id=e.task_id AND s.user_id=e.user_id"
                + " WHERE e.user_id=? AND e.actor_type='USER'"
                + " AND e.event_type IN ('USER_REPORTED_STARTED','USER_REPORTED_NOT_STARTED')"
                + " AND (e.session_id IS NULL OR s.id IS NOT NULL)"
                + " AND e.payload_json @> jsonb_build_object('schema_version',1,'task_id',e.task_id,"
                + " 'reported_started',(e.event_type='USER_REPORTED_STARTED'),'source','USER')"
                + " AND COALESCE(e.payload_json->'session_id','null'::jsonb)=COALESCE(to_jsonb(e.session_id),'null'::jsonb)";
    }

    /** Event counts, including repeated statements; reuse the exact visible valid feedback filters. */
    public StatisticsResponse.SelfReports countSelfReports(long userId, StatisticsRange range) {
        return jdbc.queryForObject("SELECT count(*) FILTER (WHERE reported_started) AS started,"
                        + " count(*) FILTER (WHERE NOT reported_started) AS not_started FROM ("
                        + feedbackSelect() + " AND e.created_at>=? AND e.created_at<?) feedback",
                (row, index) -> new StatisticsResponse.SelfReports(row.getLong("started"), row.getLong("not_started")),
                userId, range.from(), range.to());
    }

    private TaskHistoryEntry mapHistory(ResultSet row, int index) throws SQLException {
        return new TaskHistoryEntry(row.getLong("event_id"), row.getObject("event_time", OffsetDateTime.class),
                row.getString("event_type"), row.getLong("task_id"), row.getString("category"), row.getString("task_title"),
                TaskStatus.valueOf(row.getString("task_status")), row.getBoolean("reported_started"),
                row.getObject("session_id", Long.class), row.getObject("planned_duration_seconds", Integer.class));
    }

    private TaskEvent insert(long userId, long taskId, Long sessionId, String eventType, String actorType, Object payload) {
        try {
            return jdbc.queryForObject("INSERT INTO " + table
                            + " (user_id,task_id,session_id,event_type,actor_type,payload_json) VALUES (?,?,?,?,?,?::jsonb) RETURNING *",
                    this::map, userId, taskId, sessionId, eventType, actorType, json.writeValueAsString(payload));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot serialize event", failure);
        }
    }

    public Optional<TaskEvent> findById(long userId, long eventId) {
        return jdbc.query("SELECT * FROM " + table + " WHERE id=? AND user_id=?", this::map, eventId, userId)
                .stream().findFirst();
    }

    /** One owner-scoped read; dangling or foreign task/session associations are never visible. */
    public Optional<TaskEventDetails> findVisibleDetails(long userId, long eventId) {
        return jdbc.query("SELECT e.*,t.title AS task_title,t.category,t.status AS task_status FROM " + table + " e"
                        + " JOIN " + tasks + " t ON t.id=e.task_id AND t.user_id=e.user_id"
                        + " LEFT JOIN " + sessions + " s ON s.id=e.session_id AND s.task_id=e.task_id AND s.user_id=e.user_id"
                        + " WHERE e.user_id=? AND e.id=? AND (e.session_id IS NULL OR s.id IS NOT NULL)",
                (row, index) -> new TaskEventDetails(map(row, index), row.getString("task_title"), row.getString("category"),
                        TaskStatus.valueOf(row.getString("task_status"))), userId, eventId).stream().findFirst();
    }

    private TaskEvent map(ResultSet row, int index) throws SQLException {
        try {
            return new TaskEvent(row.getLong("id"), row.getLong("task_id"), row.getLong("user_id"),
                    row.getObject("session_id", Long.class), row.getString("event_type"), row.getString("actor_type"),
                    json.readTree(row.getString("payload_json")), row.getObject("created_at", OffsetDateTime.class));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot read stored event", failure);
        }
    }
}
