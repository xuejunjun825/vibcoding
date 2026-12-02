package com.example.req.requirement;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.tenant.TenantContext;
import com.example.req.requirement.RequirementDtos.AssignVendorRequest;
import com.example.req.requirement.RequirementDtos.CreateCommand;
import com.example.req.requirement.RequirementDtos.CreateRequest;
import com.example.req.requirement.RequirementDtos.DeliverRequest;
import com.example.req.requirement.RequirementDtos.DecomposeRequest;
import com.example.req.requirement.RequirementDtos.QuickTestRequest;
import com.example.req.requirement.RequirementDtos.SprintAssignRequest;
import com.example.req.requirement.RequirementDtos.SubmitEstimateRequest;
import com.example.req.requirement.RequirementDtos.UpdateRequest;
import com.example.req.requirement.RequirementViews.Created;
import com.example.req.requirement.RequirementViews.Detail;
import com.example.req.requirement.RequirementViews.Page;
import com.example.req.requirement.RequirementViews.QuickTest;
import com.example.req.requirement.RequirementViews.SprintAssignResult;
import com.example.req.requirement.RequirementViews.TransitionResult;
import com.example.req.requirement.RequirementViews.View;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.PrintWriter;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 需求接口（TECHNICAL §4.3 上半部分）。 */
@RestController
@RequestMapping("/requirements")
public class RequirementController {

    private final RequirementService requirementService;
    private final RequirementPoolQuery poolQuery;
    private final RequirementExport export;
    private final AuditService auditService;
    private final RequirementDomainValidator domainValidator;
    private final WbsEstimateService estimateService;
    /**
     * 自定义字段（r50）：列表/导出的 {@code cf_*} 参数在这里解析成 SQL 片段，导出表头取生效集。
     * 解析只做一次、两个出口共用（{@link #customFilters}），避免「列表能筛、导出不能」。
     */
    private final com.example.req.customfield.CustomFieldService customFieldService;
    /** r53 需求挂入/移出迭代：独立服务，避免把 sprint 校验塞进 1500 行的 RequirementService。 */
    private final RequirementSprintService sprintService;
    /**
     * r54 保存视图：{@code ?viewId=} 时把视图定义摊平成筛选参数，再与显式参数合并。
     *
     * <p>只在这里用，不放进 {@code RequirementPoolQuery}：查询层不该知道「视图」这个业务对象，
     * 它只接受 {@link PoolFilter}（§5 R1 的「同一份 WHERE」靠这一点成立）。</p>
     */
    private final PoolViewService poolViewService;

    public RequirementController(RequirementService requirementService,
                                 RequirementPoolQuery poolQuery,
                                 RequirementExport export,
                                 AuditService auditService,
                                 RequirementDomainValidator domainValidator,
                                 WbsEstimateService estimateService,
                                 com.example.req.customfield.CustomFieldService customFieldService,
                                 RequirementSprintService sprintService,
                                 PoolViewService poolViewService) {
        this.requirementService = requirementService;
        this.poolQuery = poolQuery;
        this.export = export;
        this.auditService = auditService;
        this.domainValidator = domainValidator;
        this.estimateService = estimateService;
        this.customFieldService = customFieldService;
        this.sprintService = sprintService;
        this.poolViewService = poolViewService;
    }

