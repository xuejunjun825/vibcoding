package com.example.req.release;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 基线接口（契约 §4）。
 *
 * <p>权限不在这里写 if：查看落在 {@code req.release} 页面码上（{@code PermissionRouteTable}
 * 的兜底规则），拍/重拍是 {@code release.action.baseline} 动作（兜底规则之前的那条 POST 规则），
 * 由 {@code @RequiresAction} 之外的统一路由层判定，避免与动作注册表分叉。</p>
 */
@RestController
@RequestMapping("/releases")
public class ReqBaselineController {

    private final ReqBaselineService baselineService;
    private final ReqBaselineExport export;

    public ReqBaselineController(ReqBaselineService baselineService, ReqBaselineExport export) {
        this.baselineService = baselineService;
        this.export = export;
    }

    /** 列表：ACTIVE + 历史 SUPERSEDED，按 frozen_at 倒序。 */
    @GetMapping("/{id}/baselines")
    public List<ReqBaselineViews.Summary> list(@PathVariable long id) {
        return baselineService.list(id);
    }

    /** 详情：元数据 + 快照行（厂商只看到自己承接的成员）。 */
    @GetMapping("/{id}/baselines/{baselineId}")
    public ReqBaselineViews.Detail detail(@PathVariable long id, @PathVariable long baselineId) {
        return baselineService.detail(id, baselineId);
    }

    /**
     * 重拍：{@code {"reason": "..."}} 必填；旧 ACTIVE → SUPERSEDED，返回 201 + 新基线。
     * 版本未锁定/未发布时 409 {@code RELEASE_NOT_LOCKED}。
     */
    @PostMapping("/{id}/baselines")
    public ResponseEntity<ReqBaselineViews.Summary> refreeze(@PathVariable long id,
                                                             @RequestBody(required = false) Map<String, String> body) {
        String reason = body == null ? null : body.get("reason");
        return ResponseEntity.status(201).body(baselineService.refreeze(id, reason));
    }

    /** 差异：{@code against} 缺省 = 对当前成员；{@code against=<baselineId>} = 对另一条历史基线。 */
    @GetMapping("/{id}/baselines/{baselineId}/diff")
    public ReqBaselineViews.Diff diff(@PathVariable long id,
                                      @PathVariable long baselineId,
                                      @RequestParam(required = false) Long against) {
        return baselineService.diff(id, baselineId, against);
    }

    /** 导出：与详情同一份快照，xlsx 带水印抬头/页脚。 */
    @GetMapping("/{id}/baselines/{baselineId}/export.xlsx")
    public ResponseEntity<byte[]> export(@PathVariable long id, @PathVariable long baselineId) {
        ReqBaselineViews.Detail snapshot = baselineService.exportSnapshot(id, baselineId);
        byte[] bytes = export.xlsx(snapshot);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"baseline-" + snapshot.code() + ".xlsx\"")
                .header("X-Baseline-Code", snapshot.code())
                .header("X-Content-Hash", snapshot.contentHash())
                .body(bytes);
    }
}
