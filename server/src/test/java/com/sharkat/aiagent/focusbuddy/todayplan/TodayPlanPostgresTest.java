package com.sharkat.aiagent.focusbuddy.todayplan;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.QwenTodayPlanModel;
import com.sharkat.aiagent.focusbuddy.dto.CreateTaskCommand;
import com.sharkat.aiagent.focusbuddy.repository.*;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import com.sharkat.aiagent.focusbuddy.support.BusinessTestMigrations;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;

import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.CONFLICT;
import static com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanData.*;
import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "FOCUSBUDDY_PG_TEST", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TodayPlanPostgresTest {
    private final String schema = "focusbuddy_tp_it_" + UUID.randomUUID().toString().replace("-", "");
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final ThreadLocal<Long> identity = new ThreadLocal<>();
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private AppUserRepository users;
    private BusinessDataService business;
    private TodayPlanService todayPlan;
    private long userA;
    private long userB;

    @BeforeAll
    void initSchema() throws Exception {
        String url = System.getenv("FOCUSBUDDY_TEST_JDBC_URL");
        assertThat(url).isEqualTo("jdbc:postgresql://127.0.0.1:5432/sharkat");
        dataSource = new DriverManagerDataSource(url, System.getenv("FOCUSBUDDY_TEST_JDBC_USERNAME"),
                System.getenv("FOCUSBUDDY_TEST_JDBC_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        BusinessTestMigrations.apply(jdbc, schema);
        users = new AppUserRepository(jdbc, schema);
        var tasks = new TaskRepository(jdbc, schema);
        var sessions = new FocusSessionRepository(jdbc, schema);
        var events = new TaskEventRepository(jdbc, schema, json);
        var prefs = new UserPreferenceRepository(jdbc, schema);
        var planRepo = new TodayPlanRepository(jdbc, json, schema);
        var txMgr = new DataSourceTransactionManager(dataSource);
        var confirmations = new AgentTaskConfirmationRepository(jdbc, schema);
        var model = new QwenTodayPlanModel(prompt -> {
            throw new IllegalStateException("AI not expected in offline PG test");
        }, Executors.newSingleThreadExecutor(), Duration.ofSeconds(5));
        business = new BusinessDataService(() -> users.findById(identity.get()).orElseThrow(),
                users, tasks, sessions, events, txMgr, confirmations);
        todayPlan = new TodayPlanService(() -> users.findById(identity.get()).orElseThrow(),
                users, tasks, sessions, prefs, planRepo, model, json, txMgr);
    }

    @BeforeEach
    void setupUsers() {
        userA = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('TP A') RETURNING id", Long.class);
        userB = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('TP B') RETURNING id", Long.class);
        identity.set(userA);
    }

    @AfterAll
    void cleanup() {
        if (jdbc != null) jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    @Test
    void fullTodayPlanFlowWithProgressPreservationIdempotencyAndUserIsolation() {
        var redisTask = business.createTask(new CreateTaskCommand(
                UUID.randomUUID(), "Redis 缓存改造", "work", List.of("分析键命名", "补充单测", "压测"), null, null, List.of(20, 30, 40)));
        var reportTask = business.createTask(new CreateTaskCommand(
                UUID.randomUUID(), "整理周报", "work", List.of("导出数据", "发送邮件"), null, null, List.of(15, 15)));
        business.updateDeadline(reportTask.task().id(), null, OffsetDateTime.parse("2035-06-16T09:00:00Z"));

        var date = LocalDate.parse("2035-06-15");
        var initial = todayPlan.get(date, "Asia/Shanghai");

        // 1. Duration-only generate (60m), confirms draft
        var genKey = UUID.randomUUID();
        var generated = todayPlan.generate(date,
                new GenerateCommand(initial.version(), initial.basis(), "Asia/Shanghai", 60, "", List.of(), false), genKey);
        assertThat(generated.draft().plannedRemainingMinutes()).isEqualTo(50);
        // Replay with same key returns same version
        assertThat(todayPlan.generate(date,
                new GenerateCommand(initial.version(), initial.basis(), "Asia/Shanghai", 60, "", List.of(), false), genKey).version())
                .isEqualTo(generated.version());

        var confirmed = todayPlan.confirm(date, new ActionCommand(generated.version(), generated.basis(), "Asia/Shanghai"), UUID.randomUUID());
        assertThat(confirmed.confirmed().flatSteps()).hasSize(3);

        // 2. Complete first step of reportTask -> preserved in completedItems
        long reportStep1 = reportTask.steps().getFirst().id();
        business.completeStep(reportTask.task().id(), reportStep1);

        var afterStep = todayPlan.get(date, "Asia/Shanghai");
        assertThat(afterStep.confirmed().completedItems()).hasSize(1);

        // 3. Natural language adjust: prioritize Redis & limit remaining to 1 hour, preserving completed progress
        var adjusted = todayPlan.adjust(date,
                new AdjustCommand(afterStep.version(), afterStep.basis(), "Asia/Shanghai", "把 Redis 放前面，只剩一小时了", false),
                UUID.randomUUID());
        assertThat(adjusted.draft().completedItems()).hasSize(1);
        assertThat(adjusted.draft().groups().getFirst().taskId()).isEqualTo(redisTask.task().id());
        assertThat(adjusted.draft().plannedRemainingMinutes()).isLessThanOrEqualTo(60);

        var confirmed2 = todayPlan.confirm(date, new ActionCommand(adjusted.version(), adjusted.basis(), "Asia/Shanghai"), UUID.randomUUID());
        assertThat(confirmed2.confirmed().completedItems()).hasSize(1);

        // 4. User B cannot access or include User A's tasks
        identity.set(userB);
        var userBView = todayPlan.get(date, "Asia/Shanghai");
        assertThat(userBView.tasks()).isEmpty();
        assertThat(userBView.confirmed()).isNull();
        assertThatThrownBy(() -> todayPlan.reorder(date,
                new ReorderCommand(userBView.version(), userBView.basis(), "Asia/Shanghai", 60, List.of(new Ref(redisTask.task().id(), null)))))
                .isInstanceOf(IllegalArgumentException.class);

        // 5. Same key with different payload fails with CONFLICT
        identity.set(userA);
        assertThatThrownBy(() -> todayPlan.generate(date,
                new GenerateCommand(initial.version(), initial.basis(), "Asia/Shanghai", 90, "", List.of(), false), genKey))
                .isInstanceOf(BusinessDataException.class)
                .extracting("reason").isEqualTo(CONFLICT);
    }
}
