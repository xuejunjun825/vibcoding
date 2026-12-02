package com.example.req.retrospective;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 复盘单 HTTP 边界（DESIGN-RETROSPECTIVE §4）。
 *
 * <p><b>路由顺序</b>：这些路径必须在 {@code PermissionRouteTable} 的
 * {@code ^/requirements.*$} 与 {@code ^/releases.*$} 兜底之前登记，否则
 * {@code GET /requirements/{id}/retrospectives} 会被需求池兜底吃掉，而
 * {@code /releases/{id}/retrospectives} 会被版本页兜底吃掉。</p>
 *
 * <p>控制器不判断状态、不做可见性：它是「参数 → service」的直通道，错误形状由
 * {@code GlobalExceptionHandler} 统一渲染 {@code {code, message, detail}}。</p>
 */
@RestController
public class RetrospectiveController {

    private final RetrospectiveService service;

    public RetrospectiveController(RetrospectiveService service) {
        this.service = service;
    }

    @GetMapping("/retrospectives")
    public RetroViews.RetroPage page(@RequestParam(required = false) String type,
                                     @RequestParam(required = false) String status,
                                     @RequestParam(required = false) Long projectId,
                                     @RequestParam(required = false) Long releaseId,
                                     @RequestParam(required = false) Long ownerUserId,
                                     @RequestParam(required = false) Boolean overdue,
                                     @RequestParam(required = false) Integer page,
                                     @RequestParam(required = false) Integer size) {
        return service.page(type, status, projectId, releaseId, ownerUserId, overdue, page, size);
    }

    /**
     * 手动触发 R5 的到期扫描（Lead m00302 裁决）。
     *
     * <p>必须登记在 {@code POST ^/retrospectives$} 与 {@code ^/retrospectives.*$} 兜底之前：
     * 前者只匹配精确路径，后者只判页面，两者都不会把这段子路径识别成动作。</p>
     */
    @PostMapping("/retrospectives/reminder-scan")
    public RetroViews.ReminderScanResult reminderScan() {
        return service.reminderScan();
    }

    @PostMapping("/retrospectives")
    @ResponseStatus(HttpStatus.CREATED)
    public RetroViews.RetroDetail create(
            @RequestBody(required = false) RetroViews.CreateRequest request) {
        return service.create(request);
    }

    @GetMapping("/retrospectives/{id}")
    public RetroViews.RetroDetail detail(@PathVariable long id) {
        return service.detail(id);
    }

    @PutMapping("/retrospectives/{id}")
    public RetroViews.RetroDetail update(@PathVariable long id,
                                         @RequestBody(required = false) RetroViews.UpdateRequest request) {
        return service.update(id, request);
    }

    @PostMapping("/retrospectives/{id}/transitions")
    public RetroViews.TransitionResult transition(
            @PathVariable long id,
            @RequestBody(required = false) RetroViews.TransitionRequest request) {
        return service.transition(id, request);
    }

    @PostMapping("/retrospectives/{id}/actions")
    @ResponseStatus(HttpStatus.CREATED)
    public RetroViews.ActionView addAction(
            @PathVariable long id,
            @RequestBody(required = false) RetroViews.ActionCreateRequest request) {
        return service.addAction(id, request);
    }

    @PutMapping("/retrospectives/{id}/actions/{actionId}")
    public RetroViews.ActionView updateAction(
            @PathVariable long id,
            @PathVariable long actionId,
            @RequestBody(required = false) RetroViews.ActionUpdateRequest request) {
        return service.updateAction(id, actionId, request);
    }

    @DeleteMapping("/retrospectives/{id}/actions/{actionId}")
    public RetroViews.DeleteResult deleteAction(@PathVariable long id, @PathVariable long actionId) {
        return service.deleteAction(id, actionId);
    }

    @GetMapping({"/releases/{releaseId}/retrospectives", "/release/{releaseId}/retrospectives"})
    public java.util.List<RetroViews.RetroView> ofRelease(@PathVariable long releaseId) {
        return service.ofRelease(releaseId);
    }

    @GetMapping("/requirements/{requirementId}/retrospectives")
    public java.util.List<RetroViews.RetroView> ofRequirement(@PathVariable long requirementId) {
        return service.ofRequirement(requirementId);
    }
}
