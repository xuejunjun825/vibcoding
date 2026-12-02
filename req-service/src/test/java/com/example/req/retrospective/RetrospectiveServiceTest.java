package com.example.req.retrospective;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.notify.NotificationWriter;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.ActionPermissionResolver;
import com.example.platform.contract.DataScope;
import com.example.platform.contract.PermissionMatrix;
import com.example.platform.contract.ScopeTier;
import com.example.req.customfield.CustomFieldService;
import com.example.req.project.ProjectScope;
import com.example.req.sys.SysDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 服务层的顺序契约：先判什么、后判什么，抛哪个错误码、detail 长什么样。
 *
 * <p>{@link SysDb} 用内存替身（{@code FakeDb}）而不是 Mockito 的 varargs matcher——复盘服务的
 * SQL 全部走 {@code (sql, Object...)}，按「SQL 里出现哪张表」分派读模型最贴近真实调用顺序，
 * 也不会因为参数个数变化而静默返回空。真正的 SQL/隔离由 curl 与 gate 覆盖。</p>
 */
class RetrospectiveServiceTest {

    private static final long TENANT = 1L;
    private static final long ME = 7L;

    private final FakeDb db = new FakeDb();
    private final ProjectScope projects = mock(ProjectScope.class);
    private final CustomFieldService customFields = mock(CustomFieldService.class);
    private final AuditService audit = mock(AuditService.class);
    private final NotificationWriter notifications = mock(NotificationWriter.class);
    private final ActionPermissionResolver permissions = mock(ActionPermissionResolver.class);

    private RetrospectiveService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(new DataScope(TENANT, ScopeTier.TENANT, Set.of(), null, ME, Set.of()));
        TenantContext.setPrincipal(new TenantContext.Principal(ME, "dev1", "开发一号", "t1", "演示租户",
                List.of("DEV"), Set.of(), null));
        when(permissions.decide(anyString(), anyString()))
                .thenReturn(PermissionMatrix.Access.ALLOW);
        when(customFields.values(anyString(), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(Map.of());
        service = new RetrospectiveService(db, projects, customFields, audit, notifications,
                permissions);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------------ R1 / R2

    @Test
    @DisplayName("建单拒绝未知 type")
    void createRejectsUnknownType() {
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.create(create("SPRINT", "BIG_RELEASE", null, null, null)));
        assertThat(error.code()).isEqualTo("INVALID_RETRO_TYPE");
        assertThat(error.status()).isEqualTo(400);
    }

    @Test
    @DisplayName("R1 PHASE 不能挂 ROLLBACK 触发原因")
    void createRejectsPhaseWithRollback() {
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.create(create("PHASE", "ROLLBACK", null, null, null)));
        assertThat(error.code()).isEqualTo("INVALID_TRIGGER_REASON");
        assertThat(error.detail()).containsKey("allowed");
    }