    @GetMapping
    public Page<View> list(@RequestParam(required = false) String type,
                           @RequestParam(required = false) String keyword,
                           @RequestParam(required = false) Long parentId,
                           @RequestParam(required = false) Long releaseId,
                           // r54：这六个维度要接受多值（ownerId=5,6）与后缀写法（status__ne），
                           // 因此声明成 String 交给 PoolQueryParser 统一解析；声明成 Long 会让
                           // "5,6" 在 Spring 的类型转换阶段就 400，且 detail 里拿不到字段名。
                           @RequestParam(required = false) String ownerId,
                           @RequestParam(required = false) String priority,
                           @RequestParam(required = false) String status,
                           @RequestParam(required = false) String domainId,
                           @RequestParam(required = false) String vendorId,
                           @RequestParam(required = false) Long orgId,
                           @RequestParam(required = false) LocalDate dateFrom,
                           @RequestParam(required = false) LocalDate dateTo,
                           @RequestParam(required = false, defaultValue = "flat") String view,
                           @RequestParam(required = false) Boolean overdue,
                           @RequestParam(required = false) String projectId,
                           @RequestParam(required = false) Long productId,
                           @RequestParam(required = false) Long moduleId,
                           // r53 迭代筛选：与类型/状态/域/厂商/项目正交，null = 不按迭代筛
                           @RequestParam(required = false) Long sprintId,
                           // r54 保存视图：给了 viewId 就把定义摊平成筛选参数（显式参数覆盖同名键）
                           @RequestParam(required = false) Long viewId,
                           // r54 排序：视图可带自己的排序，显式 sortBy/sortDesc 覆盖它
                           @RequestParam(required = false) String sortBy,
                           @RequestParam(required = false) Boolean sortDesc,
                           @RequestParam(defaultValue = "1") int page,
                           @RequestParam(defaultValue = "20") int size,
                           // 契约 §4：cf_<code> / cf_<code>__in / __gte / __lte 是动态参数名，
                           // 无法逐个声明成 @RequestParam，这里整表收下再交给服务层解析
                           // （未知 code → 400 FIELD_NOT_FOUND 也在那里判定）。
                           @RequestParam Map<String, String> allParams) {
        return poolQuery.page(filter(type, keyword, parentId, releaseId, ownerId, priority, status,
                domainId, vendorId, orgId, dateFrom, dateTo, view, overdue, projectId, productId,
                moduleId, sprintId, viewId, sortBy, sortDesc, page, size, allParams));
    }

    @GetMapping("/search")
    public Page<View> search(@RequestParam(name = "q", required = false) String q,
                             @RequestParam(defaultValue = "1") int page,
                             @RequestParam(defaultValue = "20") int size) {
        return poolQuery.page(new PoolFilter(null, q, null, null, null, null, null, null, null,
                null, null, null, "flat", null, page, size));
    }

    @GetMapping("/{id}")
    public Detail detail(@PathVariable long id) {
        return requirementService.detail(id);
    }

    @GetMapping("/{id}/actions")
    public Map<String, Object> allowedActions(@PathVariable long id) {
        return Map.of("id", id, "allowedActions", requirementService.allowedActions(id));
    }

    @PostMapping
    public ResponseEntity<Created> create(@RequestBody CreateRequest request) {
        rejectStatus(request.extra());
        // 提报必填：domainIds 缺失/非法 400、不存在 400、越权 403。只拦直建入口，
        // 拆解（POST /{id}/decompose）的空域语义是「继承父域」，不会被误伤。
        List<Long> domainIds = domainValidator.requireForCreate(TenantContext.require(), request.domainIds);
        Created created = requirementService.create(new CreateCommand(request.type, request.title,
                request.description, domainIds, request.priority, request.expectedDeliveryDate,
                request.parentId, request.ownerUserId, request.estimateDays, request.actualDays,
                request.projectId, request.productId, request.moduleId));
        return ResponseEntity.status(201).body(created);
    }

    @PutMapping("/{id}")
    public View update(@PathVariable long id, @RequestBody UpdateRequest request) {
        return requirementService.update(id, request);
    }

    /**
     * PATCH 与 PUT 同一实现：AC-3 要求「直接 PATCH status 被拒绝」，
     * 这里必须有映射，否则 Spring 直接 405，脚本断言拿不到 400 STATUS_NOT_WRITABLE
     * （2026-11-09 T11 实测：实际 405 Method Not Allowed）。
     */
    @PatchMapping("/{id}")
    public View patch(@PathVariable long id, @RequestBody UpdateRequest request) {
        return requirementService.update(id, request);
    }

    /**
     * 需求挂入/移出迭代（r53 / 契约 §4.2）。
     *
     * <p>同一个接口表达两面：{@code {"sprintId": 12}} 挂入、{@code {"sprintId": null}} 移出。
     * 校验与错误码见 {@link RequirementSprintService}：404 跨租户/不可见、403 权限、
     * 409 {@code SPRINT_NOT_ASSIGNABLE} / {@code REQUIREMENT_TERMINAL}。</p>
     */
    @PutMapping("/{id}/sprint")
    public SprintAssignResult assignSprint(@PathVariable long id,
                                           @RequestBody SprintAssignRequest request) {
        return sprintService.assign(id, request.sprintId());
    }

    @PostMapping("/{id}/actions")
    public TransitionResult action(@PathVariable long id,
                                   @RequestBody RequirementDtos.ActionRequest request) {
        if (request.action() == null || request.action().isBlank()) {
            throw RequirementErrors.validation("action 必填");
        }
        return requirementService.transition(id, request.action().trim(), request.comment(),
                "UI", request.definitionId());
    }

