package com.example.deliver.sprint;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.deliver.sprint.SprintViews.CreateSprint;
import com.example.deliver.sprint.SprintViews.SprintBoard;
import com.example.deliver.sprint.SprintViews.SprintView;
import com.example.deliver.sprint.SprintViews.UpdateSprint;
import com.example.deliver.task.TaskService;
import com.example.deliver.task.TaskViews.TaskView;
import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import com.example.platform.contract.MetricFormulas;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Iterations: create, list, edit, start/close, board, requirements, burndown (r53).
 *
 * <p>Closing is guarded: a sprint with work still open refuses to close (409
 * {@code SPRINT_HAS_OPEN_TASKS}) instead of silently losing the unfinished items or pushing them
 * into the next sprint behind the team's back.</p>
 *
 * <p>r53 adds the lifecycle around that: only {@code PLANNING} may be edited or started
 * (409 {@code SPRINT_NOT_PLANNING}), and a release may have at most one {@code ACTIVE} sprint
 * (409 {@code SPRINT_ALREADY_ACTIVE}) — otherwise "the current sprint" has two answers and every
 * burndown/board read becomes ambiguous.</p>
 */
@Service
public class SprintService {

    private static final String CLOSED = "CLOSED";
    private static final String ACTIVE = "ACTIVE";
    private static final String PLANNING = "PLANNING";
    static final List<String> COLUMNS = List.of("TODO", "DOING", "BLOCKED", "DONE");

    private final SprintRepository sprints;
    private final TaskService tasks;
    private final AuditService audit;
    private final SprintScopeQuery scopeQuery;

    public SprintService(SprintRepository sprints, TaskService tasks, AuditService audit,
                         SprintScopeQuery scopeQuery) {
        this.sprints = sprints;
        this.tasks = tasks;
        this.audit = audit;
        this.scopeQuery = scopeQuery;
    }

    /**
     * r53：{@code releaseId} / {@code status} 都是可选过滤，null = 不过滤。
     *
     * <p>走 {@link SprintScopeQuery#ids} 而不是 JPA 的 findByTenantId*：sprint 没有 vendor 列，
     * 厂商账号的收窄靠 ScopeSql 反查 requirement.sprint_id（契约 §6），JPA 查不出来。</p>
     */
    @Transactional(readOnly = true)
    public List<SprintView> list(Long releaseId, String status) {
        String normalized = status == null || status.isBlank() ? null : status.trim().toUpperCase();
        List<Long> ids = scopeQuery.ids(releaseId, normalized);
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<Long, SprintEntity> byId = new LinkedHashMap<>();
        for (SprintEntity entity : sprints.findAllById(ids)) {
            byId.put(entity.getId(), entity);
        }
        List<SprintView> views = new ArrayList<>(ids.size());
        for (Long id : ids) {
            SprintEntity entity = byId.get(id);
            if (entity != null) {
                views.add(view(entity));
            }
        }
        return views;
    }

    @Transactional(readOnly = true)
    public SprintView detail(long id) {
        return view(load(id));
    }

    @Transactional
    public SprintView create(CreateSprint cmd) {
        DataScope scope = TenantContext.require();
        if (cmd == null || cmd.name() == null || cmd.name().isBlank()) {
            throw new ApiException(400, "VALIDATION_FAILED", "迭代名称不能为空", null);
        }
        if (cmd.startDate() == null || cmd.endDate() == null) {
            throw new ApiException(400, "VALIDATION_FAILED", "迭代必须给出起止日期", null);
        }
        if (cmd.endDate().isBefore(cmd.startDate())) {
            throw new ApiException(400, "VALIDATION_FAILED", "迭代结束日期不能早于开始日期", null);
        }
        SprintEntity entity = new SprintEntity();
        entity.setTenantId(scope.tenantId());
        // releaseId is optional: an iteration may start before its release exists.
        entity.setReleaseId(cmd.releaseId());
        entity.setName(cmd.name().trim());
        entity.setGoal(cmd.goal());
        entity.setStartDate(cmd.startDate());
        entity.setEndDate(cmd.endDate());
        entity.setCapacityDays(cmd.capacityDays());
        entity.setStatus("PLANNING");
        entity.setCreatedBy(scope.userId());
        entity.setUpdatedBy(scope.userId());
        sprints.save(entity);
        audit.record("SPRINT_CREATE", "SPRINT", entity.getId(), Map.of("name", entity.getName()));
        return view(entity);
    }

