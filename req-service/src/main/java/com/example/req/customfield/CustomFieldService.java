package com.example.req.customfield;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.tenant.TenantContext;
import com.example.req.sys.SysDb;
import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 自定义字段的全部写路径与生效集解析（契约 §4/§5）。
 *
 * <p>校验单点：<b>所有</b> R1–R6 的判定都在这里或 {@link CustomFieldRules} /
 * {@link CustomFieldFilters} 里发生，控制器只做参数搬运。这样同一份规则对「管理页建字段」、
 * 「需求详情写值」、「部署单提交必填拦截」三处必然一致——契约 S8 要求四个出口同源，
 * 读同源靠 {@link CustomFieldQuery}，写同源靠这里。</p>
 *
 * <p>事务边界：写值、删定义都是 {@code @Transactional}。删定义「先删值再删定义」必须在同一
 * 事务里（契约 §4 要返回 {@code deletedValues}，且本仓库无 FK，跨事务会留下孤儿值）。</p>
 *
 * <p>审计：值变更记录<b>一条</b> {@code CUSTOM_FIELD_VALUE_SET}（契约 §10 明确字段级审计
 * 不在本轮范围，一条摘要即可定位「谁在什么时候改了哪些字段」）。</p>
 */
@Service
public class CustomFieldService {

    /** 值变更审计动作码（契约 §5/§10）。 */
    public static final String AUDIT_VALUE_SET = "CUSTOM_FIELD_VALUE_SET";

    private final CustomFieldDefRepository defs;
    private final CustomFieldValueRepository values;
    private final CustomFieldQuery query;
    private final CustomFieldBizGuard guard;
    private final ObjectMapper mapper;
    private final AuditService auditService;
    private final SysDb db;

    public CustomFieldService(CustomFieldDefRepository defs, CustomFieldValueRepository values,
                              CustomFieldQuery query, CustomFieldBizGuard guard,
                              ObjectMapper mapper, AuditService auditService, SysDb db) {
        this.defs = defs;
        this.values = values;
        this.query = query;
        this.guard = guard;
        this.mapper = mapper;
        this.auditService = auditService;
        this.db = db;
    }

    // ---------------------------------------------------------------- 定义（R1/R2）

    /**
     * 管理页列表（含停用，不合并覆盖）。
     *
     * <p>为什么这里<b>不</b>用 {@link CustomFieldRules#mergeEffective}：管理员要看到并删除被项目级
     * 覆盖掉的租户级那一行；合并后它就不在列表里了。生效集是「读的口径」，管理页是「存的口径」，
     * 两者混用会出现「列表里没有、删不掉」。排序仍按 sortNo，与导出列顺序一致。</p>
     */
    @Transactional(readOnly = true)
    public List<CustomFieldViews.DefView> list(String bizType, String projectKey, Boolean enabled) {
        long tenantId = tenantId();
        Long projectId = resolveProjectKey(tenantId, projectKey);
        // 空 bizType = 不限业务对象（契约 §4 的 `?bizType=` 形态；管理页要能在「全部」里看到
        // 各业务对象的定义）。非空才做白名单校验，非法值仍然 400 INVALID_BIZ_TYPE。
        String type = bizType == null || bizType.isBlank()
                ? null : CustomFieldRules.requireBizType(bizType);
        List<CustomFieldViews.DefView> rows = new ArrayList<>();
        for (CustomFieldViews.DefView def : query.all(tenantId, type)) {
            if (def.scopeProjectId() != null && !def.scopeProjectId().equals(projectId)) {
                continue;
            }
            if (enabled != null && def.enabled() != enabled) {
                continue;
            }
            rows.add(def);
        }
        rows.sort((left, right) -> {
            int bySort = Integer.compare(left.sortNo(), right.sortNo());
            return bySort != 0 ? bySort : Long.compare(left.id(), right.id());
        });
        return rows;
    }