    @Test
    @DisplayName("R1 PHASE 缺 releaseId 直接 400")
    void createRejectsPhaseWithoutRelease() {
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.create(create("PHASE", "BIG_RELEASE", null, null, null)));
        assertThat(error.code()).isEqualTo("RETRO_RELEASE_REQUIRED");
    }

    @Test
    @DisplayName("R1 INCIDENT 缺 incidentScope 直接 400")
    void createRejectsIncidentWithoutScope() {
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.create(create("INCIDENT", "MANUAL", null, null, "  ")));
        assertThat(error.code()).isEqualTo("RETRO_INCIDENT_SCOPE_REQUIRED");
    }

    @Test
    @DisplayName("R2 关联需求超过 50 条先于任何读库被拒")
    void createRejectsTooManyRequirements() {
        List<Long> ids = new ArrayList<>();
        for (long i = 1; i <= 51; i++) {
            ids.add(i);
        }
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.create(create("INCIDENT", "MANUAL", null, null, "影响 1 张单", ids)));
        assertThat(error.code()).isEqualTo("RETRO_REQUIREMENT_LIMIT");
        assertThat(db.calls).isEmpty();
    }

    @Test
    @DisplayName("没有 retro.action.create=ALLOW 时建单 403")
    void createRequiresCreateAction() {
        when(permissions.decide(RetrospectiveService.MENU, RetrospectiveService.ACTION_CREATE))
                .thenReturn(PermissionMatrix.Access.DENY);
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.create(create("PHASE", "BIG_RELEASE", null, 1L, null)));
        assertThat(error.status()).isEqualTo(403);
        assertThat(error.code()).isEqualTo("RETRO_NOT_ALLOWED");
    }

    // ------------------------------------------------------------------ R3 / R4 / R6

    @Test
    @DisplayName("R3 CLOSED 后 PUT 一律 409 RETRO_CLOSED")
    void updateClosedRetroIsRejected() {
        db.rowFn = sql -> Optional.of(retroRow(9L, "PHASE", "CLOSED", "BIG_RELEASE", ME));
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.update(9L, new RetroViews.UpdateRequest("改标题", null, null, null,
                        null, null, null, null)));
        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo("RETRO_CLOSED");
    }

    @Test
    @DisplayName("R3 非法流转 409 ILLEGAL_TRANSITION，detail 带 from/action")
    void transitionRejectsIllegalEdge() {
        db.rowFn = sql -> Optional.of(retroRow(9L, "PHASE", "DRAFT", "BIG_RELEASE", ME));
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.transition(9L, new RetroViews.TransitionRequest("close", null)));
        assertThat(error.code()).isEqualTo("ILLEGAL_TRANSITION");
        assertThat(error.detail()).containsEntry("from", "DRAFT").containsEntry("action", "close");
    }

    @Test
    @DisplayName("R4 还有未收口措施时 close 409，detail 只有 openSeqs")
    void closeWithOpenActionsReturnsOpenSeqs() {
        db.rowFn = sql -> Optional.of(retroRow(9L, "PHASE", "REVIEWING", "BIG_RELEASE", ME));
        db.rowsFn = sql -> sql.contains("SELECT seq FROM retro_action")
                ? List.of(new Object[] {1}, new Object[] {3}) : List.of();
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.transition(9L, new RetroViews.TransitionRequest("close", null)));
        assertThat(error.code()).isEqualTo("RETRO_ACTIONS_OPEN");
        assertThat(error.detail()).containsOnlyKeys("openSeqs");
        assertThat(error.detail().get("openSeqs")).isEqualTo(List.of(1, 3));
    }

    @Test
    @DisplayName("R6 INCIDENT 提交评审前没有附件 409")
    void submitReviewRequiresIncidentReport() {
        db.rowFn = sql -> sql.contains("FROM attachment")
                ? Optional.of(new Object[] {0L})
                : Optional.of(retroRow(9L, "INCIDENT", "IN_PROGRESS", "P1_DEFECT", ME));
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.transition(9L, new RetroViews.TransitionRequest("submit_review", null)));
        assertThat(error.code()).isEqualTo("RETRO_INCIDENT_REPORT_REQUIRED");
    }

    // ------------------------------------------------------------------ 措施

    @Test
    @DisplayName("R4 措施截止日不能早于今天")
    void addActionRejectsPastDueDate() {
        db.rowFn = sql -> Optional.of(retroRow(9L, "PHASE", "DRAFT", "BIG_RELEASE", ME));
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.addAction(9L, new RetroViews.ActionCreateRequest("补文档", ME,
                        LocalDate.now().minusDays(1).toString(), "看评审记录")));
        assertThat(error.code()).isEqualTo("RETRO_DUE_DATE_INVALID");
    }

    @Test
    @DisplayName("S4-3 措施缺 verifyMethod 返回 400 VALIDATION_FAILED 且 detail.field=verifyMethod")
    void addActionRequiresVerifyMethod() {
        db.rowFn = sql -> Optional.of(retroRow(9L, "PHASE", "DRAFT", "BIG_RELEASE", ME));
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.addAction(9L, new RetroViews.ActionCreateRequest("补文档", ME,
                        LocalDate.now().plusDays(3).toString(), null)));
        assertThat(error.status()).isEqualTo(400);
        assertThat(error.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(error.detail()).containsEntry("field", "verifyMethod");
    }

    @Test
    @DisplayName("S4-3 措施缺 ownerUserId / dueDate / content 同样是 VALIDATION_FAILED")
    void addActionRequiresEveryContractField() {
        db.rowFn = sql -> Optional.of(retroRow(9L, "PHASE", "DRAFT", "BIG_RELEASE", ME));
        for (RetroViews.ActionCreateRequest req : List.of(
                new RetroViews.ActionCreateRequest("补文档", null,
                        LocalDate.now().plusDays(3).toString(), "看评审记录"),
                new RetroViews.ActionCreateRequest("补文档", ME, null, "看评审记录"),
                new RetroViews.ActionCreateRequest("  ", ME,
                        LocalDate.now().plusDays(3).toString(), "看评审记录"))) {
            ApiException error = catchThrowableOfType(ApiException.class,
                    () -> service.addAction(9L, req));
            assertThat(error.code()).isEqualTo("VALIDATION_FAILED");
        }
    }

    @Test
    @DisplayName("S3-7 CLOSED 后删除措施返回 409 RETRO_CLOSED（优先于可删性判定）")
    void deleteActionOnClosedRetroIsClosedFirst() {
        db.rowFn = sql -> sql.contains("FROM retro_action a")
                ? Optional.of(actionRow(31L, "OPEN", "2026-12-01T09:00:00"))
                : Optional.of(retroRow(9L, "PHASE", "CLOSED", "BIG_RELEASE", ME));
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.deleteAction(9L, 31L));
        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo("RETRO_CLOSED");
    }

    @Test
    @DisplayName("S7-2 厂商能看关联需求指派给本方的复盘，看不到无关的")
    void vendorSeesOnlyLinkedRetrospectives() {
        DataScope vendor = new DataScope(1L, ScopeTier.VENDOR, Set.of(), 77L, 5L, Set.of());
        TenantContext.set(vendor);
        db.rowFn = sql -> Optional.of(retroRow(9L, "PHASE", "IN_PROGRESS", "BIG_RELEASE", 3L));
        db.countFn = sql -> sql.contains("assignee_vendor_id") ? 1L : 0L;
        assertThat(service.detail(9L).id()).isEqualTo(9L);

        db.countFn = sql -> 0L;
        ApiException denied = catchThrowableOfType(ApiException.class, () -> service.detail(9L));
        assertThat(denied.status()).isEqualTo(404);
    }

    @Test
    @DisplayName("已提醒的措施删除返回 RETRO_ACTION_REMINDED 且带 reminderSentAt")
    void deleteRemindedActionUsesDedicatedCode() {
        db.rowFn = sql -> sql.contains("FROM retro_action a")
                ? Optional.of(actionRow(31L, "OPEN", "2026-12-01T09:00:00"))
                : Optional.of(retroRow(9L, "PHASE", "IN_PROGRESS", "BIG_RELEASE", ME));
        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.deleteAction(9L, 31L));
        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo("RETRO_ACTION_REMINDED");
        assertThat(error.detail()).containsEntry("reminderSentAt", "2026-12-01T09:00:00");
    }

    // ------------------------------------------------------------------ 读模型 / 定时扫描

    @Test
    @DisplayName("详情返回服务端推导的 allowedTransitions（仅供展示）")
    void detailExposesAllowedTransitions() {
        db.rowFn = sql -> Optional.of(retroRow(9L, "PHASE", "REVIEWING", "BIG_RELEASE", ME));
        db.rowsFn = sql -> List.of();
        RetroViews.RetroDetail detail = service.detail(9L);
        assertThat(detail.allowedTransitions()).containsExactly("close");
        assertThat(detail.actionStats()).isEqualTo(
                new RetroViews.ActionStats(0, 0, 0, 0, 0, 0));
    }

    @Test
    @DisplayName("非 PLATFORM_ADMIN/PMO 手动触发提醒扫描 403")
    void reminderScanIsRestricted() {
        ApiException error = catchThrowableOfType(ApiException.class, service::reminderScan);
        assertThat(error.status()).isEqualTo(403);
        assertThat(error.code()).isEqualTo("RETRO_NOT_ALLOWED");
    }

    // ------------------------------------------------------------------ 夹具

    private RetroViews.CreateRequest create(String type, String trigger, Long releaseId,
                                            Long projectId, String incidentScope) {
        return create(type, trigger, releaseId, projectId, incidentScope, List.of());
    }

    private RetroViews.CreateRequest create(String type, String trigger, Long releaseId,
                                            Long projectId, String incidentScope,
                                            List<Long> requirementIds) {
        return new RetroViews.CreateRequest(type, "复盘标题", projectId, releaseId, trigger, null,
                null, null, null, null, null, incidentScope, requirementIds);
    }

    static Object[] retroRow(long id, String type, String status, String trigger, long owner) {
        return new Object[] {id, "RTO-9", type, "复盘标题", status, trigger, null, null, owner,
                null, null, null, null, null, null, null, null,
                LocalDateTime.of(2026, 11, 1, 10, 0), LocalDateTime.of(2026, 11, 2, 10, 0), 0,
                "订单中台", "DEMO-REL-1", "产品经理-张"};
    }

    static Object[] actionRow(long id, String status, String reminderSentAt) {
        return new Object[] {id, 1, "补文档", ME, LocalDate.now().plusDays(3), "看文档",
                status, reminderSentAt, null, null, null, null,
                LocalDateTime.of(2026, 11, 20, 9, 0), 0, "研发-赵", null};
    }

    /** 按 SQL 里出现的表名分派的 SysDb 替身；未显式配置的读取返回空/0。 */
    static final class FakeDb extends SysDb {

        final List<String> calls = new ArrayList<>();
        Function<String, List<Object[]>> rowsFn = sql -> List.of();
        Function<String, Optional<Object[]>> rowFn = sql -> Optional.empty();
        Function<String, Long> countFn = sql -> 0L;
        Function<String, Integer> updateFn = sql -> 1;
        long nextId = 100L;

        @Override
        public List<Object[]> rows(String sql, Object... params) {
            calls.add(sql);
            return rowsFn.apply(sql);
        }

        @Override
        public Optional<Object[]> row(String sql, Object... params) {
            calls.add(sql);
            return rowFn.apply(sql);
        }

        @Override
        public long count(String sql, Object... params) {
            calls.add(sql);
            return countFn.apply(sql);
        }

        @Override
        public int update(String sql, Object... params) {
            calls.add(sql);
            return updateFn.apply(sql);
        }

        @Override
        public long insert(String sql, Object... params) {
            calls.add(sql);
            return nextId++;
        }
    }
}