    /**
     * r53 §4.1：只有 PLANNING 能改计划；ACTIVE 的迭代已经开跑，改日期/容量等于事后改口径。
     * null 字段 = 不改这一项（PATCH 语义，避免前端漏字段把 goal 清空）。
     */
    @Transactional
    public SprintView update(long id, UpdateSprint cmd) {
        DataScope scope = TenantContext.require();
        SprintEntity sprint = load(id);
        if (!PLANNING.equals(sprint.getStatus())) {
            throw new ApiException(409, "SPRINT_NOT_PLANNING",
                    "只有规划中的迭代能修改，当前状态 " + sprint.getStatus(),
                    Map.of("sprintId", id, "status", sprint.getStatus()));
        }
        if (cmd == null) {
            throw new ApiException(400, "VALIDATION_FAILED", "请求体不能为空", null);
        }
        if (cmd.releaseId() != null) {
            sprint.setReleaseId(cmd.releaseId());
        }
        if (cmd.name() != null) {
            if (cmd.name().isBlank()) {
                throw new ApiException(400, "VALIDATION_FAILED", "迭代名称不能为空", null);
            }
            sprint.setName(cmd.name().trim());
        }
        if (cmd.goal() != null) {
            sprint.setGoal(cmd.goal());
        }
        if (cmd.startDate() != null) {
            sprint.setStartDate(cmd.startDate());
        }
        if (cmd.endDate() != null) {
            sprint.setEndDate(cmd.endDate());
        }
        if (cmd.capacityDays() != null) {
            sprint.setCapacityDays(cmd.capacityDays());
        }
        if (sprint.getStartDate() != null && sprint.getEndDate() != null
                && sprint.getEndDate().isBefore(sprint.getStartDate())) {
            throw new ApiException(400, "VALIDATION_FAILED", "迭代结束日期不能早于开始日期", null);
        }
        sprint.setUpdatedBy(scope.userId());
        sprints.save(sprint);
        audit.record("SPRINT_UPDATE", "SPRINT", sprint.getId(), Map.of("name", sprint.getName()));
        return view(sprint);
    }