    /** 创建定义（R1）。 */
    @Transactional
    public CustomFieldViews.DefView create(CustomFieldViews.DefCommand cmd) {
        long tenantId = tenantId();
        if (cmd == null) {
            throw CustomFieldErrors.validation("请求体不能为空", Map.of("body", "null"));
        }
        String bizType = CustomFieldRules.requireBizType(cmd.bizType());
        String code = CustomFieldRules.requireCode(cmd.code());
        String name = requireName(cmd.name());
        String valueType = CustomFieldRules.requireValueType(cmd.valueType());
        String optionsJson = CustomFieldRules.canonicalOptions(valueType, cmd.options(), mapper);
        Long scopeProjectId = resolveProjectKey(tenantId, cmd.scopeProjectId());
        if (scopeProjectId == null
                ? defs.existsByTenantIdAndBizTypeAndCodeAndScopeProjectIdIsNull(tenantId, bizType, code)
                : defs.existsByTenantIdAndBizTypeAndCodeAndScopeProjectId(tenantId, bizType, code,
                        scopeProjectId)) {
            throw CustomFieldErrors.duplicateFieldCode(code, bizType, scopeProjectId);
        }
        CustomFieldDefEntity entity = new CustomFieldDefEntity(tenantId, bizType, code, name, valueType);
        entity.setScopeProjectId(scopeProjectId);
        entity.setRequired(Boolean.TRUE.equals(cmd.required()));
        entity.setEnabled(cmd.enabled() == null || cmd.enabled());
        entity.setOptionsJson(optionsJson);
        entity.setDefaultValue(defaultValue(code, valueType, cmd.defaultValue(), optionsJson));
        entity.setSortNo(cmd.sortNo() != null ? cmd.sortNo() : nextSortNo(tenantId, bizType));
        return query.view(defs.save(entity));
    }

    /**
     * 更新定义（R2）。
     *
     * <p>请求体里出现 {@code code}/{@code valueType}/{@code bizType}/{@code scopeProjectId} 且与现值
     * 不同 → 400 {@code IMMUTABLE_FIELD_PROPERTY}。值相同不算修改（前端整表单回传是常态，
     * 把它们判成错误会让「只改个名字」也失败）。</p>
     */
    @Transactional
    public CustomFieldViews.DefView update(long id, CustomFieldViews.DefUpdate cmd) {
        long tenantId = tenantId();
        if (cmd == null) {
            throw CustomFieldErrors.validation("请求体不能为空", Map.of("body", "null"));
        }
        CustomFieldDefEntity entity = defs.findByIdAndTenantId(id, tenantId)
                .orElseThrow(() -> CustomFieldErrors.fieldNotFound(id));
        List<String> changed = new ArrayList<>();
        if (cmd.code() != null && !cmd.code().trim().equals(entity.getCode())) {
            changed.add("code");
        }
        if (cmd.valueType() != null
                && !cmd.valueType().trim().toUpperCase(java.util.Locale.ROOT)
                .equals(entity.getValueType())) {
            changed.add("valueType");
        }
        if (cmd.bizType() != null
                && !cmd.bizType().trim().toUpperCase(java.util.Locale.ROOT)
                .equals(entity.getBizType())) {
            changed.add("bizType");
        }
        Long requestedScope = resolveProjectKey(tenantId(), cmd.scopeProjectId());
        if (requestedScope != null && !requestedScope.equals(entity.getScopeProjectId())) {
            changed.add("scopeProjectId");
        }
        if (!changed.isEmpty()) {
            throw CustomFieldErrors.immutableProperty(changed);
        }
        if (cmd.name() != null) {
            entity.setName(requireName(cmd.name()));
        }
        if (cmd.required() != null) {
            entity.setRequired(cmd.required());
        }
        if (cmd.enabled() != null) {
            entity.setEnabled(cmd.enabled());
        }
        if (cmd.sortNo() != null) {
            entity.setSortNo(cmd.sortNo());
        }
        if (cmd.options() != null) {
            entity.setOptionsJson(CustomFieldRules.canonicalOptions(entity.getValueType(),
                    cmd.options(), mapper));
        }
        if (cmd.defaultValue() != null) {
            entity.setDefaultValue(cmd.defaultValue().isBlank() ? null
                    : defaultValue(entity.getCode(), entity.getValueType(), cmd.defaultValue(),
                    entity.getOptionsJson()));
        }
        return query.view(defs.save(entity));
    }

    /** 删除定义并级联删值（同一事务），返回删掉的值行数。 */
    @Transactional
    public CustomFieldViews.DeleteResult delete(long id) {
        long tenantId = tenantId();
        CustomFieldDefEntity entity = defs.findByIdAndTenantId(id, tenantId)
                .orElseThrow(() -> CustomFieldErrors.fieldNotFound(id));
        long deleted = values.deleteByTenantIdAndFieldId(tenantId, entity.getId());
        defs.delete(entity);
        return new CustomFieldViews.DeleteResult(deleted);
    }

