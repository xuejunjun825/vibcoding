package com.example.deliver.defect.disposition;

import java.util.List;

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

/**
 * 遗留缺陷处置的 HTTP 入口（DESIGN-LEGACY-DEFECT §4，路径与 Lead 裁决 §11 一致）。
 *
 * <p>路由顺序上有两个坑，写在这里以免以后有人「整理」掉：</p>
 * <ul>
 *   <li>{@code GET /defects/legacy} 与 {@code DefectController} 的 {@code GET /defects/{id}} 同形，
 *       靠 Spring 的「字面量优先于变量」选中前者；把 legacy 挪进 {@code /defects/{id}/...} 会撞
 *       {@code long} 转换。</li>
 *   <li>{@code POST /defects/legacy/reminder-scan} 必须被 {@code PermissionRouteTable} 用<b>精确</b>
 *       规则匹配到（它的兜底 {@code ^/defects.*$} 是 page-only 规则，POST 会因缺 action 声明而启动失败）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/defects")
public class DefectDispositionController {

    private final DefectDispositionService service;

    public DefectDispositionController(DefectDispositionService service) {
        this.service = service;
    }

    /** 遗留缺陷列表：已发布版本上仍未关闭的缺陷 + 当前处置（默认 ACTIVE）。 */
    @GetMapping("/legacy")
    public List<DispositionViews.LegacyRow> legacy(
            @RequestParam(required = false) Long releaseId,
            @RequestParam(required = false) String measure,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Boolean overdue,
            @RequestParam(required = false) Boolean includeClosed) {
        return service.legacy(releaseId, measure, status, overdue, includeClosed);
    }

    /** 汇总：total 含未登记行，pending 就是未登记数（契约 §4 + §11 第 7 条）。 */
    @GetMapping("/legacy/summary")
    public DispositionViews.Summary summary(@RequestParam(required = false) Long releaseId) {
        return service.summary(releaseId);
    }

    /**
     * 逾期提醒扫描（Lead 裁决 §11 第 1 条：入口在 {@code /defects/legacy/} 下，不在 internal/）。
     *
     * <p>与每日 09:30 的定时任务<b>共用</b> {@link DefectDispositionService#scanOverdue}，
     * 所以「手动扫一次」与「定时扫一次」的幂等语义完全相同。</p>
     */
    @PostMapping("/legacy/reminder-scan")
    public DispositionViews.ReminderScanResult reminderScan() {
        return service.reminderScan();
    }

    /** 登记处置。201 + 新行视图（前端据此拿到 disposition.id 再改 / 关）。 */
    @PostMapping("/{id}/disposition")
    public ResponseEntity<DispositionViews.DispositionView> create(
            @PathVariable("id") long defectId,
            @RequestBody(required = false) DispositionViews.CreateCommand command) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(defectId, command));
    }

    /** 修改在案处置（仅 ACTIVE；measure 变更会重新走一遍 R3 / R4）。 */
    @PutMapping("/dispositions/{id}")
    public DispositionViews.DispositionView update(
            @PathVariable("id") long dispositionId,
            @RequestBody(required = false) DispositionViews.UpdateCommand command) {
        return service.update(dispositionId, command);
    }

    /** 关闭在案处置（人工闭环）。 */
    @PostMapping("/dispositions/{id}/close")
    public DispositionViews.DispositionView close(
            @PathVariable("id") long dispositionId,
            @RequestBody(required = false) DispositionViews.CloseCommand command) {
        return service.close(dispositionId, command);
    }

    /** 某个缺陷的全部处置历史（含 CLOSED / SUPERSEDED）。 */
    @GetMapping("/{id}/dispositions")
    public List<DispositionViews.DispositionView> history(@PathVariable("id") long defectId) {
        return service.history(defectId);
    }
}