    @PostMapping("/{id}/decompose")
    public ResponseEntity<Created> decompose(@PathVariable long id,
                                             @RequestBody DecomposeRequest request) {
        rejectStatus(request.extra());
        return ResponseEntity.status(201).body(requirementService.decompose(id, request));
    }

    @PostMapping("/{id}/assign-vendor")
    public View assignVendor(@PathVariable long id, @RequestBody AssignVendorRequest request) {
        return requirementService.assignVendor(id, request);
    }

    @PostMapping("/{id}/deliver")
    public View deliver(@PathVariable long id, @RequestBody DeliverRequest request) {
        return requirementService.deliver(id, request);
    }

    @PostMapping("/{id}/estimate")
    public ResponseEntity<RequirementViews.EstimateCreated> submitEstimate(
            @PathVariable long id, @RequestBody SubmitEstimateRequest request) {
        // 未知字段一律 400：静默忽略会让前端把 estimateDays 拼错也「提交成功」。
        if (request.extra() != null && !request.extra().isEmpty()) {
            String field = request.extra().keySet().iterator().next();
            throw RequirementErrors.validation("未知字段：" + field, Map.of("field", field));
        }
        WbsEstimateViews.EstimateView estimate =
                estimateService.submit(id, request.estimateDays, request.note);
        return ResponseEntity.status(201)
                .body(new RequirementViews.EstimateCreated(estimate.instanceId(),
                        estimate.status(), estimate));
    }

    @PostMapping("/{id}/quick-test")
    public ResponseEntity<QuickTest> quickTest(@PathVariable long id,
                                               @RequestBody QuickTestRequest request) {
        return ResponseEntity.status(201).body(requirementService.quickTest(id, request));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable long id) {
        throw RequirementErrors.forbidden("需求不支持物理删除，请使用关闭动作");
    }