    /**
     * 只读取值，不做可见性校验。
     *
     * <p>给已经通过可见性判定的调用方（需求详情/创建/更新响应，那里的 {@code requireVisible} 已经
     * 跑过一遍）复用；值接口自身仍走 {@link #values(String, Long)}（带 guard），避免把「谁都能读」的
     * 口子开在控制器上。</p>
     */
    @Transactional(readOnly = true)
    public Map<String, Object> valuesOf(long tenantId, String bizType, Long bizId) {
        return query.valuesOf(tenantId, CustomFieldRules.requireBizType(bizType), bizId);
    }

    // ---------------------------------------------------------------- 生效集（R6）

    /** 生效集：项目级同 code 覆盖租户级，按 sortNo 升序（契约 §5 R6）。 */
    @Transactional(readOnly = true)
    public List<CustomFieldViews.DefView> effective(String bizType, String projectKey) {
        long tenantId = tenantId();
        return query.effective(tenantId, CustomFieldRules.requireBizType(bizType),
                resolveProjectKey(tenantId, projectKey));
    }

    // ---------------------------------------------------------------- 值（R3/R4/R5）

    /** 读一个业务对象的全部字段值（{@code {code: value}}）。 */
    @Transactional(readOnly = true)
    public Map<String, Object> values(String bizType, Long bizId) {
        long tenantId = tenantId();
        String type = CustomFieldRules.requireBizType(bizType);
        guard.requireVisible(type, bizId);
        return query.valuesOf(tenantId, type, bizId);
    }

