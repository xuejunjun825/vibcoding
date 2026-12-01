package com.example.req.release;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.scope.ScopedJdbc;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import com.example.platform.contract.ScopeTier;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 契约 S1/S2/S4：冻结幂等、重拍降级旧行、差异逐字段并带变更单证据。
 *
 * <p>这些断言不需要数据库：冻结读的是 {@link EntityManager} 的成员行，读路径走
 * {@link ScopedJdbc} 的两条 SQL（基线行 / 当前成员 / 变更证据），三者都可以按 SQL 形状桩掉。</p>
 */
class ReqBaselineServiceTest {

    private ReqBaselineRepository baselines;
    private ReqBaselineItemRepository items;
    private ReleaseRepository releases;
    private ScopedJdbc jdbc;
    private EntityManager entityManager;
    private AuditService audit;
    private ReleaseService releaseService;
    private ReqBaselineService service;

    @BeforeEach
    void setUp() {
        baselines = mock(ReqBaselineRepository.class);
        items = mock(ReqBaselineItemRepository.class);
        releases = mock(ReleaseRepository.class);
        jdbc = mock(ScopedJdbc.class);
        entityManager = mock(EntityManager.class);
        audit = mock(AuditService.class);
        releaseService = mock(ReleaseService.class);
        service = new ReqBaselineService(baselines, items, releases, jdbc, entityManager, audit,
                provider(releaseService));
        TenantContext.set(DataScope.of(1L, ScopeTier.TENANT, Set.of(), null, 7L, Set.of()));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private static <T> ObjectProvider<T> provider(T bean) {
        return new ObjectProvider<>() {
            @Override
            public T getObject() {
                return bean;
            }

            @Override
            public T getObject(Object... args) {
                return bean;
            }
        };
    }

    private ReleaseEntity release(String status) {
        ReleaseEntity entity = new ReleaseEntity();
        entity.setId(5L);
        entity.setTenantId(1L);
        entity.setCode("DEMO-REL-1");
        entity.setStatus(status);
        entity.setDomainId(10L);
        return entity;
    }

    private void snapshotRows(Object[]... rows) {
        Query query = mock(Query.class);
        when(entityManager.createNativeQuery(anyString())).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.getResultList()).thenReturn(List.of(rows));
    }

    private static Object[] row(long id, String code, String status, BigDecimal estimate) {
        return new Object[]{id, code, "RD", status, null, "P1", 10L, 5L, 3L, estimate, null,
                "标题-" + code};
    }

    @Test
    void repeatedLockDoesNotAddASecondBaseline() {
        ReqBaselineEntity active = new ReqBaselineEntity();
        active.setId(11L);
        active.setReleaseId(5L);
        active.setCode("BASE-DEMO-REL-1-1");
        active.setStatus(ReqBaselineEntity.STATUS_ACTIVE);
        active.setFrozenAt(LocalDateTime.now());
        active.setMemberCount(2);
        active.setTotalEstimateDays(new BigDecimal("3.00"));
        active.setContentHash("a".repeat(64));
        when(baselines.findFirstByTenantIdAndReleaseIdAndStatusOrderByIdAsc(
                1L, 5L, ReqBaselineEntity.STATUS_ACTIVE)).thenReturn(Optional.of(active));

        ReqBaselineViews.Summary summary = service.freezeOnLock(release(ReleaseService.STATUS_LOCKED),
                TenantContext.require());

        assertThat(summary.code()).isEqualTo("BASE-DEMO-REL-1-1");
        verify(baselines, never()).save(any());
        verify(items, never()).saveAll(any());
        verifyNoInteractions(audit);
    }