    // produces 不能只写 text/csv：客户端带 Accept: application/json 时该映射会被内容协商拒绝，
    // 请求落到 /{id}（id="export.csv"）报 400。这里放开协商、响应头显式声明 CSV。
    @GetMapping(value = "/export.csv", produces = MediaType.ALL_VALUE)
    public void exportCsv(
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Long parentId,
            @RequestParam(required = false) Long releaseId,
            @RequestParam(required = false) String ownerId,
            @RequestParam(required = false) String priority,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String domainId,
            @RequestParam(required = false) String vendorId,
            @RequestParam(required = false) Long orgId,
            @RequestParam(required = false) LocalDate dateFrom,
            @RequestParam(required = false) LocalDate dateTo,
            @RequestParam(required = false, defaultValue = "flat") String view,
            @RequestParam(required = false) Boolean overdue,
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) Long productId,
            @RequestParam(required = false) Long moduleId,
            @RequestParam(required = false) Long sprintId,
            // r54：导出与列表走同一个 filter(...)，viewId / 多值 / 排序一个都不能少——
            // 少一个就会变成「屏幕上是 7 行、CSV 里 13 行」（§5 R1 的等式）。
            @RequestParam(required = false) Long viewId,
            @RequestParam(required = false) String sortBy,
            @RequestParam(required = false) Boolean sortDesc,
            @RequestParam Map<String, String> allParams,
            HttpServletResponse response) throws IOException {
        PoolFilter filter = filter(type, keyword, parentId, releaseId, ownerId, priority, status,
                domainId, vendorId, orgId, dateFrom, dateTo, view, overdue, projectId, productId,
                moduleId, sprintId, viewId, sortBy, sortDesc, 1, 20, allParams);
        // 导出列 = 同一筛选口径下的生效集（契约 §5 R8：导出列顺序 === sortNo）。
        List<com.example.req.customfield.CustomFieldViews.DefView> customFieldDefs =
                customFieldService.effective(RequirementService.BIZ_TYPE, projectId);
        long tenantId = TenantContext.require().tenantId();
        long total = poolQuery.count(filter);

        response.setContentType("text/csv;charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"requirements.csv\"");
        response.setHeader("X-Export-Total", Long.toString(total));

        // 同步流式写而不是先拼完整缓冲：10 万行拼串既占内存又慢（AC-11 曾 25s 超时）。
        // 每批一次 flush，keyset 分批直到取空——不设行数上限，否则 CSV 行数会小于
        // X-Export-Total（D-12：100077 行时静默少 77 行，AC-11 的等式不成立）。
        PrintWriter writer = response.getWriter();
        writer.println(export.watermark(tenantId, total, filter));
        export.writeHeader(writer, customFieldDefs);
        long afterId = 0;
        long written = 0;
        while (true) {
            List<View> batch = poolQuery.exportBatch(filter, afterId, EXPORT_BATCH);
            if (batch.isEmpty()) {
                break;
            }
            export.writeRows(writer, batch, customFieldDefs);
            afterId = batch.get(batch.size() - 1).id();
            written += batch.size();
            writer.flush();
            if (batch.size() < EXPORT_BATCH) {
                break;
            }
        }
        writer.flush();
        auditService.record("EXPORT", RequirementService.BIZ_TYPE, null,
                Map.of("total", total, "written", written, "type", String.valueOf(type)));
    }

    private static final int EXPORT_BATCH = 1000;

    /**
     * 列表与导出共用的 {@link PoolFilter} 构造（§5 R1：同一份筛选、同一份 WHERE）。
     *
     * <p>合并顺序就是「覆盖」的语义：<b>视图定义</b>先摊平成参数 → 查询串里的显式参数覆盖同名键。
     * 所以 {@code ?viewId=3&status=CLOSED} 得到「视图里除 status 以外的条件 + status=CLOSED」，
     * 而不是两份条件取并集或视图完全失效。空值（{@code status=}）也算显式覆盖——它的语义是
     * 「不筛这一维」，正是用户清空某个下拉时想要的。</p>
     */
    private PoolFilter filter(String type, String keyword, Long parentId, Long releaseId,
                              String ownerId, String priority, String status, String domainId,
                              String vendorId, Long orgId, LocalDate dateFrom, LocalDate dateTo,
                              String view, Boolean overdue, String projectId, Long productId,
                              Long moduleId, Long sprintId, Long viewId, String sortBy,
                              Boolean sortDesc, int page, int size,
                              Map<String, String> allParams) {
        Map<String, String> raw = new LinkedHashMap<>();
        String viewSortBy = null;
        boolean viewSortDesc = PoolQueryParser.DEFAULT_SORT_DESC;
        if (viewId != null) {
            // 只读：不写库、不写审计、不刷新 updated_at（§3.2）。
            PoolViewService.Resolution resolution = poolViewService.resolve(viewId);
            raw.putAll(resolution.params());
            viewSortBy = resolution.sortBy();
            viewSortDesc = resolution.sortDesc();
        }
        putIfPresent(raw, "type", type);
        putIfPresent(raw, "priority", priority);
        putIfPresent(raw, "status", status);
        putIfPresent(raw, "ownerId", ownerId);
        putIfPresent(raw, "domainId", domainId);
        putIfPresent(raw, "vendorId", vendorId);
        if (allParams != null) {
            raw.putAll(allParams);
        }
        PoolQueryParser.Parsed parsed = PoolQueryParser.parse(raw);

        Long projectKey = customFieldService.resolveProjectKey(projectId);
        String orderBy = sortBy != null && !sortBy.isBlank() ? sortBy.trim()
                : viewSortBy == null ? PoolQueryParser.DEFAULT_SORT_BY : viewSortBy;
        if (!PoolQueryParser.SORTABLE.contains(orderBy)) {
            throw RequirementErrors.validation("不支持的排序字段：" + orderBy,
                    Map.of("field", "sortBy"));
        }
        boolean desc = sortDesc != null ? sortDesc
                : sortBy != null && !sortBy.isBlank() ? true : viewSortDesc;
        return new PoolFilter(parsed.type(), keyword, parentId, releaseId, parsed.ownerId(),
                parsed.priority(), parsed.status(), parsed.domainId(), parsed.vendorId(), orgId,
                dateFrom, dateTo, view, overdue, page, size, projectKey, productId, moduleId,
                customFilters(projectKey, allParams), sprintId, parsed.conditions(), orderBy, desc);
    }

    private static void putIfPresent(Map<String, String> raw, String name, String value) {
        if (value != null) {
            raw.put(name, value);
        }
    }

    /** {@code cf_*} → 生效集上的筛选条件；无 cf_ 参数时返回空列表（不产生任何 SQL）。 */
    private List<com.example.req.customfield.CustomFieldFilters.Filter> customFilters(
            Long projectKey, Map<String, String> allParams) {
        return customFieldService.resolveFilters(RequirementService.BIZ_TYPE,
                projectKey == null ? null : String.valueOf(projectKey), allParams);
    }

    private void rejectStatus(Map<String, Object> extra) {
        if (extra != null && extra.containsKey("status")) {
            throw RequirementErrors.statusNotWritable();
        }
    }
}