    /**
     * 全量替换写值（契约 §4：请求体里没出现的字段 = 清空）。
     *
     * <p>校验顺序与错误码（契约 §5）：未知 code → 404 {@code FIELD_NOT_FOUND}；字段停用 →
     * 400 {@code FIELD_DISABLED}（停用字段连写都不能写，但历史值照读，见 {@link CustomFieldQuery}）；
     * 类型/选项/用户 → {@code FIELD_TYPE_MISMATCH} / {@code FIELD_OPTION_INVALID} /
     * {@code FIELD_USER_NOT_FOUND}。</p>
     *
     * <p>必填<b>不</b>在这里拦：R3 把 {@code FIELD_REQUIRED} 落在「提交/流转」这个动作上，
     * 写值阶段允许先把必填字段清空（草稿态），提交时由 {@link #requireRequiredFields} 拦住。</p>
     */
    @Transactional
    public Map<String, Object> replaceValues(String bizType, long bizId, Map<String, Object> raw) {
        long tenantId = tenantId();
        String type = CustomFieldRules.requireBizType(bizType);
        guard.requireVisible(type, bizId);
        Long projectId = guard.projectOf(type, bizId);
        List<CustomFieldViews.DefView> effective = query.effective(tenantId, type, projectId);
        Map<String, CustomFieldViews.DefView> byCode = new LinkedHashMap<>();
        for (CustomFieldViews.DefView def : effective) {
            byCode.put(def.code(), def);
        }
        Map<String, CustomFieldViews.DefView> allByCode = query.byCode(tenantId, type);

        Map<String, Object> coerced = new LinkedHashMap<>();
        if (raw != null) {
            for (Map.Entry<String, Object> entry : raw.entrySet()) {
                String code = entry.getKey() == null ? "" : entry.getKey().trim();
                CustomFieldViews.DefView def = byCode.get(code);
                if (def == null) {
                    CustomFieldViews.DefView disabled = allByCode.get(code);
                    if (disabled != null) {
                        throw CustomFieldErrors.fieldDisabled(code);
                    }
                    Map<String, Object> detail = new LinkedHashMap<>();
                    detail.put("fieldCode", code);
                    detail.put("bizType", type);
                    detail.put("where", "values");
                    throw new ApiException(404, CustomFieldErrors.FIELD_NOT_FOUND,
                            "自定义字段未定义：" + code, detail);
                }
                Object value = CustomFieldRules.coerce(code, def.valueType(), def.options(),
                        entry.getValue());
                if (value != null) {
                    coerced.put(code, value);
                }
            }
        }
        requireUsers(coerced, byCode);

        List<CustomFieldValueEntity> existing =
                values.findByTenantIdAndBizTypeAndBizId(tenantId, type, bizId);
        Map<Long, CustomFieldValueEntity> byFieldId = new LinkedHashMap<>();
        for (CustomFieldValueEntity row : existing) {
            byFieldId.put(row.getFieldId(), row);
        }
        Set<String> written = new LinkedHashSet<>();
        Set<String> cleared = new LinkedHashSet<>();
        for (Map.Entry<String, Object> entry : coerced.entrySet()) {
            CustomFieldViews.DefView def = byCode.get(entry.getKey());
            CustomFieldValueEntity row = byFieldId.remove(def.id());
            if (row == null) {
                row = new CustomFieldValueEntity(tenantId, def.id(), type, bizId);
            }
            store(row, def.valueType(), entry.getValue());
            values.save(row);
            written.add(entry.getKey());
        }
        for (CustomFieldValueEntity stale : byFieldId.values()) {
            values.delete(stale);
            cleared.add(stale.getFieldId().toString());
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("bizType", type);
        detail.put("bizId", bizId);
        detail.put("fieldCodes", List.copyOf(written));
        detail.put("clearedValues", byFieldId.size());
        auditService.record(AUDIT_VALUE_SET, type, bizId, detail);
        return query.valuesOf(tenantId, type, bizId);
    }

    /**
     * R3：提交前的必填拦截。空值 → 400 {@code FIELD_REQUIRED}（detail 带 fieldCode）。
     *
     * <p>被 {@code RequirementService.transition}（{@code action=submit}）与
     * {@code DeployOrderService.submit} 调用，是契约里唯一「必填」的落地时机。</p>
     */
    @Transactional(readOnly = true)
    public void requireRequiredFields(String bizType, Long bizId) {
        if (bizId == null || bizId <= 0) {
            return;
        }
        long tenantId = tenantId();
        String type = CustomFieldRules.requireBizType(bizType);
        List<CustomFieldViews.DefView> effective =
                query.effective(tenantId, type, guard.projectOf(type, bizId));
        if (effective.isEmpty()) {
            return;
        }
        Map<String, Object> current = query.valuesOf(tenantId, type, bizId);
        for (CustomFieldViews.DefView def : effective) {
            if (!def.required()) {
                continue;
            }
            if (CustomFieldRules.blankValue(current.get(def.code()))) {
                throw CustomFieldErrors.fieldRequired(def.code(), def.name());
            }
        }
    }

    // ---------------------------------------------------------------- 筛选（§4 cf_*）

    /**
     * 列表/导出的 {@code cf_*} 筛选解析（未知 code → 400 {@code FIELD_NOT_FOUND}）。
     *
     * <p>解析放在服务层而不是控制器：列表与导出是两个控制器方法，任何一个漏解析都会让
     * 「导出用筛选、列表不用」这件事故意发生。</p>
     */
    @Transactional(readOnly = true)
    public List<CustomFieldFilters.Filter> resolveFilters(String bizType, String projectKey,
                                                          Map<String, String> params) {
        if (CustomFieldFilters.raw(params).isEmpty()) {
            return List.of();
        }
        long tenantId = tenantId();
        String type = CustomFieldRules.requireBizType(bizType);
        return CustomFieldFilters.resolve(params,
                query.effective(tenantId, type, resolveProjectKey(tenantId, projectKey)), type);
    }

    // ---------------------------------------------------------------- 内部

    private static long tenantId() {
        return TenantContext.require().tenantId();
    }

    private static String requireName(String name) {
        String value = name == null ? "" : name.trim();
        if (value.isEmpty()) {
            throw CustomFieldErrors.validation("字段名称不能为空", Map.of("field", "name"));
        }
        if (value.length() > 64) {
            throw CustomFieldErrors.validation("字段名称不能超过 64 字",
                    Map.of("field", "name", "length", value.length()));
        }
        return value;
    }

    /** 默认值也走一遍类型校验：默认值不合法比「字段类型不合法」更难在运行时发现。 */
    private String defaultValue(String code, String valueType, String raw, String optionsJson) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Object coerced = CustomFieldRules.coerce(code, valueType,
                CustomFieldRules.parseOptions(optionsJson, mapper), raw);
        if (coerced == null) {
            return null;
        }
        if (coerced instanceof Collection<?> collection) {
            return String.join(",", collection.stream().map(String::valueOf).toList());
        }
        return String.valueOf(coerced);
    }

    /**
     * 把「项目键」解析成 {@code project.id}：数字按 id 收，其余按项目<b>编码</b>查。
     *
     * <p>两种写法都收的理由见 {@link CustomFieldViews.DefCommand}：门禁与前端手里多是编码
     * （{@code PRJ-VEN-A}），而库里 {@code scope_project_id} 必须是 id；把解析收在一个方法里，
     * list/effective/筛选/create 四处才不会各查一遍、各报一种错。两种写法都必须命中本租户的
     * 一行，否则 400：作用域项目不存在时字段永远进不了任何生效集，属于「写了但不生效」，
     * 比报错更难查。</p>
     */
    public Long resolveProjectKey(String projectKey) {
        return resolveProjectKey(tenantId(), projectKey);
    }