    @Test
    void firstLockWritesHashTotalsAndAuditInOneGo() {
        when(baselines.findFirstByTenantIdAndReleaseIdAndStatusOrderByIdAsc(
                anyLong(), anyLong(), eq(ReqBaselineEntity.STATUS_ACTIVE))).thenReturn(Optional.empty());
        when(baselines.countByTenantIdAndReleaseId(1L, 5L)).thenReturn(0L);
        when(baselines.findByTenantIdAndCode(eq(1L), anyString())).thenReturn(Optional.empty());
        when(baselines.save(any())).thenAnswer(invocation -> {
            ReqBaselineEntity entity = invocation.getArgument(0);
            if (entity.getId() == null) {
                entity.setId(99L);
            }
            return entity;
        });
        snapshotRows(row(2L, "REQ-2", "DRAFT", new BigDecimal("1.0")),
                row(1L, "REQ-1", "DRAFT", new BigDecimal("2.5")));

        ReqBaselineViews.Summary summary = service.freezeOnLock(release(ReleaseService.STATUS_LOCKED),
                TenantContext.require());

        assertThat(summary.code()).isEqualTo("BASE-DEMO-REL-1-1");
        assertThat(summary.memberCount()).isEqualTo(2);
        assertThat(summary.totalEstimateDays()).isEqualByComparingTo("3.50");
        List<ReqBaselineViews.Item> expected = List.of(
                new ReqBaselineViews.Item(1L, "REQ-1", "RD", "DRAFT", null, "P1", 10L, 5L, 3L,
                        new BigDecimal("2.5"), null, "标题-REQ-1"),
                new ReqBaselineViews.Item(2L, "REQ-2", "RD", "DRAFT", null, "P1", 10L, 5L, 3L,
                        new BigDecimal("1.0"), null, "标题-REQ-2"));
        assertThat(summary.contentHash()).isEqualTo(ReqBaselineHasher.hash(expected));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReqBaselineItemEntity>> rows = ArgumentCaptor.forClass(List.class);
        verify(items).saveAll(rows.capture());
        assertThat(rows.getValue()).hasSize(2)
                .allSatisfy(item -> assertThat(item.getBaselineId()).isEqualTo(99L));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> detail = ArgumentCaptor.forClass(Map.class);
        verify(audit).record(eq(ReqBaselineService.AUDIT_FREEZE), eq(ReqBaselineService.BIZ_TYPE),
                eq(99L), detail.capture());
        assertThat(detail.getValue())
                .containsEntry("memberCount", 2)
                .containsEntry("code", "BASE-DEMO-REL-1-1");
    }

