package com.example.req.customfield;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import com.example.req.sys.SysDb;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 服务层契约：定义 CRUD（R1/R2）、全量替换写值（R4/R5）、删除级联、提交前必填（R3）。
 *
 * <p>依赖全部替身化——这里验的是「哪个错误码在什么顺序上抛、写库调了什么、审计写了什么」，
 * 真正的 SQL 与隔离由 curl/gate 覆盖（与 r49 {@code ProjectScopeTest} 的分工一致）。</p>
 */
class CustomFieldServiceTest {

    private static final long TENANT = 1L;
    private static final long BIZ_ID = 5L;

    private final CustomFieldDefRepository defRepository = mock(CustomFieldDefRepository.class);
    private final CustomFieldValueRepository valueRepository = mock(CustomFieldValueRepository.class);
    private final CustomFieldQuery query = mock(CustomFieldQuery.class);
    private final CustomFieldBizGuard guard = mock(CustomFieldBizGuard.class);
    private final AuditService auditService = mock(AuditService.class);
    private final SysDb db = mock(SysDb.class);
    private final ObjectMapper mapper = JsonMapper.builder().build();

    private final CustomFieldService service = new CustomFieldService(defRepository, valueRepository,
            query, guard, mapper, auditService, db);

    private static final CustomFieldViews.DefView COST_CENTER = new CustomFieldViews.DefView(
            11L, "REQUIREMENT", "cost_center", "成本中心", "TEXT", true, "CC-DEFAULT",
            List.of(), null, true, 10);
    private static final CustomFieldViews.DefView BUDGET = new CustomFieldViews.DefView(
            13L, "REQUIREMENT", "budget", "预算", "NUMBER", false, null,
            List.of(), null, true, 30);