    /**
     * r53 §4.1：{@code start} → ACTIVE，同版本已有 ACTIVE 则 409 {@code SPRINT_ALREADY_ACTIVE}；
     * {@code close} 复用既有关闭语义（有未完成任务 409 {@code SPRINT_HAS_OPEN_TASKS}）。
     *
     * <p>没有 releaseId 的迭代不做「同版本唯一 ACTIVE」限制——契约只约束同一版本内。</p>
     */
    @Transactional
    public SprintView action(long id, String action) {
        if (action == null || action.isBlank()) {
            throw new ApiException(400, "VALIDATION_FAILED", "action 必填", null);
        }
        String normalized = action.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case "start" -> start(id);
            case "close" -> close(id);
            default -> throw new ApiException(400, "VALIDATION_FAILED",
                    "未知动作：" + action + "（只支持 start / close）", Map.of("action", action));
        };
    }

    @Transactional
    public SprintView start(long id) {
        DataScope scope = TenantContext.require();
        SprintEntity sprint = load(id);
        if (CLOSED.equals(sprint.getStatus())) {
            throw new ApiException(409, "SPRINT_NOT_PLANNING",
                    "已关闭的迭代不能启动", Map.of("sprintId", id, "status", sprint.getStatus()));
        }
        if (ACTIVE.equals(sprint.getStatus())) {
            // 幂等：重复 start 同一个迭代不产生第二次审计，也不改 updated_at。
            return view(sprint);
        }
        if (sprint.getReleaseId() != null) {
            Long active = scopeQuery.activeSprintInRelease(sprint.getReleaseId(), sprint.getId());
            if (active != null) {
                throw new ApiException(409, "SPRINT_ALREADY_ACTIVE",
                        "同一版本已有进行中的迭代", Map.of(
                                "releaseId", sprint.getReleaseId(), "activeSprintId", active));
            }
        }
        sprint.setStatus(ACTIVE);
        sprint.setUpdatedBy(scope.userId());
        sprints.save(sprint);
        audit.record("SPRINT_START", "SPRINT", sprint.getId(), Map.of("name", sprint.getName()));
        return view(sprint);
    }

    /** r53 §4.1：迭代需求清单，只读。 */
    @Transactional(readOnly = true)
    public List<SprintViews.SprintRequirement> requirements(long id) {
        load(id);
        return scopeQuery.requirements(id);
    }

    /**
     * r53 §5.1：燃尽图。
     *
     * <p>窗口缺省 = 迭代起止日；显式 from/to 会被<b>裁剪</b>到迭代区间内（契约「窗口外的部分忽略」）。
     * 空迭代返回 {@code points = []} + {@code reason = SPRINT_HAS_NO_TASKS}，不是 404——
     * 空迭代是合法状态，看不到才是 404（{@link #load}）。</p>
     */
    @Transactional(readOnly = true)
    public SprintViews.Burndown burndown(long id, LocalDate from, LocalDate to) {
        SprintEntity sprint = load(id);
        if (sprint.getStartDate() == null || sprint.getEndDate() == null) {
            throw new ApiException(400, "VALIDATION_FAILED", "迭代缺少起止日期，无法计算燃尽", null);
        }
        LocalDate windowFrom = from == null ? sprint.getStartDate()
                : from.isBefore(sprint.getStartDate()) ? sprint.getStartDate() : from;
        LocalDate windowTo = to == null ? sprint.getEndDate()
                : to.isAfter(sprint.getEndDate()) ? sprint.getEndDate() : to;

        List<TaskView> items = tasks.bySprint(id);
        if (items.isEmpty()) {
            return new SprintViews.Burndown(id, windowFrom, windowTo, SprintMetrics.scale(BigDecimal.ZERO),
                    List.of(), "SPRINT_HAS_NO_TASKS");
        }
        if (windowFrom.isAfter(windowTo)) {
            return new SprintViews.Burndown(id, windowFrom, windowTo, totalHours(items),
                    List.of(), "SPRINT_WINDOW_EMPTY");
        }
        List<SprintMetrics.TaskEntry> entries = items.stream()
                .map(task -> new SprintMetrics.TaskEntry(task.estimateHours(),
                        "DONE".equals(task.status()), task.updatedAt()))
                .toList();
        return new SprintViews.Burndown(id, windowFrom, windowTo, totalHours(items),
                SprintMetrics.burndown(windowFrom, windowTo, entries), null);
    }

    private static BigDecimal totalHours(List<TaskView> items) {
        BigDecimal total = BigDecimal.ZERO;
        for (TaskView task : items) {
            if (task.estimateHours() != null) {
                total = total.add(task.estimateHours());
            }
        }
        return SprintMetrics.scale(total);
    }

    @Transactional(readOnly = true)
    public SprintBoard board(long id) {
        SprintEntity sprint = load(id);
        List<TaskView> items = tasks.bySprint(id);
        Map<String, List<TaskView>> columns = new LinkedHashMap<>();
        for (String column : COLUMNS) {
            columns.put(column, new ArrayList<>());
        }
        for (TaskView item : items) {
            columns.computeIfAbsent(item.status(), key -> new ArrayList<>()).add(item);
        }
        long open = items.stream().filter(t -> !"DONE".equals(t.status())).count();
        return new SprintBoard(view(sprint),
                columns, new ArrayList<>(columns.keySet()), open);
    }

    /** Close a finished iteration; refuses while any task is not DONE. */
    @Transactional
    public SprintView close(long id) {
        DataScope scope = TenantContext.require();
        SprintEntity sprint = load(id);
        if (CLOSED.equals(sprint.getStatus())) {
            return view(sprint);
        }
        List<TaskView> items = tasks.bySprint(id);
        List<TaskView> open = items.stream().filter(t -> !"DONE".equals(t.status())).toList();
        if (!open.isEmpty()) {
            throw new ApiException(409, "SPRINT_HAS_OPEN_TASKS",
                    "迭代还有 " + open.size() + " 个未完成任务，处理完或移出后再关闭",
                    Map.of("openTasks", open.size(),
                            "tasks", open.stream().map(TaskView::id).toList()));
        }
        sprint.setStatus(CLOSED);
        sprint.setUpdatedBy(scope.userId());
        sprints.save(sprint);
        audit.record("SPRINT_CLOSE", "SPRINT", sprint.getId(), Map.of("tasks", items.size()));
        return view(sprint);
    }

    private SprintEntity load(long id) {
        DataScope scope = TenantContext.require();
        SprintEntity entity = sprints.findById(id)
                .orElseThrow(() -> new ApiException(404, "SPRINT_NOT_FOUND", "迭代不存在", null));
        if (entity.getTenantId() != scope.tenantId() || !scopeQuery.visible(id)) {
            // 租户内但不在数据范围（例如厂商看不到别人的迭代）同样 404：不泄漏「存在但无权」。
            throw new ApiException(404, "SPRINT_NOT_FOUND", "迭代不存在", null);
        }
        return entity;
    }

    private SprintView view(SprintEntity entity) {
        List<TaskView> items = tasks.bySprint(entity.getId());
        long done = items.stream().filter(t -> "DONE".equals(t.status())).count();
        BigDecimal rate = MetricFormulas.passRate(done, items.size());
        return new SprintView(entity.getId(), entity.getReleaseId(), entity.getName(), entity.getGoal(),
                entity.getStartDate(), entity.getEndDate(), entity.getCapacityDays(), entity.getStatus(),
                items.size(), done, rate, entity.getUpdatedAt());
    }
}
