package com.example.deliver.attention;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 逾期中心与工作量视图的 HTTP 入口（DESIGN-ATTENTION-CENTER §4）。
 *
 * <p><b>权限</b>不在本类写：{@code PermissionRouteTable} 把 {@code /attention/**} 全部挂在页面码
 * {@code attention.center} 上（契约 R5「读走页面码」）。唯一的例外是 {@code reminder-scan} 的
 * 角色门槛——它比页面码更细（只有 ADMIN / PMO），由
 * {@link AttentionService#reminderScan()} 在服务层判定，返回 403 {@code SCAN_FORBIDDEN}。</p>
 *
 * <p><b>为什么不新增动作码</b>：契约 §6 要求动作数保持 93。{@code reminder-scan} 是一个「页面级
 * 写操作」，路由表里是 page-only 规则（启动日志会把它列进 page-only 白名单，可审计），
 * 真正的门槛是服务层的角色判定。</p>
 */
@RestController
@RequestMapping("/attention")
public class AttentionController {

    private final AttentionService service;

    public AttentionController(AttentionService service) {
        this.service = service;
    }

    /** 汇总：{@code total} / {@code byType} / {@code bySeverity}，与 items 同源。 */
    @GetMapping("/summary")
    public AttentionViews.Summary summary(
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String ownerId,
            @RequestParam(required = false) String domainId,
            @RequestParam(required = false) String severity,
            @RequestHeader(value = "X-Project-Id", required = false) String projectId) {
        return service.summary(type, ownerId, domainId, severity, projectId);
    }

    /** 清单：分页（size 上限 100）+ type / ownerId / domainId / severity 四维筛选。 */
    @GetMapping("/items")
    public AttentionViews.ItemsPage items(
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String ownerId,
            @RequestParam(required = false) String domainId,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @RequestHeader(value = "X-Project-Id", required = false) String projectId) {
        return service.items(type, ownerId, domainId, severity, page, size, projectId);
    }

    /** 工作量视图：缺省区间 = 本周一 ~ 本周日；{@code groupBy} ∈ {USER, DOMAIN}。 */
    @GetMapping("/workload")
    public AttentionViews.Workload workload(
            @RequestParam(required = false) java.time.LocalDate from,
            @RequestParam(required = false) java.time.LocalDate to,
            @RequestParam(required = false) String groupBy,
            @RequestHeader(value = "X-Project-Id", required = false) String projectId) {
        return service.workload(from, to, groupBy, projectId);
    }

    /**
     * 提醒扫描（手工触发）：与每日 09:30 的定时任务共用同一个 Service，所以同日重复调用
     * 返回 {@code reminded: 0}——幂等靠「当天是否已经给这个人发过」，不靠调用方记状态。
     */
    @PostMapping("/reminder-scan")
    public AttentionViews.ReminderScanResult reminderScan() {
        return service.reminderScan();
    }
}