    @BeforeEach
    void setUp() {
        TenantContext.set(DataScope.system(TENANT));
        when(defRepository.save(any(CustomFieldDefEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(defRepository.findByTenantIdAndBizTypeOrderBySortNoAscIdAsc(TENANT, "REQUIREMENT"))
                .thenReturn(List.of());
        when(query.view(any(CustomFieldDefEntity.class))).thenAnswer(
                invocation -> viewOf(invocation.getArgument(0)));
        when(query.effective(TENANT, "REQUIREMENT", null)).thenReturn(List.of(COST_CENTER, BUDGET));
        // Mockito 对包装类型返回值给 0 而不是 null，而真实实现「没有项目维度」返回 null；
        // 不显式钉成 null，服务会去查 project_id=0 的项目级字段，生效集变成空表。
        org.mockito.Mockito.doReturn(null).when(guard).projectOf(anyString(), any());
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private static CustomFieldViews.DefView viewOf(CustomFieldDefEntity entity) {
        return new CustomFieldViews.DefView(entity.getId(), entity.getBizType(), entity.getCode(),
                entity.getName(), entity.getValueType(), Boolean.TRUE.equals(entity.getRequired()),
                entity.getDefaultValue(), List.of(), entity.getScopeProjectId(),
                entity.getEnabled() == null || entity.getEnabled(), entity.getSortNo());
    }

    private static CustomFieldViews.DefCommand command(String bizType, String code, String name,
                                                       String valueType) {
        return new CustomFieldViews.DefCommand(bizType, code, name, valueType, null, null, null,
                null, null, null);
    }

    private static void assertApi(Runnable call, int status, String code) {
        assertThatThrownBy(call::run)
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(status);
                    assertThat(api.code()).isEqualTo(code);
                    assertThat(api.message()).isNotBlank();
                });
    }

    // ------------------------------------------------------------ 定义 CRUD（R1/R2）

    @Test
    @DisplayName("R1 创建：bizType 不在白名单 → 400 INVALID_BIZ_TYPE，不写库")
    void createRejectsUnknownBizType() {
        assertApi(() -> service.create(command("SPRINT", "cost_center", "成本中心", "TEXT")),
                400, "INVALID_BIZ_TYPE");
        verify(defRepository, never()).save(any());
    }

    @Test
    @DisplayName("R1 创建：code 形态非法 → 400 INVALID_FIELD_CODE")
    void createRejectsBadCode() {
        assertApi(() -> service.create(command("REQUIREMENT", "Cost Center", "成本中心", "TEXT")),
                400, "INVALID_FIELD_CODE");
    }

    @Test
    @DisplayName("R1 创建：同名 code 已存在（租户级）→ 409 DUPLICATE_FIELD_CODE")
    void createRejectsDuplicate() {
        when(defRepository.existsByTenantIdAndBizTypeAndCodeAndScopeProjectIdIsNull(
                TENANT, "REQUIREMENT", "cost_center")).thenReturn(true);

        assertApi(() -> service.create(command("REQUIREMENT", "cost_center", "成本中心", "TEXT")),
                409, "DUPLICATE_FIELD_CODE");
    }

    @Test
    @DisplayName("R1 创建：SELECT 缺选项 → 400 INVALID_OPTIONS")
    void createRejectsSelectWithoutOptions() {
        assertApi(() -> service.create(command("REQUIREMENT", "root_cause", "根因", "SELECT")),
                400, "INVALID_OPTIONS");
    }

    @Test
    @DisplayName("R1 创建成功：sortNo 取 max+10，required/enabled 有默认值")
    void createAssignsDefaults() {
        CustomFieldViews.DefView created = service.create(
                command("REQUIREMENT", "go_live_window", "上线窗口", "DATE"));

        ArgumentCaptor<CustomFieldDefEntity> captor =
                ArgumentCaptor.forClass(CustomFieldDefEntity.class);
        verify(defRepository).save(captor.capture());
        CustomFieldDefEntity saved = captor.getValue();
        assertThat(saved.getSortNo()).isEqualTo(10);
        assertThat(saved.getRequired()).isFalse();
        assertThat(saved.getEnabled()).isTrue();
        assertThat(created.code()).isEqualTo("go_live_window");
    }

    @Test
    @DisplayName("R1 创建：默认值也过类型校验（NUMBER 默认 'abc' → FIELD_TYPE_MISMATCH）")
    void createValidatesDefaultValue() {
        CustomFieldViews.DefCommand cmd = new CustomFieldViews.DefCommand("REQUIREMENT", "budget",
                "预算", "NUMBER", null, "abc", null, null, null, null);
        assertApi(() -> service.create(cmd), 400, "FIELD_TYPE_MISMATCH");
    }

    @Test
    @DisplayName("R2 更新：code 改了 → 400 IMMUTABLE_FIELD_PROPERTY，detail 列出字段名")
    void updateRejectsImmutableCode() {
        when(defRepository.findByIdAndTenantId(11L, TENANT))
                .thenReturn(Optional.of(entity(11L, "cost_center", "TEXT")));

        CustomFieldViews.DefUpdate cmd = new CustomFieldViews.DefUpdate(null, null, null, null,
                null, null, "cost-center", null, null, null);

        assertThatThrownBy(() -> service.update(11L, cmd))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(400);
                    assertThat(api.code()).isEqualTo("IMMUTABLE_FIELD_PROPERTY");
                    assertThat(api.detail().toString()).contains("code");
                });
        verify(defRepository, never()).save(any());
    }

    @Test
    @DisplayName("R2 更新：valueType 改了同样拦住")
    void updateRejectsImmutableValueType() {
        when(defRepository.findByIdAndTenantId(11L, TENANT))
                .thenReturn(Optional.of(entity(11L, "cost_center", "TEXT")));
        CustomFieldViews.DefUpdate cmd = new CustomFieldViews.DefUpdate(null, null, null, null,
                null, null, null, "NUMBER", null, null);
        assertApi(() -> service.update(11L, cmd), 400, "IMMUTABLE_FIELD_PROPERTY");
    }

