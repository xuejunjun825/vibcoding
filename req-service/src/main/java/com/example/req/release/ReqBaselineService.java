package com.example.req.release;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.scope.ScopedJdbc;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import com.example.req.requirement.RequirementErrors;
import com.example.req.requirement.Rows;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 需求基线：锁定那一刻冻结成员与关键字段，之后所有差异都以快照为准（契约 §3–§5）。
 *
 * <p>三条实现约束：</p>
 * <ol>
 *   <li><b>冻结与锁定同一个事务</b>：{@link ReleaseService#lock} 调 {@link #freezeOnLock}；重复
 *       lock 命中已有 ACTIVE 直接返回，不新增行（S1-2）。</li>
 *   <li><b>快照是租户真相，不按调用者视野裁剪</b>：写路径用 {@link EntityManager} 原生 SQL 读
 *       全量成员（域收敛的 PMO 锁定时若只冻结自己域内的需求，基线就少了一半）；读路径才走
 *       {@link ScopedJdbc}，厂商因此只看到自己承接的成员（S6）。</li>
 *   <li><b>hash 先算后写</b>：{@code content_hash} / {@code member_count} / {@code total_estimate_days}
 *       都从同一份 items 推导，写入后不再有更新路径。</li>
 * </ol>
 */
@Service
public class ReqBaselineService {

    /** 审计 bizType：基线自己的实体名，方便按 bizId=baselineId 反查。 */
    public static final String BIZ_TYPE = "REQ_BASELINE";
    public static final String AUDIT_FREEZE = "RELEASE_BASELINE_FREEZE";
    public static final String AUDIT_REFREEZE = "RELEASE_BASELINE_REFREEZE";

    /** 可重拍的版本状态：锁定与发布之后都不能再改成员，因此都可以重拍。 */
    private static final Set<String> REFREEZABLE = Set.of(
            ReleaseService.STATUS_LOCKED, ReleaseService.STATUS_PUBLISHED);

    /** 差异逐字段比较的字段顺序（与 §5 规范序列化的字段顺序一致；名字用 API 侧 camelCase）。 */
    private static final List<String> DIFF_FIELDS = List.of(
            "code", "type", "status", "parentId", "priority", "domainId",
            "ownerUserId", "assigneeVendorId", "estimateDays", "actualDays", "title");

    private final ReqBaselineRepository baselines;
    private final ReqBaselineItemRepository items;
    private final ReleaseRepository releases;
    private final ScopedJdbc jdbc;
    private final EntityManager entityManager;
    private final AuditService auditService;
    /**
     * 先取后用：{@link ReleaseService} 依赖本类做 lock 挂钩，直接注入会成环；
     * 而可见性判定只此一处（{@code ReleaseService.requireVisible}），不允许在这里再写一遍域/厂商谓词。
     */
    private final ObjectProvider<ReleaseService> releaseService;

    public ReqBaselineService(ReqBaselineRepository baselines,
                              ReqBaselineItemRepository items,
                              ReleaseRepository releases,
                              ScopedJdbc jdbc,
                              EntityManager entityManager,
                              AuditService auditService,
                              ObjectProvider<ReleaseService> releaseService) {
        this.baselines = baselines;
        this.items = items;
        this.releases = releases;
        this.jdbc = jdbc;
        this.entityManager = entityManager;
        this.auditService = auditService;
        this.releaseService = releaseService;
    }

    // ------------------------------------------------------------------- write

    /**
     * 锁定同事务冻结（S1-1）。已有 ACTIVE 时原样返回——重复 lock 幂等，不新增行、也不再审计。
     *
     * @param release 已通过可见性校验并刚被置为 LOCKED 的版本行
     * @param scope   锁定人
     */
    @Transactional
    public ReqBaselineViews.Summary freezeOnLock(ReleaseEntity release, DataScope scope) {
        return baselines.findFirstByTenantIdAndReleaseIdAndStatusOrderByIdAsc(
                        release.getTenantId(), release.getId(), ReqBaselineEntity.STATUS_ACTIVE)
                .map(this::toSummary)
                .orElseGet(() -> create(release, scope, null, AUDIT_FREEZE));
    }

    /**
     * 重拍（S2）：旧 ACTIVE → SUPERSEDED，同事务插入新基线；reason 必填。
     *
     * <p>发布之后也允许重拍：门禁要求的「锁定后变更」在 PUBLISHED 上同样会发生，重拍是补证据，
     * 不是改历史——旧基线仍然可读，只是不再是 ACTIVE。</p>
     */
    @Transactional
    public ReqBaselineViews.Summary refreeze(long releaseId, String reason) {
        DataScope scope = TenantContext.require();
        ReleaseEntity release = releaseService.getObject().requireVisible(releaseId);
        if (!REFREEZABLE.contains(release.getStatus())) {
            throw new ApiException(409, "RELEASE_NOT_LOCKED",
                    "版本未锁定，不能重拍基线", Map.of("releaseId", releaseId, "status", release.getStatus()));
        }
        String note = reason == null ? null : reason.trim();
        if (note == null || note.isEmpty()) {
            throw RequirementErrors.validation("reason 必填", Map.of("field", "reason"));
        }
        return create(release, scope, note, AUDIT_REFREEZE);
    }

    private ReqBaselineViews.Summary create(ReleaseEntity release, DataScope scope,
                                            String note, String auditAction) {
        List<ReqBaselineViews.Item> snapshot = snapshotOf(release);
        LocalDateTime frozenAt = LocalDateTime.now();
        String code = nextCode(release);
        ReqBaselineEntity entity = new ReqBaselineEntity();
        entity.setTenantId(release.getTenantId());
        entity.setReleaseId(release.getId());
        entity.setCode(code);
        entity.setStatus(ReqBaselineEntity.STATUS_ACTIVE);
        entity.setFrozenAt(frozenAt);
        entity.setMemberCount(snapshot.size());
        entity.setTotalEstimateDays(totalDays(snapshot));
        entity.setContentHash(ReqBaselineHasher.hash(snapshot));
        entity.setNote(note);
        entity.setCreatedBy(scope.userId());
        entity.setCreatedAt(frozenAt);

        // 同一版本 ACTIVE ≤ 1（S2-1）：先降级旧行，再插新行，同一事务内完成。
        baselines.findFirstByTenantIdAndReleaseIdAndStatusOrderByIdAsc(
                        release.getTenantId(), release.getId(), ReqBaselineEntity.STATUS_ACTIVE)
                .ifPresent(previous -> {
                    previous.setStatus(ReqBaselineEntity.STATUS_SUPERSEDED);
                    baselines.save(previous);
                });

        ReqBaselineEntity saved = baselines.save(entity);
        List<ReqBaselineItemEntity> rows = new ArrayList<>(snapshot.size());
        for (ReqBaselineViews.Item item : snapshot) {
            rows.add(toEntity(saved.getId(), item));
        }
        items.saveAll(rows);
        // 让 content_hash 落地后再审计：审计里写的就是库里那一个值。
        baselines.flush();

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("releaseId", release.getId());
        detail.put("code", code);
        detail.put("memberCount", snapshot.size());
        detail.put("totalEstimateDays", entity.getTotalEstimateDays());
        detail.put("contentHash", entity.getContentHash());
        if (note != null) {
            detail.put("reason", note);
        }
        auditService.record(auditAction, BIZ_TYPE, saved.getId(), detail);
        return toSummary(saved);
    }

    /**
     * 冻结时刻的全量成员：按 tenant + release 直读两张表，不挂 {@code /*scope:*}{@code /}。
     *
     * <p>这里刻意不走 {@link ScopedJdbc}：基线是「这个版本到底有什么」的租户级证据，
     * 按调用者视野裁剪会让域收敛的 PMO 冻结出一份残缺快照。</p>
     */
    private List<ReqBaselineViews.Item> snapshotOf(ReleaseEntity release) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT r.id, r.code, r.type, r.status, r.parent_id, r.priority, r.domain_id,
                               r.owner_user_id, r.assignee_vendor_id, r.estimate_days, r.actual_days, r.title
                        FROM release_requirement rr
                        JOIN requirement r ON r.id = rr.requirement_id AND r.tenant_id = rr.tenant_id
                        WHERE rr.tenant_id = :tenantId AND rr.release_id = :releaseId
                        ORDER BY r.id
                        """)
                .setParameter("tenantId", release.getTenantId())
                .setParameter("releaseId", release.getId())
                .getResultList();
        List<ReqBaselineViews.Item> snapshot = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            snapshot.add(new ReqBaselineViews.Item(
                    longOf(row[0]), strOf(row[1]), strOf(row[2]), strOf(row[3]),
                    longOrNull(row[4]), strOf(row[5]), longOrNull(row[6]),
                    longOrNull(row[7]), longOrNull(row[8]),
                    decimalOrNull(row[9]), decimalOrNull(row[10]), strOf(row[11])));
        }
        return snapshot;
    }

    /** {@code BASE-<releaseCode>-<n>}；n 从已有基线数 + 1 起，撞号再进一位（历史删除后仍可重拍）。 */
    private String nextCode(ReleaseEntity release) {
        String prefix = "BASE-" + release.getCode() + "-";
        long n = baselines.countByTenantIdAndReleaseId(release.getTenantId(), release.getId()) + 1;
        for (int guard = 0; guard < 100; guard++) {
            String candidate = prefix + n;
            if (baselines.findByTenantIdAndCode(release.getTenantId(), candidate).isEmpty()) {
                return candidate;
            }
            n++;
        }
        throw new IllegalStateException("基线 code 生成失败：" + prefix);
    }

    // -------------------------------------------------------------------- read

    /** 列表：ACTIVE + 历史 SUPERSEDED，按 frozen_at 倒序（S1-1）。 */
    @Transactional(readOnly = true)
    public List<ReqBaselineViews.Summary> list(long releaseId) {
        ReleaseEntity release = releaseService.getObject().requireVisible(releaseId);
        return baselines.findByTenantIdAndReleaseIdOrderByFrozenAtDescIdDesc(
                        release.getTenantId(), release.getId())
                .stream().map(this::toSummary).toList();
    }

    /** 详情：元数据 + 快照行（按 requirement_id 升序，厂商被收窄到自己的成员）。 */
    @Transactional(readOnly = true)
    public ReqBaselineViews.Detail detail(long releaseId, long baselineId) {
        DataScope scope = TenantContext.require();
        releaseService.getObject().requireVisible(releaseId);
        ReqBaselineEntity entity = requireBaseline(scope.tenantId(), releaseId, baselineId);
        List<ReqBaselineViews.Item> rows = itemsOf(entity);
        return new ReqBaselineViews.Detail(
                entity.getId(), entity.getReleaseId(), entity.getCode(), entity.getStatus(),
                entity.getFrozenAt(), entity.getMemberCount(), entity.getTotalEstimateDays(),
                entity.getContentHash(), entity.getNote(), entity.getCreatedBy(), entity.getCreatedAt(),
                rows);
    }

    /**
     * 差异（S4）：默认对当前成员，{@code against=<baselineId>} 对另一条历史基线。
     *
     * <p>三个数组永远存在：两个空快照之间的比较是「没有差异」，不是 404。</p>
     */
    @Transactional(readOnly = true)
    public ReqBaselineViews.Diff diff(long releaseId, long baselineId, Long againstBaselineId) {
        DataScope scope = TenantContext.require();
        ReleaseEntity release = releaseService.getObject().requireVisible(releaseId);
        ReqBaselineEntity baseline = requireBaseline(scope.tenantId(), releaseId, baselineId);

        List<ReqBaselineViews.Item> baseRows = itemsOf(baseline);
        ReqBaselineViews.Against against = ReqBaselineViews.Against.current();
        List<ReqBaselineViews.Item> targetRows;
        if (againstBaselineId == null) {
            targetRows = currentMembers(release);
        } else {
            ReqBaselineEntity other = requireBaseline(scope.tenantId(), releaseId, againstBaselineId);
            against = ReqBaselineViews.Against.baseline(other.getId());
            targetRows = itemsOf(other);
        }

        Map<Long, ReqBaselineViews.Item> baseById = byId(baseRows);
        Map<Long, ReqBaselineViews.Item> targetById = byId(targetRows);

        List<ReqBaselineViews.Added> added = new ArrayList<>();
        for (ReqBaselineViews.Item row : targetRows) {
            if (!baseById.containsKey(row.requirementId())) {
                added.add(new ReqBaselineViews.Added(
                        row.requirementId(), row.code(), row.title(), row.status()));
            }
        }
        List<ReqBaselineViews.Removed> removed = new ArrayList<>();
        for (ReqBaselineViews.Item row : baseRows) {
            if (!targetById.containsKey(row.requirementId())) {
                removed.add(new ReqBaselineViews.Removed(
                        row.requirementId(), row.code(), row.title(), row.status()));
            }
        }
        Map<String, String> changeCodes = changeCodes(release.getTenantId(), baseline.getFrozenAt());
        List<ReqBaselineViews.Changed> changed = new ArrayList<>();
        for (ReqBaselineViews.Item before : baseRows) {
            ReqBaselineViews.Item after = targetById.get(before.requirementId());
            if (after == null) {
                continue;
            }
            for (String field : DIFF_FIELDS) {
                String left = field(of(before, field));
                String right = field(of(after, field));
                if (!Objects.equals(left, right)) {
                    changed.add(new ReqBaselineViews.Changed(
                            before.requirementId(), before.code(), field, left, right,
                            changeCodes.get(before.requirementId() + "|" + field)));
                }
            }
        }
        return new ReqBaselineViews.Diff(
                new ReqBaselineViews.BaselineRef(baseline.getId(), baseline.getCode(),
                        baseline.getFrozenAt(), baseline.getContentHash()),
                against, added, removed, changed,
                new ReqBaselineViews.DiffSummary(added.size(), removed.size(), changed.size()));
    }

    /** 导出的数据源：与详情同一个快照、同一批行（S7-3）。 */
    @Transactional(readOnly = true)
    public ReqBaselineViews.Detail exportSnapshot(long releaseId, long baselineId) {
        return detail(releaseId, baselineId);
    }

    ReqBaselineEntity requireBaseline(long tenantId, long releaseId, long baselineId) {
        ReqBaselineEntity entity = baselines.findByIdAndTenantId(baselineId, tenantId)
                .orElseThrow(() -> RequirementErrors.notFound("基线", baselineId));
        if (!Objects.equals(entity.getReleaseId(), releaseId)) {
            throw RequirementErrors.notFound("基线", baselineId);
        }
        return entity;
    }

    /**
     * 基线的快照行。走 {@link ScopedJdbc} 并 join {@code requirement}：租户不匹配或厂商越界的行
     * 自然消失（跨租户 404 由 {@link #requireBaseline} 先挡，这里再挡一次行级越权）。
     */
    List<ReqBaselineViews.Item> itemsOf(ReqBaselineEntity baseline) {
        List<Map<String, Object>> rows = jdbc.list("""
                SELECT bi.requirement_id AS requirement_id, bi.code AS code, bi.type AS type,
                       bi.status AS status, bi.parent_id AS parent_id, bi.priority AS priority,
                       bi.domain_id AS domain_id, bi.owner_user_id AS owner_user_id,
                       bi.assignee_vendor_id AS assignee_vendor_id,
                       bi.estimate_days AS estimate_days, bi.actual_days AS actual_days,
                       bi.title AS title
                FROM req_baseline_item bi
                JOIN requirement r ON r.id = bi.requirement_id AND r.tenant_id = :tenantId
                WHERE bi.baseline_id = :baselineId
                  AND /*scope:r*/
                ORDER BY bi.requirement_id
                """, Map.of("tenantId", baseline.getTenantId(), "baselineId", baseline.getId()));
        List<ReqBaselineViews.Item> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            result.add(new ReqBaselineViews.Item(
                    Rows.toLong(Rows.object(row, "requirement_id")),
                    Rows.str(row, "code"), Rows.str(row, "type"), Rows.str(row, "status"),
                    Rows.toLong(Rows.object(row, "parent_id")),
                    Rows.str(row, "priority"),
                    Rows.toLong(Rows.object(row, "domain_id")),
                    Rows.toLong(Rows.object(row, "owner_user_id")),
                    Rows.toLong(Rows.object(row, "assignee_vendor_id")),
                    Rows.toDecimal(Rows.object(row, "estimate_days")),
                    Rows.toDecimal(Rows.object(row, "actual_days")),
                    Rows.str(row, "title")));
        }
        return result;
    }

    /** 当前成员（与版本详情同一个 scoped 读路径，厂商只看到自己承接的行）。 */
    private List<ReqBaselineViews.Item> currentMembers(ReleaseEntity release) {
        List<Map<String, Object>> rows = jdbc.list("""
                SELECT r.id AS id, r.code AS code, r.type AS type, r.status AS status,
                       r.parent_id AS parent_id, r.priority AS priority, r.domain_id AS domain_id,
                       r.owner_user_id AS owner_user_id, r.assignee_vendor_id AS assignee_vendor_id,
                       r.estimate_days AS estimate_days, r.actual_days AS actual_days, r.title AS title
                FROM release_requirement rr
                JOIN requirement r ON r.id = rr.requirement_id AND r.tenant_id = rr.tenant_id
                WHERE rr.tenant_id = :tenantId AND rr.release_id = :releaseId
                  AND /*scope:r*/
                ORDER BY r.id
                """, Map.of("tenantId", release.getTenantId(), "releaseId", release.getId()));
        List<ReqBaselineViews.Item> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            result.add(new ReqBaselineViews.Item(
                    Rows.toLong(Rows.object(row, "id")),
                    Rows.str(row, "code"), Rows.str(row, "type"), Rows.str(row, "status"),
                    Rows.toLong(Rows.object(row, "parent_id")),
                    Rows.str(row, "priority"),
                    Rows.toLong(Rows.object(row, "domain_id")),
                    Rows.toLong(Rows.object(row, "owner_user_id")),
                    Rows.toLong(Rows.object(row, "assignee_vendor_id")),
                    Rows.toDecimal(Rows.object(row, "estimate_days")),
                    Rows.toDecimal(Rows.object(row, "actual_days")),
                    Rows.str(row, "title")));
        }
        return result;
    }

    /**
     * 锁定后（{@code applied_at >= frozenAt}）最近一条 APPLIED 变更对该需求该字段的证据。
     *
     * <p>{@code req_change} 没有 code 列（V16 起就没有），页面展示的是 {@code #id}；因此
     * {@code changeCode} 返回变更单 id 的字符串形式，而不是契约里写的 {@code req_change.code}。</p>
     *
     * @return key = {@code requirementId + "|" + field}，value = 变更单 id
     */
    Map<String, String> changeCodes(long tenantId, LocalDateTime since) {
        if (since == null) {
            return Map.of();
        }
        List<Map<String, Object>> rows = jdbc.list("""
                SELECT rc.requirement_id AS requirement_id, rc.id AS change_id, rci.field AS field
                FROM req_change_item rci
                JOIN req_change rc ON rc.id = rci.change_id
                JOIN requirement r ON r.id = rc.requirement_id
                WHERE rc.tenant_id = :tenantId AND rc.status = :status AND rc.applied_at >= :since
                  AND /*scope:r*/
                ORDER BY rc.applied_at DESC, rc.id DESC
                """, Map.of("tenantId", tenantId, "status", "APPLIED", "since", since));
        Map<String, String> result = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String key = Rows.toLong(Rows.object(row, "requirement_id")) + "|"
                    + Rows.str(row, "field");
            // 已按 applied_at DESC, id DESC 排序：先到的那条就是「最近一条」。
            result.putIfAbsent(key, com.example.req.requirement.change.RequirementChangeFields.codeOf(
                    Rows.toLong(Rows.object(row, "change_id"))));
        }
        return result;
    }

    // ---------------------------------------------------------------- mapping

    private ReqBaselineViews.Summary toSummary(ReqBaselineEntity entity) {
        return new ReqBaselineViews.Summary(
                entity.getId(), entity.getReleaseId(), entity.getCode(), entity.getStatus(),
                entity.getFrozenAt(), entity.getMemberCount() == null ? 0 : entity.getMemberCount(),
                entity.getTotalEstimateDays(), entity.getContentHash(), entity.getNote(),
                entity.getCreatedBy(), entity.getCreatedAt());
    }

    private ReqBaselineItemEntity toEntity(long baselineId, ReqBaselineViews.Item item) {
        ReqBaselineItemEntity row = new ReqBaselineItemEntity();
        row.setBaselineId(baselineId);
        row.setRequirementId(item.requirementId());
        row.setCode(item.code());
        row.setType(item.type());
        row.setStatus(item.status());
        row.setParentId(item.parentId());
        row.setPriority(item.priority());
        row.setDomainId(item.domainId());
        row.setOwnerUserId(item.ownerUserId());
        row.setAssigneeVendorId(item.assigneeVendorId());
        row.setEstimateDays(item.estimateDays());
        row.setActualDays(item.actualDays());
        row.setTitle(item.title());
        return row;
    }

    static BigDecimal totalDays(List<ReqBaselineViews.Item> snapshot) {
        BigDecimal total = BigDecimal.ZERO;
        for (ReqBaselineViews.Item item : snapshot) {
            if (item.estimateDays() != null) {
                total = total.add(item.estimateDays());
            }
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    private static Map<Long, ReqBaselineViews.Item> byId(List<ReqBaselineViews.Item> rows) {
        Map<Long, ReqBaselineViews.Item> map = new LinkedHashMap<>();
        for (ReqBaselineViews.Item row : rows) {
            map.put(row.requirementId(), row);
        }
        return map;
    }

    /** 差异里的「字段值」统一成可比较字符串：人天两位小数，null 保持 null（JSON null）。 */
    private static String field(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal.setScale(2, RoundingMode.HALF_UP).toPlainString();
        }
        return String.valueOf(value);
    }

    /** 取某个字段的原始值（比较与展示共用，避免两份 switch）。 */
    private static Object of(ReqBaselineViews.Item row, String field) {
        return switch (field) {
            case "code" -> row.code();
            case "type" -> row.type();
            case "status" -> row.status();
            case "parentId" -> row.parentId();
            case "priority" -> row.priority();
            case "domainId" -> row.domainId();
            case "ownerUserId" -> row.ownerUserId();
            case "assigneeVendorId" -> row.assigneeVendorId();
            case "estimateDays" -> row.estimateDays();
            case "actualDays" -> row.actualDays();
            case "title" -> row.title();
            default -> throw new IllegalArgumentException("未知字段：" + field);
        };
    }

    // ------------------------------------------------------- native row readers

    private static Long longOf(Object value) {
        Long parsed = longOrNull(value);
        if (parsed == null) {
            throw new IllegalStateException("基线快照的 requirement_id 为空");
        }
        return parsed;
    }

    private static Long longOrNull(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.valueOf(value.toString());
    }

    private static BigDecimal decimalOrNull(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        return new BigDecimal(value.toString());
    }

    private static String strOf(Object value) {
        return value == null ? null : value.toString();
    }

    /** 保序工具：差异输出按 requirement_id 升序，便于人读与门禁逐条比对。 */
    static Comparator<ReqBaselineViews.Item> byRequirementId() {
        return Comparator.comparingLong(ReqBaselineViews.Item::requirementId);
    }
}