    @Test
    void refreezeOnUnlockedReleaseIsRejected() {
        when(releaseService.requireVisible(5L)).thenReturn(release(ReleaseService.STATUS_PLAN));

        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.refreeze(5L, "调整后重拍"));

        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo("RELEASE_NOT_LOCKED");
    }

    @Test
    void refreezeWithoutReasonIsRejected() {
        when(releaseService.requireVisible(5L)).thenReturn(release(ReleaseService.STATUS_LOCKED));

        ApiException error = catchThrowableOfType(ApiException.class,
                () -> service.refreeze(5L, "   "));

        assertThat(error.status()).isEqualTo(400);
        assertThat(error.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(error.detail()).containsEntry("field", "reason");
    }

    @Test
    void refreezeSupersedesThePreviousActiveBaseline() {
        when(releaseService.requireVisible(5L)).thenReturn(release(ReleaseService.STATUS_LOCKED));
        ReqBaselineEntity previous = new ReqBaselineEntity();
        previous.setId(11L);
        previous.setReleaseId(5L);
        previous.setCode("BASE-DEMO-REL-1-1");
        previous.setStatus(ReqBaselineEntity.STATUS_ACTIVE);
        when(baselines.findFirstByTenantIdAndReleaseIdAndStatusOrderByIdAsc(
                1L, 5L, ReqBaselineEntity.STATUS_ACTIVE)).thenReturn(Optional.of(previous));
        when(baselines.countByTenantIdAndReleaseId(1L, 5L)).thenReturn(1L);
        when(baselines.findByTenantIdAndCode(eq(1L), anyString())).thenReturn(Optional.empty());
        when(baselines.save(any())).thenAnswer(invocation -> {
            ReqBaselineEntity entity = invocation.getArgument(0);
            if (entity.getId() == null) {
                entity.setId(12L);
            }
            return entity;
        });
        snapshotRows(row(1L, "REQ-1", "DRAFT", new BigDecimal("2.0")));

        ReqBaselineViews.Summary summary = service.refreeze(5L, "PDR 预估从 4 改 6");

        assertThat(previous.getStatus()).isEqualTo(ReqBaselineEntity.STATUS_SUPERSEDED);
        assertThat(summary.id()).isEqualTo(12L);
        assertThat(summary.code()).isEqualTo("BASE-DEMO-REL-1-2");
        assertThat(summary.note()).isEqualTo("PDR 预估从 4 改 6");
        verify(audit).record(eq(ReqBaselineService.AUDIT_REFREEZE), eq(ReqBaselineService.BIZ_TYPE),
                eq(12L), anyMap());
    }

    @Test
    void diffReportsEachChangedFieldWithTheChangeCode() {
        ReqBaselineEntity baseline = new ReqBaselineEntity();
        baseline.setId(11L);
        baseline.setReleaseId(5L);
        baseline.setTenantId(1L);
        baseline.setCode("BASE-DEMO-REL-1-1");
        baseline.setStatus(ReqBaselineEntity.STATUS_ACTIVE);
        baseline.setFrozenAt(LocalDateTime.now().minusHours(1));
        baseline.setMemberCount(2);
        baseline.setTotalEstimateDays(new BigDecimal("4.00"));
        baseline.setContentHash("b".repeat(64));
        when(releaseService.requireVisible(5L)).thenReturn(release(ReleaseService.STATUS_LOCKED));
        when(baselines.findByIdAndTenantId(11L, 1L)).thenReturn(Optional.of(baseline));

        when(jdbc.list(contains("FROM req_baseline_item"), anyMap())).thenReturn(List.of(
                itemRow(1L, "REQ-1", "DRAFT", new BigDecimal("4.0")),
                itemRow(2L, "REQ-2", "DRAFT", new BigDecimal("1.0"))));
        when(jdbc.list(contains("FROM release_requirement rr"), anyMap())).thenReturn(List.of(
                itemRow(1L, "REQ-1", "DRAFT", new BigDecimal("6.0"))));
        when(jdbc.list(contains("FROM req_change_item"), anyMap())).thenReturn(List.of(
                Map.of("requirement_id", 1L, "change_id", 77L, "field", "estimateDays")));

        ReqBaselineViews.Diff diff = service.diff(5L, 11L, null);

        assertThat(diff.against().kind()).isEqualTo("CURRENT");
        assertThat(diff.added()).isEmpty();
        assertThat(diff.removed()).hasSize(1);
        assertThat(diff.removed().get(0).requirementId()).isEqualTo(2L);
        assertThat(diff.changed()).hasSize(1);
        ReqBaselineViews.Changed change = diff.changed().get(0);
        assertThat(change.field()).isEqualTo("estimateDays");
        assertThat(change.before()).isEqualTo("4.00");
        assertThat(change.after()).isEqualTo("6.00");
        assertThat(change.changeCode()).isEqualTo("CHG-77");
        assertThat(diff.summary().addedCount()).isZero();
        assertThat(diff.summary().removedCount()).isEqualTo(1);
        assertThat(diff.summary().changedCount()).isEqualTo(1);
    }

    @Test
    void diffWithoutDifferencesIsEmptyNotNotFound() {
        ReqBaselineEntity baseline = new ReqBaselineEntity();
        baseline.setId(11L);
        baseline.setReleaseId(5L);
        baseline.setTenantId(1L);
        baseline.setCode("BASE-DEMO-REL-1-1");
        baseline.setStatus(ReqBaselineEntity.STATUS_ACTIVE);
        baseline.setFrozenAt(LocalDateTime.now().minusHours(1));
        when(releaseService.requireVisible(5L)).thenReturn(release(ReleaseService.STATUS_LOCKED));
        when(baselines.findByIdAndTenantId(11L, 1L)).thenReturn(Optional.of(baseline));
        when(jdbc.list(contains("FROM req_baseline_item"), anyMap())).thenReturn(List.of(
                itemRow(1L, "REQ-1", "DRAFT", new BigDecimal("4.0"))));
        when(jdbc.list(contains("FROM release_requirement rr"), anyMap())).thenReturn(List.of(
                itemRow(1L, "REQ-1", "DRAFT", new BigDecimal("4.0"))));
        when(jdbc.list(contains("FROM req_change_item"), anyMap())).thenReturn(List.of());

        ReqBaselineViews.Diff diff = service.diff(5L, 11L, null);

        assertThat(diff.added()).isEmpty();
        assertThat(diff.removed()).isEmpty();
        assertThat(diff.changed()).isEmpty();
        assertThat(diff.summary().changedCount()).isZero();
    }

    private static Map<String, Object> itemRow(long id, String code, String status, BigDecimal estimate) {
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("requirement_id", id);
        row.put("id", id);
        row.put("code", code);
        row.put("type", "RD");
        row.put("status", status);
        row.put("parent_id", null);
        row.put("priority", "P1");
        row.put("domain_id", 10L);
        row.put("owner_user_id", 5L);
        row.put("assignee_vendor_id", 3L);
        row.put("estimate_days", estimate);
        row.put("actual_days", null);
        row.put("title", "标题-" + code);
        return row;
    }
}