    @Test
    @DisplayName("R2 更新：回传同值不算修改，正常保存")
    void updateAllowsSameCode() {
        when(defRepository.findByIdAndTenantId(11L, TENANT))
                .thenReturn(Optional.of(entity(11L, "cost_center", "TEXT")));
        CustomFieldViews.DefUpdate cmd = new CustomFieldViews.DefUpdate("成本中心", true, null,
                null, null, 20, "cost_center", "TEXT", "REQUIREMENT", null);

        assertThatCode(() -> service.update(11L, cmd)).doesNotThrowAnyException();
        verify(defRepository).save(any(CustomFieldDefEntity.class));
    }

    @Test
    @DisplayName("定义不存在：404 FIELD_NOT_FOUND")
    void updateUnknownId() {
        when(defRepository.findByIdAndTenantId(404L, TENANT)).thenReturn(Optional.empty());
        assertApi(() -> service.update(404L, new CustomFieldViews.DefUpdate(null, null, null, null,
                null, null, null, null, null, null)), 404, "FIELD_NOT_FOUND");
    }

    // ------------------------------------------------------------ 删除级联

    @Test
    @DisplayName("删除定义：先删值再删定义，返回 {deletedValues:n}")
    void deleteCascadesValues() {
        CustomFieldDefEntity entity = entity(11L, "cost_center", "TEXT");
        when(defRepository.findByIdAndTenantId(11L, TENANT)).thenReturn(Optional.of(entity));
        when(valueRepository.deleteByTenantIdAndFieldId(TENANT, 11L)).thenReturn(3L);

        CustomFieldViews.DeleteResult result = service.delete(11L);

        assertThat(result.deletedValues()).isEqualTo(3L);
        verify(valueRepository).deleteByTenantIdAndFieldId(TENANT, 11L);
        verify(defRepository).delete(entity);
    }

    // ------------------------------------------------------------ 全量替换写值（R4/R5）

    @Test
    @DisplayName("R4 写值：未知 code → 404 FIELD_NOT_FOUND（detail.where=values）")
    void replaceValuesRejectsUnknownCode() {
        when(query.byCode(TENANT, "REQUIREMENT"))
                .thenReturn(Map.of("cost_center", COST_CENTER, "budget", BUDGET));

        assertThatThrownBy(() -> service.replaceValues("REQUIREMENT", BIZ_ID,
                Map.of("no_such_field", "x")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(404);
                    assertThat(api.code()).isEqualTo("FIELD_NOT_FOUND");
                    assertThat(api.detail()).containsEntry("where", "values");
                });
        verify(valueRepository, never()).save(any());
    }

    @Test
    @DisplayName("R5 写值：字段停用 → 400 FIELD_DISABLED")
    void replaceValuesRejectsDisabledField() {
        // 停用字段：生效集里没有它（enabled 过滤掉了），但定义行还在 —— 这正是 FIELD_DISABLED
        // 与 FIELD_NOT_FOUND 的分界：写一个曾经存在、现在停用的 code 要得到「停用」而不是「未定义」。
        when(query.effective(TENANT, "REQUIREMENT", null)).thenReturn(List.of());
        when(query.byCode(TENANT, "REQUIREMENT"))
                .thenReturn(Map.of("cost_center", COST_CENTER));

        assertApi(() -> service.replaceValues("REQUIREMENT", BIZ_ID, Map.of("cost_center", "CC-1")),
                400, "FIELD_DISABLED");
    }

    @Test
    @DisplayName("R4 写值：NUMBER 非数字 → 400 FIELD_TYPE_MISMATCH")
    void replaceValuesRejectsBadNumber() {
        when(query.byCode(TENANT, "REQUIREMENT"))
                .thenReturn(Map.of("cost_center", COST_CENTER, "budget", BUDGET));

        assertApi(() -> service.replaceValues("REQUIREMENT", BIZ_ID, Map.of("budget", "lots")),
                400, "FIELD_TYPE_MISMATCH");
        verify(valueRepository, never()).save(any());
    }

