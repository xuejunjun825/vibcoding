package com.example.deliver.defect.disposition;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.example.deliver.defect.DefectEntity;
import com.example.deliver.defect.DefectRepository;
import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.notify.NotificationWriter;
import com.example.platform.common.security.PermissionService;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import com.example.platform.contract.PermissionMatrix;
import com.example.platform.contract.ScopeTier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 处置服务单测：R1/R2/R4/R5/R6 的判定顺序与「谁被叫到了」。
 *
 * <p>用 Mockito 而不是 Spring 上下文：这些用例关心的是「同一个输入先报哪个码」与
 * 「联动关闭/提醒到底写没写审计与通知」，起容器只会把这两件事藏进日志里。仓储的 SQL 语义
 * （PUBLISHED 过滤、唯一在案）由集成门禁在真库上验，这里只验服务层的取舍。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DefectDispositionServiceTest {

    private static final long TENANT = 1L;
    private static final long DEFECT_ID = 100L;
    private static final long RELEASE_ID = 10L;
    private static final long RELEASE_2 = 20L;
    private static final long DEV_USER = 42L;

    @Mock
    private DefectDispositionRepository dispositions;
    @Mock
    private DefectRepository defects;
    @Mock
    private LegacyDefectReadModel readModel;
    @Mock
    private AuditService audit;
    @Mock
    private NotificationWriter notifications;
    @Mock
    private PermissionService permissions;
    @Mock
    private NamedParameterJdbcTemplate jdbc;

    private DefectDispositionService service;

    @BeforeEach
    void setUp() {
        service = new DefectDispositionService(dispositions, defects, readModel, audit,
                notifications, permissions, jdbc);
        // 默认用「管理员」口径；需要验 RESTRICTED 的用例自己换成 DEV 身份。
        TenantContext.set(DataScope.system(TENANT));
        // 默认授予 ALLOW：绝大多数用例要验的是状态规则（409），不应被权限 403 抢先。
        when(permissions.decide("defect.list", "defect.action.disposition"))
                .thenReturn(PermissionMatrix.Access.ALLOW);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------------ 夹具

    private static DefectEntity defect(String status, String severity, Long handlerId) {
        DefectEntity entity = new DefectEntity();
        // 缺陷 id 是生成列（没有 setId），测试里用反射钉住——服务只按 id 关联处置，不关心它是怎么来的。
        ReflectionTestUtils.setField(entity, "id", DEFECT_ID);
        entity.setTenantId(TENANT);
        entity.setCode("DEMO-D-04");
        entity.setTitle("导出对账结果偶发超时");
        entity.setSeverity(severity);
        entity.setPriority(severity);
        entity.setStatus(status);
        entity.setHandlerId(handlerId);
        entity.setDomainId(1L);
        entity.setVendorId(null);
        entity.setReleaseId(RELEASE_ID);
        entity.setFoundAt(LocalDateTime.now());
        return entity;
    }

    private void givenDefect(DefectEntity entity) {
        when(defects.findById(DEFECT_ID)).thenReturn(Optional.of(entity));
    }

    private void givenRelease(String status) {
        when(readModel.release(RELEASE_ID)).thenReturn(
                new LegacyDefectReadModel.ReleaseRow(RELEASE_ID, "DEMO-REL-2", status, null));
    }

    private static DefectDispositionEntity activeDisposition() {
        DefectDispositionEntity entity = new DefectDispositionEntity();
        entity.setId(900L);
        entity.setTenantId(TENANT);
        entity.setDefectId(DEFECT_ID);
        entity.setReleaseId(RELEASE_ID);
        entity.setMeasure(DispositionRules.WAIVE);
        entity.setReason("对账导出超时只在百万行极端数据下出现，已评估不影响结算正确性");
        entity.setClosingCondition("下一版接入异步导出后由 QA 回归");
        entity.setDueDate(LocalDate.now().minusDays(1));
        entity.setStatus(DispositionRules.ACTIVE);
        entity.setCreatedBy(DEV_USER);
        ReflectionTestUtils.setField(entity, "createdAt", LocalDateTime.now());
        return entity;
    }

    private static DispositionViews.CreateCommand fixNow() {
        return new DispositionViews.CreateCommand(DispositionRules.FIX_NOW, "本版必修",
                "QA 复测通过", LocalDate.now().plusDays(3), null);
    }

    // ------------------------------------------------------------------ R2 唯一在案

    @Test
    @DisplayName("R2: 已有在案处置 → 409 DISPOSITION_EXISTS（detail.dispositionId 指回那一行）")
    void createRejectsDuplicateActive() {
        givenDefect(defect("IN_PROGRESS", "P2", DEV_USER));
        givenRelease("PUBLISHED");
        when(dispositions.findFirstByTenantIdAndDefectIdAndStatusOrderByIdDesc(TENANT, DEFECT_ID,
                DispositionRules.ACTIVE)).thenReturn(Optional.of(activeDisposition()));

        assertThatThrownBy(() -> service.create(DEFECT_ID, fixNow()))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.DISPOSITION_EXISTS);
                    assertThat(ex.detail()).containsEntry("dispositionId", 900L);
                });
        verify(dispositions, never()).save(any());
    }

    @Test
    @DisplayName("R1（§11-6）: 已关闭缺陷即使有在案行，也先报 DEFECT_ALREADY_CLOSED")
    void closedDefectBeatsDuplicate() {
        givenDefect(defect("CLOSED", "P2", DEV_USER));
        givenRelease("PUBLISHED");

        assertThatThrownBy(() -> service.create(DEFECT_ID, fixNow()))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.DEFECT_ALREADY_CLOSED);
                });
        verify(dispositions, never())
                .findFirstByTenantIdAndDefectIdAndStatusOrderByIdDesc(anyLong(), anyLong(), anyString());
    }

    @Test
    @DisplayName("R1: 版本未发布 → 409 RELEASE_NOT_PUBLISHED（detail.releaseStatus=PLAN）")
    void createRequiresPublishedRelease() {
        givenDefect(defect("IN_PROGRESS", "P2", DEV_USER));
        givenRelease("PLAN");

        assertThatThrownBy(() -> service.create(DEFECT_ID, fixNow()))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.RELEASE_NOT_PUBLISHED);
                    assertThat(ex.detail()).containsEntry("releaseStatus", "PLAN");
                });
    }

    @Test
    @DisplayName("R4: WAIVE P0 → 409 WAIVE_FORBIDDEN_SEVERITY，且没有落库")
    void createRejectsWaiveForP0() {
        givenDefect(defect("IN_PROGRESS", "P0", DEV_USER));
        givenRelease("PUBLISHED");
        when(dispositions.findFirstByTenantIdAndDefectIdAndStatusOrderByIdDesc(TENANT, DEFECT_ID,
                DispositionRules.ACTIVE)).thenReturn(Optional.empty());
        DispositionViews.CreateCommand waive = new DispositionViews.CreateCommand(
                DispositionRules.WAIVE, "极端数据下才出现的导出超时，评估不影响结算正确性",
                "下一版接入异步导出后回归通过", LocalDate.now().plusDays(7), null);

        assertThatThrownBy(() -> service.create(DEFECT_ID, waive))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.WAIVE_FORBIDDEN_SEVERITY);
                    assertThat(ex.detail()).containsEntry("severity", "P0");
                });
        verify(dispositions, never()).save(any());
    }

    // ------------------------------------------------------------------ R8 写权限收口

    @Test
    @DisplayName("R8: DEV=RESTRICTED 且本人是处理人 → 放行，并写 DEFECT_DISPOSITION_CREATE 审计")
    void restrictedDevCanWriteOwnDefect() {
        TenantContext.set(DataScope.of(TENANT, ScopeTier.TENANT, java.util.Set.of(), null,
                DEV_USER, java.util.Set.of()));
        givenDefect(defect("IN_PROGRESS", "P2", DEV_USER));
        givenRelease("PUBLISHED");
        when(permissions.decide("defect.list", "defect.action.disposition"))
                .thenReturn(PermissionMatrix.Access.RESTRICTED);
        when(dispositions.findFirstByTenantIdAndDefectIdAndStatusOrderByIdDesc(TENANT, DEFECT_ID,
                DispositionRules.ACTIVE)).thenReturn(Optional.empty());
        when(dispositions.save(any())).thenAnswer(invocation -> {
            DefectDispositionEntity entity = invocation.getArgument(0);
            entity.setId(901L);
            return entity;
        });

        DispositionViews.DispositionView view = service.create(DEFECT_ID, fixNow());

        assertThat(view.id()).isEqualTo(901L);
        assertThat(view.measure()).isEqualTo(DispositionRules.FIX_NOW);
        assertThat(view.overdue()).isFalse();
        ArgumentCaptor<Map<String, Object>> detail = ArgumentCaptor.forClass(Map.class);
        verify(audit).record(eq("DEFECT_DISPOSITION_CREATE"), eq("DEFECT_DISPOSITION"), eq(901L),
                detail.capture());
        assertThat(detail.getValue()).containsEntry("defectId", DEFECT_ID)
                .containsEntry("measure", DispositionRules.FIX_NOW);
    }

    @Test
    @DisplayName("R8: DEV=RESTRICTED 但缺陷不在本人名下 → 403 FORBIDDEN（不是 409）")
    void restrictedDevCannotWriteOthersDefect() {
        TenantContext.set(DataScope.of(TENANT, ScopeTier.TENANT, java.util.Set.of(), null,
                DEV_USER, java.util.Set.of()));
        givenDefect(defect("IN_PROGRESS", "P2", 77L));
        when(permissions.decide("defect.list", "defect.action.disposition"))
                .thenReturn(PermissionMatrix.Access.RESTRICTED);

        assertThatThrownBy(() -> service.create(DEFECT_ID, fixNow()))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(403);
                    assertThat(ex.code()).isEqualTo("FORBIDDEN");
                });
        verify(dispositions, never()).save(any());
    }

    @Test
    @DisplayName("R8: 其他角色 DENY → 403")
    void deniedRoleCannotWrite() {
        givenDefect(defect("IN_PROGRESS", "P2", DEV_USER));
        when(permissions.decide("defect.list", "defect.action.disposition"))
                .thenReturn(PermissionMatrix.Access.DENY);

        assertThatThrownBy(() -> service.create(DEFECT_ID, fixNow()))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.status()).isEqualTo(403));
    }

    // ------------------------------------------------------------------ 状态机：只有 ACTIVE 可改

    @Test
    @DisplayName("§11-5: 已关闭的处置不能改 → 409 DISPOSITION_NOT_ACTIVE")
    void updateRejectsClosedDisposition() {
        DefectDispositionEntity closed = activeDisposition();
        closed.setStatus(DispositionRules.CLOSED);
        when(dispositions.findByIdAndTenantId(900L, TENANT)).thenReturn(Optional.of(closed));
        givenDefect(defect("IN_PROGRESS", "P2", DEV_USER));

        assertThatThrownBy(() -> service.update(900L,
                new DispositionViews.UpdateCommand(null, "改理由", null, null, null)))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.DISPOSITION_NOT_ACTIVE);
                });
        verify(dispositions, never()).save(any());
    }

    @Test
    @DisplayName("关闭在案处置：状态 CLOSED + closedBy/closedAt + DEFECT_DISPOSITION_CLOSE 审计")
    void closeMarksClosedAndAudits() {
        DefectDispositionEntity active = activeDisposition();
        when(dispositions.findByIdAndTenantId(900L, TENANT)).thenReturn(Optional.of(active));
        when(dispositions.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        givenDefect(defect("IN_PROGRESS", "P2", DEV_USER));

        DispositionViews.DispositionView view = service.close(900L,
                new DispositionViews.CloseCommand("缺陷已随版本修复"));

        assertThat(view.status()).isEqualTo(DispositionRules.CLOSED);
        assertThat(view.closedAt()).isNotNull();
        assertThat(active.getClosedBy()).isNull(); // system scope userId=0 → 不写操作人
        verify(audit).record(eq("DEFECT_DISPOSITION_CLOSE"), eq("DEFECT_DISPOSITION"), eq(900L),
                anyMap());
    }

    // ------------------------------------------------------------------ R5 联动

    @Test
    @DisplayName("R5: 缺陷关闭时自动关闭在案处置，写 DEFECT_DISPOSITION_AUTO_CLOSED（含 trigger）")
    void autoCloseClosesActiveDisposition() {
        DefectDispositionEntity active = activeDisposition();
        when(dispositions.findFirstByTenantIdAndDefectIdAndStatusOrderByIdDesc(TENANT, DEFECT_ID,
                DispositionRules.ACTIVE)).thenReturn(Optional.of(active));
        when(dispositions.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        boolean closed = service.autoCloseForDefect(TENANT, DEFECT_ID, DEV_USER, "verify_pass");

        assertThat(closed).isTrue();
        assertThat(active.getStatus()).isEqualTo(DispositionRules.CLOSED);
        assertThat(active.getClosedBy()).isEqualTo(DEV_USER);
        ArgumentCaptor<Map<String, Object>> detail = ArgumentCaptor.forClass(Map.class);
        verify(audit).record(eq("DEFECT_DISPOSITION_AUTO_CLOSED"), eq("DEFECT_DISPOSITION"),
                eq(900L), detail.capture());
        assertThat(detail.getValue()).containsEntry("trigger", "verify_pass")
                .containsEntry("defectId", DEFECT_ID);
    }

    @Test
    @DisplayName("R5: 没有在案处置时联动是空操作（未登记不是错误）")
    void autoCloseIsNoOpWithoutActive() {
        when(dispositions.findFirstByTenantIdAndDefectIdAndStatusOrderByIdDesc(TENANT, DEFECT_ID,
                DispositionRules.ACTIVE)).thenReturn(Optional.empty());

        assertThat(service.autoCloseForDefect(TENANT, DEFECT_ID, DEV_USER, "close")).isFalse();
        verify(dispositions, never()).save(any());
        verify(audit, never()).record(anyString(), anyString(), any(), anyMap());
    }

    // ------------------------------------------------------------------ R6 提醒

    @Test
    @DisplayName("R6: 非 PLATFORM_ADMIN/PMO 手动扫描 → 403（扫描会群发通知）")
    void reminderScanRequiresAdminOrPmo() {
        TenantContext.setPrincipal(new TenantContext.Principal(DEV_USER, "dev1", "开发一",
                "t1", "演示租户", List.of("DEV"), java.util.Set.of(), null));

        assertThatThrownBy(() -> service.reminderScan())
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(403);
                    assertThat(ex.code()).isEqualTo("FORBIDDEN");
                });
        verify(notifications, never()).send(anyLong(), anyString(), anyString(), anyString(),
                anyString(), any());
    }

    @Test
    @DisplayName("R6: 逾期且当天未提醒 → 发 1 条 DEFECT_DISPOSITION_OVERDUE，返回 scanned=1 reminded=1")
    void scanSendsOnceForOverdueCase() {
        LocalDate today = LocalDate.of(2026, 12, 2);
        when(readModel.overdueCases(today)).thenReturn(List.of(new LegacyDefectReadModel.OverdueCase(
                900L, DEFECT_ID, "DEMO-D-04", "导出对账结果偶发超时", "P2", DispositionRules.WAIVE,
                today.minusDays(1), DEV_USER)));
        when(jdbc.queryForObject(anyString(), anyMap(), eq(Integer.class))).thenReturn(0);

        DispositionViews.ReminderScanResult result = service.scanOverdue(today);

        assertThat(result.scanned()).isEqualTo(1);
        assertThat(result.reminded()).isEqualTo(1);
        verify(notifications).send(eq(DEV_USER), eq("DEFECT_DISPOSITION_OVERDUE"), anyString(),
                anyString(), eq("DEFECT_DISPOSITION"), eq(900L));
    }

    @Test
    @DisplayName("R6: 当天已提醒过 → 不重复发（scanned 仍计数，reminded=0）")
    void scanIsIdempotentWithinTheDay() {
        LocalDate today = LocalDate.of(2026, 12, 2);
        when(readModel.overdueCases(today)).thenReturn(List.of(new LegacyDefectReadModel.OverdueCase(
                900L, DEFECT_ID, "DEMO-D-04", "导出对账结果偶发超时", "P2", DispositionRules.WAIVE,
                today.minusDays(1), DEV_USER)));
        when(jdbc.queryForObject(anyString(), anyMap(), eq(Integer.class))).thenReturn(1);

        DispositionViews.ReminderScanResult result = service.scanOverdue(today);

        assertThat(result.scanned()).isEqualTo(1);
        assertThat(result.reminded()).isZero();
        verify(notifications, never()).send(anyLong(), anyString(), anyString(), anyString(),
                anyString(), any());
    }

    @Test
    @DisplayName("R6: 没有处理人也没有报告人（userId<=0）→ 跳过，不发给自己")
    void scanSkipsCaseWithoutRecipient() {
        LocalDate today = LocalDate.of(2026, 12, 2);
        when(readModel.overdueCases(today)).thenReturn(List.of(new LegacyDefectReadModel.OverdueCase(
                900L, DEFECT_ID, "DEMO-D-04", "标题", "P2", DispositionRules.WAIVE,
                today.minusDays(1), 0L)));

        DispositionViews.ReminderScanResult result = service.scanOverdue(today);

        assertThat(result.reminded()).isZero();
        verify(notifications, never()).send(anyLong(), anyString(), anyString(), anyString(),
                anyString(), any());
    }

    // ------------------------------------------------------------------ 汇总（纯函数）

    @Test
    @DisplayName("汇总：total=行数、pending=未登记、按 measure 分桶、overdue 只算在案逾期")
    void tallyComputesSummary() {
        DispositionViews.DispositionView waiveOverdue = new DispositionViews.DispositionView(
                1L, 100L, DispositionRules.WAIVE, "理由", "关闭条件", LocalDate.now().minusDays(1),
                null, null, DispositionRules.ACTIVE, true, LocalDateTime.now(), null, null);
        DispositionViews.DispositionView defer = new DispositionViews.DispositionView(
                2L, 101L, DispositionRules.DEFER_TO_RELEASE, "理由", "关闭条件", LocalDate.now().plusDays(7),
                RELEASE_2, "DEMO-REL-1", DispositionRules.ACTIVE, false, LocalDateTime.now(),
                null, null);
        List<DispositionViews.LegacyRow> rows = List.of(
                new DispositionViews.LegacyRow(100L, "DEMO-D-04", "t", "P2", "P2", "IN_PROGRESS",
                        DEV_USER, LocalDateTime.now(), RELEASE_ID, waiveOverdue),
                new DispositionViews.LegacyRow(101L, "DEMO-D-05", "t", "P2", "P2", "IN_PROGRESS",
                        DEV_USER, LocalDateTime.now(), RELEASE_ID, defer),
                new DispositionViews.LegacyRow(102L, "DEMO-D-06", "t", "P3", "P3", "IN_PROGRESS",
                        DEV_USER, LocalDateTime.now(), RELEASE_ID, null));

        DispositionViews.Summary summary = LegacyDefectReadModel.tally(RELEASE_ID, rows);

        assertThat(summary.releaseId()).isEqualTo(RELEASE_ID);
        assertThat(summary.total()).isEqualTo(3);
        assertThat(summary.pending()).isEqualTo(1);
        assertThat(summary.waive()).isEqualTo(1);
        assertThat(summary.defer()).isEqualTo(1);
        assertThat(summary.fixNow()).isZero();
        assertThat(summary.overdue()).isEqualTo(1);
    }
}
