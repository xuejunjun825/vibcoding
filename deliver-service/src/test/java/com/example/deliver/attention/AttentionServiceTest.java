package com.example.deliver.attention;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.notify.NotificationWriter;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 逾期中心服务层单测：筛选归一化、分页边界、workload 缺省区间、扫描的角色门槛与「每人每天一条」。
 *
 * <p>与 r55 的处置服务单测同一套取舍：用 Mockito 而不是 Spring 上下文，因为这些用例关心的
 * 是「同一个输入先报哪个码」「到底是谁被叫到了（通知 / 审计 / SQL）」。判定口径与 SQL 形状
 * 由 {@link AttentionOverdueCatalogTest} 负责，真库语义由门禁脚本负责。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AttentionServiceTest {

    private static final long TENANT = 1L;

    @Mock
    private AttentionQuery query;
    @Mock
    private AuditService audit;
    @Mock
    private NotificationWriter notifications;
    @Mock
    private NamedParameterJdbcTemplate jdbc;

    private AttentionService service;

    @BeforeEach
    void setUp() {
        service = new AttentionService(query, audit, notifications, jdbc);
        TenantContext.set(DataScope.system(TENANT));
        // 默认是平台管理员：读接口与扫描的用例都不该被 403 抢先，需要验门槛的用例自己换身份。
        TenantContext.setPrincipal(principal("PLATFORM_ADMIN"));
        when(query.summary(any(), any())).thenReturn(
                new AttentionViews.Summary(0L, Map.of(), Map.of(), LocalDateTime.now()));
        when(query.items(any(), any(), eq(1), eq(AttentionService.DEFAULT_SIZE)))
                .thenReturn(new AttentionViews.ItemsPage(List.of(), 0L, 1,
                        AttentionService.DEFAULT_SIZE));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------------ 夹具

    private static TenantContext.Principal principal(String... roles) {
        return new TenantContext.Principal(7L, "admin", "平台管理员", "demo", "演示租户",
                List.of(roles), null, null);
    }

    private static AttentionViews.Item item(long id, long ownerId, String type, long overdueDays,
                                            String severity) {
        return new AttentionViews.Item(id, type, type + "-" + id, "标题 " + id, "IN_DEV",
                severity, ownerId, "研发-" + ownerId, 1L, "订单域",
                LocalDate.now().minusDays(overdueDays), overdueDays, "/x/" + id);
    }

    private void givenOverdue(AttentionViews.Item... items) {
        when(query.all(any(), any(), any(Integer.class))).thenReturn(List.of(items));
    }

    private void givenRemindedToday(long count) {
        when(jdbc.queryForObject(anyString(), anyMap(), eq(Long.class))).thenReturn(count);
    }

    private static ApiException catchApi(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        try {
            call.call();
        } catch (ApiException ex) {
            return ex;
        } catch (Throwable other) {
            throw new AssertionError("expected ApiException, got " + other, other);
        }
        throw new AssertionError("expected ApiException, nothing was thrown");
    }

    // ------------------------------------------------------------------ 读接口

    @Test
    @DisplayName("summary 与 items 用同一组筛选（R1 同源：两处不能各自拼条件）")
    void summaryAndItemsShareTheSameFilter() {
        service.summary("requirement", "42", "3", "p1", "7");
        service.items("requirement", "42", "3", "p1", 2, 50, "7");

        ArgumentCaptor<AttentionQuery.Filter> summaryFilter =
                ArgumentCaptor.forClass(AttentionQuery.Filter.class);
        ArgumentCaptor<AttentionQuery.Filter> itemsFilter =
                ArgumentCaptor.forClass(AttentionQuery.Filter.class);
        verify(query).summary(summaryFilter.capture(), any());
        verify(query).items(itemsFilter.capture(), any(), eq(2), eq(50));

        assertThat(summaryFilter.getValue()).isEqualTo(itemsFilter.getValue());
        assertThat(summaryFilter.getValue().type()).isEqualTo("REQUIREMENT");
        assertThat(summaryFilter.getValue().severity()).isEqualTo("P1");
        assertThat(summaryFilter.getValue().ownerId()).isEqualTo(42L);
        assertThat(summaryFilter.getValue().domainId()).isEqualTo(3L);
        assertThat(summaryFilter.getValue().projectId()).isEqualTo(7L);
    }

    @Test
    @DisplayName("缺省的筛选是「全都要」而不是「都不要」：空串一律归为 null")
    void blankFiltersMeanNoFilter() {
        service.summary("", "  ", null, "", null);
        ArgumentCaptor<AttentionQuery.Filter> filter =
                ArgumentCaptor.forClass(AttentionQuery.Filter.class);
        verify(query).summary(filter.capture(), any());
        assertThat(filter.getValue().type()).isNull();
        assertThat(filter.getValue().severity()).isNull();
        assertThat(filter.getValue().ownerId()).isNull();
        assertThat(filter.getValue().domainId()).isNull();
        assertThat(filter.getValue().projectId()).isNull();
    }

    @Test
    @DisplayName("非法 type → 400 VALIDATION_FAILED，detail.allowed 列出五类")
    void unknownTypeIsRejectedWithAllowedList() {
        ApiException ex = catchApi(() -> service.items("BUG", null, null, null, 1, 20, null));
        assertThat(ex.status()).isEqualTo(400);
        assertThat(ex.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(ex.detail()).containsEntry("field", "type").containsEntry("value", "BUG");
        assertThat(ex.detail().get("allowed")).isEqualTo(
                List.of("REQUIREMENT", "SPRINT", "DEFECT", "DEPLOY_ORDER", "RETRO_ACTION"));
    }

    @Test
    @DisplayName("非法 severity → 400，detail.allowed 列出五档")
    void unknownSeverityIsRejected() {
        ApiException ex = catchApi(() -> service.summary(null, null, null, "S1", null));
        assertThat(ex.status()).isEqualTo(400);
        assertThat(ex.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(ex.detail().get("allowed")).isEqualTo(List.of("P0", "P1", "P2", "P3", "NONE"));
    }

    @Test
    @DisplayName("ownerId 不是正整数 → 400 且 detail 指出是哪个参数")
    void nonNumericOwnerIdIsRejected() {
        ApiException ex = catchApi(() -> service.items(null, "abc", null, null, 1, 20, null));
        assertThat(ex.status()).isEqualTo(400);
        assertThat(ex.detail()).containsEntry("field", "ownerId").containsEntry("value", "abc");

        ApiException zero = catchApi(() -> service.summary(null, "0", null, null, null));
        assertThat(zero.detail()).containsEntry("field", "ownerId");
    }

    @Test
    @DisplayName("X-Project-Id 非法 → 400 INVALID_PROJECT_HEADER")
    void badProjectHeaderIsRejected() {
        ApiException ex = catchApi(() -> service.summary(null, null, null, null, "proj"));
        assertThat(ex.status()).isEqualTo(400);
        assertThat(ex.code()).isEqualTo("INVALID_PROJECT_HEADER");
        assertThat(ex.detail()).containsEntry("header", "X-Project-Id").containsEntry("value", "proj");
    }

    @Test
    @DisplayName("size 上限 100、非法页码回落 1（契约 R7）")
    void pageAndSizeAreClamped() {
        service.items(null, null, null, null, 0, 5000, null);
        verify(query).items(any(), any(), eq(1), eq(AttentionService.MAX_SIZE));

        service.items(null, null, null, null, null, null, null);
        verify(query).items(any(), any(), eq(1), eq(AttentionService.DEFAULT_SIZE));
    }

    // ------------------------------------------------------------------ workload

    @Test
    @DisplayName("workload 缺省 groupBy=USER、区间=本周一~本周日")
    void workloadDefaultsToThisWeek() {
        service.workload(null, null, null, null);
        LocalDate today = LocalDate.now();
        verify(query).workload(
                eq(today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))),
                eq(today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))),
                eq("USER"), isNull(), any());
    }

    @Test
    @DisplayName("workload from>to → 400，且不查库")
    void workloadRejectsInvertedRange() {
        ApiException ex = catchApi(() -> service.workload(LocalDate.of(2026, 12, 7),
                LocalDate.of(2026, 12, 1), "USER", null));
        assertThat(ex.status()).isEqualTo(400);
        assertThat(ex.detail()).containsEntry("field", "from")
                .containsEntry("from", "2026-12-07")
                .containsEntry("to", "2026-12-01");
        verify(query, never()).workload(any(), any(), anyString(), any(), any());
    }

    @Test
    @DisplayName("workload 非法 groupBy → 400，detail.allowed = [USER, DOMAIN]")
    void workloadRejectsUnknownGroupBy() {
        ApiException ex = catchApi(() -> service.workload(null, null, "ROLE", null));
        assertThat(ex.status()).isEqualTo(400);
        assertThat(ex.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(ex.detail().get("allowed")).isEqualTo(List.of("USER", "DOMAIN"));
    }

    @Test
    @DisplayName("workload 的 groupBy 大小写不敏感，X-Project-Id 透传到查询层")
    void workloadNormalisesGroupByAndPassesProject() {
        service.workload(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 7), "domain", "9");
        verify(query).workload(eq(LocalDate.of(2026, 12, 1)), eq(LocalDate.of(2026, 12, 7)),
                eq("DOMAIN"), eq(9L), any());
    }

    // ------------------------------------------------------------------ 提醒扫描

    @Test
    @DisplayName("开发人员扫不了：403 SCAN_FORBIDDEN，且不发通知、不记审计、不查清单")
    void reminderScanIsForbiddenForNonAdmin() {
        TenantContext.setPrincipal(principal("DEV"));
        ApiException ex = catchApi(() -> service.reminderScan());
        assertThat(ex.status()).isEqualTo(403);
        assertThat(ex.code()).isEqualTo("SCAN_FORBIDDEN");
        verify(notifications, never()).send(any(Long.class), anyString(), anyString(),
                anyString(), anyString(), any(Long.class));
        verify(audit, never()).record(anyString(), anyString(), any(), anyMap());
        verify(query, never()).all(any(), any(), any(Integer.class));
        assertThat(service.scanAllTenants(LocalDate.now()).reminded()).isZero();
    }

    @Test
    @DisplayName("PMO 也能扫（门槛是 ADMIN 或 PMO）")
    void pmoCanScan() {
        TenantContext.setPrincipal(principal("PMO"));
        givenOverdue(item(1L, 42L, "DEFECT", 3, "P1"));
        givenRemindedToday(0L);
        assertThat(service.reminderScan().reminded()).isEqualTo(1);
    }

    @Test
    @DisplayName("每人每天一条汇总：内容含总数与前三项，不是每项一条")
    void reminderScanSendsOneSummaryPerOwner() {
        givenOverdue(
                item(1L, 42L, "DEFECT", 9, "P0"),
                item(2L, 42L, "REQUIREMENT", 5, "P2"),
                item(3L, 42L, "RETRO_ACTION", 3, "NONE"),
                item(4L, 42L, "SPRINT", 1, "NONE"),
                item(5L, 43L, "DEFECT", 2, "P3"));
        givenRemindedToday(0L);

        AttentionViews.ReminderScanResult result = service.reminderScan();

        assertThat(result.scanned()).isEqualTo(5);
        assertThat(result.reminded()).isEqualTo(2);
        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(notifications, times(2)).send(any(Long.class), eq("ATTENTION_OVERDUE"),
                title.capture(), content.capture(), eq("ATTENTION"), any(Long.class));
        assertThat(title.getAllValues()).containsExactly("逾期提醒：4 项待处理", "逾期提醒：1 项待处理");
        String first = content.getAllValues().get(0);
        assertThat(first).contains("你有 4 项逾期未处理");
        assertThat(first).contains("1. DEFECT DEFECT-1").contains("2. REQUIREMENT REQUIREMENT-2")
                .contains("3. RETRO_ACTION RETRO_ACTION-3");
        // 第四项不进正文（前三项之后不再罗列）
        assertThat(first).doesNotContain("SPRINT-4");
        assertThat(first).contains("（逾期 9 天）");
    }

    @Test
    @DisplayName("同日再扫：reminded=0，不发通知（每人每天一条的幂等）")
    void reminderScanIsIdempotentWithinTheDay() {
        givenOverdue(item(1L, 42L, "DEFECT", 2, "P1"));
        givenRemindedToday(1L);

        AttentionViews.ReminderScanResult result = service.reminderScan();

        assertThat(result.scanned()).isEqualTo(1);
        assertThat(result.reminded()).isZero();
        verify(notifications, never()).send(any(Long.class), anyString(), anyString(),
                anyString(), anyString(), any(Long.class));
        // 判重窗口是「今天 0 点之后」，键是接收人（一人一条），不是逾期对象
        ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
        verify(jdbc).queryForObject(anyString(), params.capture(), eq(Long.class));
        assertThat(params.getValue()).containsEntry("bizId", 42L)
                .containsEntry("type", "ATTENTION_OVERDUE")
                .containsEntry("tenantId", TENANT)
                .containsEntry("since", LocalDate.now().atStartOfDay());
    }

    @Test
    @DisplayName("审计只记一次 ATTENTION_REMINDER_SCAN，detail = {scanned, reminded}")
    void reminderScanAuditsOnce() {
        givenOverdue(item(1L, 42L, "DEFECT", 2, "P1"), item(2L, 43L, "DEFECT", 4, "P2"));
        givenRemindedToday(0L);

        service.reminderScan();

        ArgumentCaptor<Map<String, Object>> detail = ArgumentCaptor.forClass(Map.class);
        verify(audit, times(1)).record(eq("ATTENTION_REMINDER_SCAN"), eq("ATTENTION"),
                isNull(), detail.capture());
        assertThat(detail.getValue()).containsEntry("scanned", 2).containsEntry("reminded", 2);
    }

    @Test
    @DisplayName("没有负责人的逾期项进不了提醒（scanned 仍计入总数）")
    void ownerlessItemsAreCountedButNotReminded() {
        givenOverdue(item(1L, 0L, "SPRINT", 4, "NONE"), item(2L, 42L, "DEFECT", 4, "P2"));
        givenRemindedToday(0L);

        AttentionViews.ReminderScanResult result = service.reminderScan();

        assertThat(result.scanned()).isEqualTo(2);
        assertThat(result.reminded()).isEqualTo(1);
    }

    @Test
    @DisplayName("跨租户扫描：逐租户切 DataScope，结果累加，每租户一条审计")
    void scanAllTenantsWalksEveryTenant() {
        when(jdbc.queryForList(anyString(), anyMap(), eq(Long.class)))
                .thenReturn(List.of(1L, 2L));
        givenOverdue(item(1L, 42L, "DEFECT", 2, "P1"));
        givenRemindedToday(0L);

        AttentionViews.ReminderScanResult result = service.scanAllTenants(LocalDate.of(2026, 12, 2));

        assertThat(result.scanned()).isEqualTo(2);
        assertThat(result.reminded()).isEqualTo(2);
        verify(audit, times(2)).record(eq("ATTENTION_REMINDER_SCAN"), eq("ATTENTION"),
                isNull(), anyMap());
        // 定时任务跑完必须把调用方的 scope 还回去（否则会把后续请求钉在最后一个租户上）
        assertThat(TenantContext.require().tenantId()).isEqualTo(TENANT);
    }

    @Test
    @DisplayName("没有租户上下文时扫描在门槛之前就失败（TenantContext.require 的既有语义）")
    void reminderScanRequiresTenantContext() {
        TenantContext.clear();
        // 租户上下文缺失由 AuthFilter 兜底；这里沿用平台既有的 IllegalStateException，而不是再造一个 401。
        assertThatThrownBy(() -> service.reminderScan())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TenantContext is not set");
        verify(query, never()).all(any(), any(), any(Integer.class));
        verify(audit, never()).record(anyString(), anyString(), any(), anyMap());
    }
}