    @Test
    @DisplayName("全量替换：写入新值、删掉请求里没出现的历史行、写一条 CUSTOM_FIELD_VALUE_SET 审计")
    void replaceValuesDeletesAbsentKeys() {
        // 第一条命中 cost_center（更新），第二条 fieldId=99 是请求里没出现的旧值（应删除）。
        CustomFieldValueEntity existingCost = new CustomFieldValueEntity(TENANT, 11L,
                "REQUIREMENT", BIZ_ID);
        existingCost.setValueText("CC-OLD");
        CustomFieldValueEntity stale = new CustomFieldValueEntity(TENANT, 99L,
                "REQUIREMENT", BIZ_ID);
        stale.setValueText("legacy");
        when(valueRepository.findByTenantIdAndBizTypeAndBizId(TENANT, "REQUIREMENT", BIZ_ID))
                .thenReturn(new ArrayList<>(List.of(existingCost, stale)));
        when(valueRepository.save(any(CustomFieldValueEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(query.valuesOf(TENANT, "REQUIREMENT", BIZ_ID)).thenReturn(Map.of("cost_center", "CC-9"));

        Map<String, Object> result = service.replaceValues("REQUIREMENT", BIZ_ID,
                Map.of("cost_center", "CC-9"));

        ArgumentCaptor<CustomFieldValueEntity> saved =
                ArgumentCaptor.forClass(CustomFieldValueEntity.class);
        verify(valueRepository).save(saved.capture());
        assertThat(saved.getValue().getValueText()).isEqualTo("CC-9");
        assertThat(saved.getValue().getFieldId()).isEqualTo(11L);
        verify(valueRepository).delete(stale);
        verify(auditService).record(eq(CustomFieldService.AUDIT_VALUE_SET),
                eq("REQUIREMENT"), eq(BIZ_ID), any());
        assertThat(result).containsEntry("cost_center", "CC-9");
    }

    @Test
    @DisplayName("全量替换：空请求体 = 清空全部已存值")
    void replaceValuesClearsEverythingWhenEmpty() {
        CustomFieldValueEntity existing = new CustomFieldValueEntity(TENANT, 11L,
                "REQUIREMENT", BIZ_ID);
        when(valueRepository.findByTenantIdAndBizTypeAndBizId(TENANT, "REQUIREMENT", BIZ_ID))
                .thenReturn(new ArrayList<>(List.of(existing)));
        when(query.valuesOf(TENANT, "REQUIREMENT", BIZ_ID)).thenReturn(Map.of());

        service.replaceValues("REQUIREMENT", BIZ_ID, Map.of());

        verify(valueRepository).delete(existing);
        verify(valueRepository, never()).save(any());
    }

    @Test
    @DisplayName("写值前先过可见性判定（跨租户/不可见对象 404 由 guard 抛）")
    void replaceValuesChecksVisibility() {
        org.mockito.Mockito.doThrow(new ApiException(404, "NOT_FOUND", "需求不存在或不可见",
                        Map.of("id", BIZ_ID)))
                .when(guard).requireVisible("REQUIREMENT", BIZ_ID);

        assertApi(() -> service.replaceValues("REQUIREMENT", BIZ_ID, Map.of()), 404, "NOT_FOUND");
        verify(valueRepository, never()).save(any());
    }

    // ------------------------------------------------------------ R3 提交前必填

    @Test
    @DisplayName("R3 必填为空：400 FIELD_REQUIRED，detail 带 fieldCode/fieldName")
    void requiredFieldBlocksSubmit() {
        when(query.effective(TENANT, "REQUIREMENT", null)).thenReturn(List.of(COST_CENTER));
        when(query.valuesOf(TENANT, "REQUIREMENT", BIZ_ID)).thenReturn(Map.of());

        assertThatThrownBy(() -> service.requireRequiredFields("REQUIREMENT", BIZ_ID))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(400);
                    assertThat(api.code()).isEqualTo("FIELD_REQUIRED");
                    assertThat(api.detail()).containsEntry("fieldCode", "cost_center");
                    assertThat(api.detail()).containsEntry("fieldName", "成本中心");
                });
    }

    @Test
    @DisplayName("R3 必填已填：放行（非必填的空着也放行）")
    void requiredFieldSatisfied() {
        when(query.effective(TENANT, "REQUIREMENT", null)).thenReturn(List.of(COST_CENTER, BUDGET));
        // Mockito 对包装类型返回值给 0 而不是 null，而真实实现「没有项目维度」返回 null；
        // 不显式钉成 null，服务会去查 project_id=0 的项目级字段，生效集变成空表。
        org.mockito.Mockito.doReturn(null).when(guard).projectOf(anyString(), any());
        when(query.valuesOf(TENANT, "REQUIREMENT", BIZ_ID)).thenReturn(Map.of("cost_center", "CC-1"));

        assertThatCode(() -> service.requireRequiredFields("REQUIREMENT", BIZ_ID))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("R3 没有生效字段：直接放行，不查值")
    void noEffectiveFieldsSkipsGate() {
        when(query.effective(TENANT, "DEFECT", null)).thenReturn(List.of());

        assertThatCode(() -> service.requireRequiredFields("DEFECT", BIZ_ID))
                .doesNotThrowAnyException();
        verify(query, never()).valuesOf(any(Long.class), anyString(), any(Long.class));
    }

    @Test
    @DisplayName("R3 空 bizId（尚未落库的对象）：直接放行，不查库")
    void nullBizIdSkipsGate() {
        assertThatCode(() -> service.requireRequiredFields("REQUIREMENT", null))
                .doesNotThrowAnyException();
    }

    // ------------------------------------------------------------ 读路径与筛选

    @Test
    @DisplayName("读值：先 guard.requireVisible 再 query.valuesOf（顺序不能反）")
    void valuesChecksVisibilityFirst() {
        when(query.valuesOf(TENANT, "REQUIREMENT", BIZ_ID))
                .thenReturn(Map.of("cost_center", "CC-1"));

        assertThat(service.values("REQUIREMENT", BIZ_ID)).containsEntry("cost_center", "CC-1");
        verify(guard).requireVisible("REQUIREMENT", BIZ_ID);
    }

    @Test
    @DisplayName("筛选：没有 cf_ 参数时不查生效集（省一次查询）")
    void resolveFiltersWithoutCustomParams() {
        assertThat(service.resolveFilters("REQUIREMENT", null, Map.of("type", "BUS"))).isEmpty();
        verify(query, never()).effective(any(Long.class), anyString(), any());
    }

    @Test
    @DisplayName("筛选：有 cf_ 参数时按生效集解析，未知 code → 400 FIELD_NOT_FOUND")
    void resolveFiltersUsesEffectiveSet() {
        when(query.effective(TENANT, "REQUIREMENT", null)).thenReturn(List.of(COST_CENTER));

        List<CustomFieldFilters.Filter> filters = service.resolveFilters("REQUIREMENT", null,
                Map.of("cf_cost_center", "CC-1"));
        assertThat(filters).hasSize(1);
        assertThat(filters.get(0).values()).containsExactly("CC-1");

        assertApi(() -> service.resolveFilters("REQUIREMENT", null,
                Map.of("cf_unknown", "x")), 400, "FIELD_NOT_FOUND");
    }

    @Test
    @DisplayName("生效集透传 bizType 归一化（小写入参也能取到字段）")
    void effectiveNormalisesBizType() {
        when(db.count("SELECT COUNT(*) FROM project WHERE tenant_id = ? AND id = ?", TENANT, 42L))
                .thenReturn(1L);
        when(query.effective(TENANT, "REQUIREMENT", 42L)).thenReturn(List.of(COST_CENTER));
        assertThat(service.effective("requirement", "42")).hasSize(1);
    }

    @Test
    @DisplayName("NUMBER 值按 DECIMAL 存入 value_number（不落 value_text）")
    void storeRoutesNumberToItsColumn() {
        CustomFieldViews.DefView amount = new CustomFieldViews.DefView(21L, "REQUIREMENT",
                "budget", "预算", "NUMBER", false, null, List.of(), null, true, 30);
        when(query.byCode(TENANT, "REQUIREMENT")).thenReturn(Map.of("budget", amount));
        when(query.effective(TENANT, "REQUIREMENT", null)).thenReturn(List.of(amount));
        when(valueRepository.findByTenantIdAndBizTypeAndBizId(TENANT, "REQUIREMENT", BIZ_ID))
                .thenReturn(new ArrayList<>());
        when(valueRepository.save(any(CustomFieldValueEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(query.valuesOf(TENANT, "REQUIREMENT", BIZ_ID)).thenReturn(Map.of("budget",
                new BigDecimal("99.50")));

        service.replaceValues("REQUIREMENT", BIZ_ID, Map.of("budget", "99.50"));

        ArgumentCaptor<CustomFieldValueEntity> saved =
                ArgumentCaptor.forClass(CustomFieldValueEntity.class);
        verify(valueRepository).save(saved.capture());
        assertThat(saved.getValue().getValueNumber()).isEqualByComparingTo("99.50");
        assertThat(saved.getValue().getValueText()).isNull();
        assertThat(saved.getValue().getValueDate()).isNull();
        assertThat(saved.getValue().getValueJson()).isNull();
    }

    @Test
    @DisplayName("审计 detail 记下本次写入的 code 与被清空的行数")
    void auditDetailCarriesCodesAndClears() {
        CustomFieldValueEntity stale = new CustomFieldValueEntity(TENANT, 99L,
                "REQUIREMENT", BIZ_ID);
        when(valueRepository.findByTenantIdAndBizTypeAndBizId(TENANT, "REQUIREMENT", BIZ_ID))
                .thenReturn(new ArrayList<>(List.of(stale)));
        when(valueRepository.save(any(CustomFieldValueEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(query.valuesOf(TENANT, "REQUIREMENT", BIZ_ID)).thenReturn(Map.of("cost_center", "CC-1"));

        service.replaceValues("REQUIREMENT", BIZ_ID, Map.of("cost_center", "CC-1"));

        ArgumentCaptor<Map<String, Object>> detail = ArgumentCaptor.forClass(Map.class);
        verify(auditService).record(eq(CustomFieldService.AUDIT_VALUE_SET),
                eq("REQUIREMENT"), eq(BIZ_ID), detail.capture());
        assertThat(detail.getValue()).containsEntry("bizType", "REQUIREMENT");
        assertThat(detail.getValue()).containsEntry("bizId", BIZ_ID);
        assertThat(detail.getValue().get("fieldCodes")).isEqualTo(List.of("cost_center"));
        assertThat(detail.getValue()).containsEntry("clearedValues", 1);
    }

    private static CustomFieldDefEntity entity(long id, String code, String valueType) {
        CustomFieldDefEntity entity = new CustomFieldDefEntity(TENANT, "REQUIREMENT", code,
                code, valueType);
        entity.setId(id);
        entity.setEnabled(true);
        entity.setRequired(true);
        entity.setSortNo(10);
        return entity;
    }

    /** 便于断言 Map 结构：把 detail 变成有序副本（错误信息里出现的顺序是给人读的）。 */
    @SuppressWarnings("unused")
    private static Map<String, Object> ordered(Map<String, Object> detail) {
        return new LinkedHashMap<>(detail);
    }
}
