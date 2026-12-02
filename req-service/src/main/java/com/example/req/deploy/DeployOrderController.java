package com.example.req.deploy;

import com.example.req.release.FlowChainViews;
import com.example.req.requirement.RequirementViews;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * 发布单接口（TECHNICAL §4.3）。网关已 StripPrefix {@code /api/req}，这里的路径是服务内路径。
 *
 * <p>提交返回 200 + {@code {status}}；准入不通过由 {@link DeployErrors.AdmissionFailedException}
 * 统一映射成 409 + {@code {code:"ADMISSION_FAILED", detail:{items:[...]}}}，前端据此渲染常驻清单。</p>
 */
@RestController
@RequestMapping("/deploy-orders")
public class DeployOrderController {

    private final DeployOrderService service;

    public DeployOrderController(DeployOrderService service) {
        this.service = service;
    }

    @GetMapping
    public RequirementViews.Page<DeployViews.OrderRow> page(
            @RequestParam(required = false) Long releaseId,
            @RequestParam(required = false) String env,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String orderType,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return service.page(releaseId, env, status, orderType, page, size);
    }

    @GetMapping("/stats")
    public DeployViews.DeployStats stats(
            @RequestParam(required = false) Long releaseId,
            @RequestParam(required = false) String env,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return service.stats(releaseId, env, from, to);
    }

    @PostMapping
    public ResponseEntity<DeployViews.OrderDetail> create(@RequestBody DeployOrderService.CreateOrder cmd) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(cmd));
    }

    @GetMapping("/{id}")
    public DeployViews.OrderDetail detail(@PathVariable long id) {
        return service.detail(id);
    }

    /** 只做判定与快照落库，不改状态——页面进详情时先渲染这张清单，再决定是否可点「提交」。 */
    @PostMapping("/{id}/evaluate")
    public DeployViews.AdmissionSnapshot evaluate(@PathVariable long id) {
        return service.evaluate(id);
    }

    /**
     * 读写分离的别名（GET）：详情页/发布单抽屉只读渲染走这里，避免"进详情就落一次快照"。
     *
     * <p>与 {@code POST /{id}/evaluate} 同源同序，区别仅在语义：GET 重新取数但不写库以外的副作用也没有
     * （快照仍会刷新，因为"判定"本身必须是一次真实求值），POST 留给「重新校验」按钮。</p>
     */
    @GetMapping("/{id}/admission")
    public DeployViews.AdmissionSnapshot admission(@PathVariable long id) {
        return service.evaluate(id);
    }

    @PostMapping("/{id}/submit")
    public DeployViews.SubmitResult submit(@PathVariable long id,
                                           @RequestBody(required = false) DeployViews.SubmitCmd cmd) {
        return service.submit(id, cmd);
    }

    /** 已退役（AC-6.6）：签名保留、恒 409 {@code FORCE_RELEASE_RETIRED}，不写强制标记也不改状态。 */
    @PostMapping("/{id}/force-release")
    public DeployViews.OrderDetail forceRelease(@PathVariable long id,
                                                @RequestBody(required = false) DeployOrderService.ForceReleaseCmd cmd) {
        return service.forceRelease(id, cmd == null ? null : cmd.reason());
    }

    /**
     * 轮次条（只读，AC-10）：这一单提交过几轮、每轮的 hash 与时间（升序）。
     *
     * <p>只有 GET —— 快照是证据，没有"重新生成""删除某一轮"的入口（AC-11）；
     * 写路径唯一是 {@code submit}，静态审计按"该表无 UPDATE/DELETE"核对。</p>
     */
    @GetMapping("/{id}/flow-snapshots")
    public List<FlowChainViews.FlowSnapshotSummary> flowSnapshots(@PathVariable long id) {
        return service.snapshots(id);
    }

    /** 按轮次回放（只读，AC-10）：200 返回当轮四段原样；无该轮 → 404 {@code SNAPSHOT_NOT_FOUND}。 */
    @GetMapping("/{id}/flow-snapshots/{round}")
    public FlowChainViews.FlowSnapshotView flowSnapshot(@PathVariable long id, @PathVariable int round) {
        return service.replaySnapshot(id, round);
    }

    @PostMapping("/{id}/execution")
    public DeployViews.OrderDetail execution(@PathVariable long id,
                                             @RequestBody DeployOrderService.ExecutionCmd cmd) {
        return service.recordExecution(id, cmd);
    }

    /**
     * r52：只改目标环境（契约 §4）。类型与两段式链接不可改——请求里带上相同值算幂等，
     * 带不同值 409 {@code IMMUTABLE_ORDER_TYPE} / {@code IMMUTABLE_USER_TEST_LINK}。
     */
    @PutMapping("/{id}")
    public DeployViews.OrderDetail update(@PathVariable long id,
                                          @RequestBody DeployOrderService.UpdateCmd cmd) {
        return service.update(id, cmd);
    }

    /**
     * r52 R7：登记用户测试结果。PASS 把单据推进 EXECUTED（生产发版单只认这一态），
     * FAIL 只记结果、状态留 APPROVED 以便补材料后重登。权限走路由表的 {@code deploy.action.execute}。
     */
    @PutMapping("/{id}/user-test-result")
    public DeployViews.OrderDetail userTestResult(@PathVariable long id,
                                                  @RequestBody DeployOrderService.UserTestResultCmd cmd) {
        return service.recordUserTestResult(id, cmd);
    }
}