    private Long resolveProjectKey(long tenantId, String projectKey) {
        if (projectKey == null || projectKey.isBlank()) {
            return null;
        }
        String key = projectKey.trim();
        Long projectId = null;
        try {
            projectId = Long.parseLong(key);
        } catch (NumberFormatException ex) {
            projectId = null;
        }
        if (projectId != null) {
            if (projectId <= 0) {
                throw CustomFieldErrors.validation("projectId 必须是正整数或项目编码",
                        Map.of("projectId", key));
            }
            long exists = db.count("SELECT COUNT(*) FROM project WHERE tenant_id = ? AND id = ?",
                    tenantId, projectId);
            if (exists == 0) {
                throw CustomFieldErrors.validation("作用域项目不存在",
                        Map.of("scopeProjectId", projectId));
            }
            return projectId;
        }
        Optional<Object[]> row = db.row("SELECT id FROM project WHERE tenant_id = ? AND code = ?",
                tenantId, key);
        if (row.isEmpty()) {
            throw CustomFieldErrors.validation("作用域项目不存在",
                    Map.of("scopeProjectId", key));
        }
        return SysDb.asLong(row.get()[0]);
    }

    private int nextSortNo(long tenantId, String bizType) {
        int max = 0;
        for (CustomFieldDefEntity entity : defs.findByTenantIdAndBizTypeOrderBySortNoAscIdAsc(
                tenantId, bizType)) {
            if (entity.getSortNo() != null && entity.getSortNo() > max) {
                max = entity.getSortNo();
            }
        }
        return max + CustomFieldRules.SORT_STEP;
    }

    /** USER 类型的值必须是本租户存在的用户（一次 IN 查询，不逐值回查）。 */
    private void requireUsers(Map<String, Object> coerced,
                              Map<String, CustomFieldViews.DefView> byCode) {
        List<Long> userIds = new ArrayList<>();
        for (Map.Entry<String, Object> entry : coerced.entrySet()) {
            CustomFieldViews.DefView def = byCode.get(entry.getKey());
            if (def != null && "USER".equals(def.valueType()) && entry.getValue() instanceof Long id) {
                userIds.add(id);
            }
        }
        if (userIds.isEmpty()) {
            return;
        }
        long tenantId = tenantId();
        Set<Long> existing = new LinkedHashSet<>();
        StringBuilder sql = new StringBuilder("SELECT id FROM sys_user WHERE tenant_id = ? AND id IN (");
        for (int i = 0; i < userIds.size(); i++) {
            sql.append(i == 0 ? "?" : ",?");
        }
        sql.append(')');
        Object[] params = new Object[userIds.size() + 1];
        params[0] = tenantId;
        for (int i = 0; i < userIds.size(); i++) {
            params[i + 1] = userIds.get(i);
        }
        for (Object row : db.scalars(sql.toString(), params)) {
            existing.add(SysDb.asLong(row));
        }
        for (Map.Entry<String, Object> entry : coerced.entrySet()) {
            CustomFieldViews.DefView def = byCode.get(entry.getKey());
            if (def != null && "USER".equals(def.valueType())
                    && entry.getValue() instanceof Long id && !existing.contains(id)) {
                throw CustomFieldErrors.fieldUserNotFound(def.code(), id);
            }
        }
    }

    /** 值落到对应列（契约 §3.2 的四列设计）。 */
    private void store(CustomFieldValueEntity row, String valueType, Object value) {
        row.clearValue();
        switch (valueType) {
            case "NUMBER" -> row.setValueNumber((BigDecimal) value);
            case "DATE" -> row.setValueDate((LocalDate) value);
            case "MULTI_SELECT" -> row.setValueJson(CustomFieldRules.toJsonArray(
                    castStrings(value), mapper));
            case "USER" -> row.setValueText(String.valueOf(value));
            default -> row.setValueText(String.valueOf(value));
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> castStrings(Object value) {
        return value instanceof List<?> list
                ? list.stream().map(String::valueOf).toList()
                : List.of(String.valueOf(value));
    }

    /** 供测试与调用方判断「这个对象有没有生效字段」，避免为了一个空判断再查两次。 */
    @Transactional(readOnly = true)
    public boolean hasEffective(String bizType, String projectKey) {
        return !effective(bizType, projectKey).isEmpty();
    }

    /** 按 id 取定义视图（删除/更新的响应由调用方自己拿，这里给只读入口）。 */
    @Transactional(readOnly = true)
    public Optional<CustomFieldViews.DefView> find(long id) {
        return defs.findByIdAndTenantId(id, tenantId()).map(query::view);
    }
}
