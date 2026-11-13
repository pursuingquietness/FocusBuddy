package com.sharkat.aiagent.focusbuddy.repository;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.Set;

@Repository
public class WeChatRepository {
    private static final String LIVE = "('WAITING','PENDING','APPROVED')";
    private static final Set<String> LIVE_STATES = Set.of("WAITING", "PENDING", "APPROVED");
    private static final RowMapper<Ticket> TICKET = (row, i) -> new Ticket(row.getString("scene"),
            row.getString("app_id"),
            row.getObject("target_user_id", Long.class), row.getObject("target_version", Long.class),
            row.getString("open_id"), row.getObject("expires_at", OffsetDateTime.class),
            row.getString("state"), row.getBoolean("expired"));

    private final JdbcTemplate jdbc;
    private final String identities;
    private final String tickets;
    private final String usedCodes;

    public WeChatRepository(JdbcTemplate jdbc, @Value("${focusbuddy.database.schema:focusbuddy}") String schema) {
        this.jdbc = jdbc;
        identities = FocusBuddySql.table(schema, "wechat_identity");
        tickets = FocusBuddySql.table(schema, "wechat_ticket");
        usedCodes = FocusBuddySql.table(schema, "wechat_used_code");
    }

    public void lock(String key) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", (row, i) -> null, key);
    }

    public Ticket create(String scene, String appId, String browser, Long target, Long version) {
        jdbc.update("UPDATE " + tickets + " SET state='CANCELLED', proof_hash=NULL, open_id=NULL"
                + " WHERE browser_hash=? AND state IN " + LIVE, browser);
        return jdbc.queryForObject("INSERT INTO " + tickets
                + " (scene, app_id, browser_hash, target_user_id, target_version, state, expires_at)"
                + " VALUES (?, ?, ?, ?, ?, 'WAITING', statement_timestamp() + interval '5 minutes')"
                + " RETURNING *, false AS expired", TICKET, scene, appId, browser, target, version);
    }

    public Optional<Ticket> waiting(String scene, String appId) {
        return jdbc.query("SELECT *, false AS expired FROM " + tickets
                + " WHERE scene=? AND app_id=? AND state='WAITING' AND expires_at > statement_timestamp()",
                TICKET, scene, appId)
                .stream().findFirst();
    }

    public boolean takeCode(String codeHash) {
        return jdbc.update("INSERT INTO " + usedCodes + " (code_hash, expires_at)"
                + " VALUES (?, statement_timestamp() + interval '10 minutes') ON CONFLICT DO NOTHING", codeHash) == 1;
    }

    public boolean markScanned(String scene, String openId, String proofHash) {
        return jdbc.update("UPDATE " + tickets + " SET state='PENDING', open_id=?, proof_hash=?"
                + " WHERE scene=? AND state='WAITING' AND expires_at > statement_timestamp()",
                openId, proofHash, scene) == 1;
    }

    public boolean decide(String scene, String appId, String proofHash, boolean approve) {
        return jdbc.update("UPDATE " + tickets
                + " SET state=?, proof_hash=NULL, open_id=CASE WHEN ? THEN open_id ELSE NULL END"
                + " WHERE scene=? AND app_id=? AND proof_hash=? AND state='PENDING' AND expires_at > statement_timestamp()",
                approve ? "APPROVED" : "CANCELLED", approve, scene, appId, proofHash) == 1;
    }

    public Optional<Ticket> byBrowser(String scene, String browser, boolean lock) {
        return jdbc.query("SELECT *, expires_at <= clock_timestamp() AS expired FROM " + tickets
                + " WHERE scene=? AND browser_hash=?" + (lock ? " FOR UPDATE" : ""), TICKET, scene, browser)
                .stream().findFirst();
    }

    public boolean poll(String scene, String browser) {
        return jdbc.update("UPDATE " + tickets + " SET poll_after=clock_timestamp() + interval '1 second'"
                + " WHERE scene=? AND browser_hash=? AND poll_after <= clock_timestamp()", scene, browser) == 1;
    }

    public boolean finish(String scene, String state) {
        return jdbc.update("UPDATE " + tickets + " SET state=?, proof_hash=NULL, open_id=NULL"
                + " WHERE scene=? AND state='APPROVED' AND expires_at > clock_timestamp()", state, scene) == 1;
    }

    public void cancel(String scene) {
        jdbc.update("UPDATE " + tickets + " SET state='CANCELLED', proof_hash=NULL, open_id=NULL"
                + " WHERE scene=? AND state IN " + LIVE + " AND expires_at > clock_timestamp()", scene);
    }

    public Optional<Long> findUser(String appId, String openId) {
        return jdbc.query("SELECT user_id FROM " + identities + " WHERE app_id=? AND open_id=?",
                (row, i) -> row.getLong(1), appId, openId).stream().findFirst();
    }

    public boolean bind(String appId, String openId, long userId) {
        return jdbc.update("INSERT INTO " + identities + " (app_id, open_id, user_id) VALUES (?, ?, ?)"
                + " ON CONFLICT DO NOTHING", appId, openId, userId) == 1;
    }

    public boolean hasBinding(long userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM " + identities + " WHERE user_id=?)",
                Boolean.class, userId));
    }

    public void cleanup() {
        jdbc.update("DELETE FROM " + tickets + " WHERE expires_at < statement_timestamp() - interval '1 hour'");
        jdbc.update("DELETE FROM " + usedCodes + " WHERE expires_at <= statement_timestamp()");
    }

    public record Ticket(String scene, String appId, Long targetUserId, Long targetVersion, String openId,
            OffsetDateTime expiresAt, String state, boolean expired) {
        public String publicState() {
            return expired && LIVE_STATES.contains(state) ? "EXPIRED" : state;
        }
    }
}
