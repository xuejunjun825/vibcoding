package com.example.req.retrospective;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.platform.common.error.ApiException;

/**
 * 复盘单的错误工厂（DESIGN-RETROSPECTIVE §5 R1–R8）。
 *
 * <p>错误码单独一处：QA 要能区分「复盘状态机拒绝」（409 {@code RETRO_*})）与「措施规则拒绝」，
 * 也要能区分「不存在」与「不在你的数据范围」——两者一律 404，但 code 与 detail 不同。</p>
 */
public final class RetroErrors {

    public static final String RETRO_NOT_FOUND = "RETRO_NOT_FOUND";
    public static final String RETRO_ACTION_NOT_FOUND = "RETRO_ACTION_NOT_FOUND";
    public static final String INVALID_RETRO_TYPE = "INVALID_RETRO_TYPE";
    public static final String INVALID_TRIGGER_REASON = "INVALID_TRIGGER_REASON";
    public static final String RETRO_TRIGGER_NOT_MET = "RETRO_TRIGGER_NOT_MET";
    public static final String RETRO_INCIDENT_SCOPE_REQUIRED = "RETRO_INCIDENT_SCOPE_REQUIRED";
    public static final String RETRO_RELEASE_REQUIRED = "RETRO_RELEASE_REQUIRED";
    public static final String RETRO_REQUIREMENT_LIMIT = "RETRO_REQUIREMENT_LIMIT";
    public static final String RETRO_REQUIREMENT_OUT_OF_SCOPE = "RETRO_REQUIREMENT_OUT_OF_SCOPE";
    public static final String RETRO_OWNER_NOT_FOUND = "RETRO_OWNER_NOT_FOUND";
    public static final String RETRO_CLOSED = "RETRO_CLOSED";
    public static final String RETRO_CANCELLED = "RETRO_CANCELLED";
    public static final String RETRO_CONFLICT = "RETRO_CONFLICT";
    public static final String ILLEGAL_TRANSITION = "ILLEGAL_TRANSITION";
    public static final String RETRO_INCIDENT_REPORT_REQUIRED = "RETRO_INCIDENT_REPORT_REQUIRED";
    public static final String RETRO_ACTIONS_OPEN = "RETRO_ACTIONS_OPEN";
    public static final String RETRO_DUE_DATE_INVALID = "RETRO_DUE_DATE_INVALID";
    public static final String RETRO_ACTION_STATUS_INVALID = "RETRO_ACTION_STATUS_INVALID";
    public static final String RETRO_ACTION_VERIFIED = "RETRO_ACTION_VERIFIED";
    public static final String RETRO_ACTION_REMINDED = "RETRO_ACTION_REMINDED";
    public static final String RETRO_ACTION_NOT_DELETABLE = "RETRO_ACTION_NOT_DELETABLE";
    public static final String RETRO_NOT_ALLOWED = "RETRO_NOT_ALLOWED";
    public static final String RETRO_TITLE_REQUIRED = "RETRO_TITLE_REQUIRED";
    public static final String RETRO_ACTION_CONTENT_REQUIRED = "RETRO_ACTION_CONTENT_REQUIRED";

    private RetroErrors() {
    }

    public static ApiException notFound(long retroId) {
        return new ApiException(404, RETRO_NOT_FOUND, "复盘单不存在或不在你的数据范围内",
                Map.of("retroId", retroId));
    }

    public static ApiException actionNotFound(long retroId, long actionId) {
        return new ApiException(404, RETRO_ACTION_NOT_FOUND, "改进措施不存在或不在你的数据范围内",
                Map.of("retroId", retroId, "actionId", actionId));
    }

    public static ApiException invalidType(String type) {
        return new ApiException(400, INVALID_RETRO_TYPE, "type 只能是 PHASE / INCIDENT",
                Map.of("type", type == null ? "" : type,
                        "allowed", List.of(RetroRules.TYPE_PHASE, RetroRules.TYPE_INCIDENT)));
    }

    public static ApiException invalidTrigger(String type, String trigger) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("type", type == null ? "" : type);
        detail.put("triggerReason", trigger == null ? "" : trigger);
        detail.put("allowed", RetroRules.triggersOf(type));
        return new ApiException(400, INVALID_TRIGGER_REASON,
                "triggerReason 与复盘类型不匹配", detail);
    }

    /**
     * R1：事故复盘没有证据。{@code detail.reason} 是机器可读的原因（门禁按它断言），
     * {@code type}/{@code triggerReason} 保留给人看。
     */
    public static ApiException triggerNotMet(String type, String trigger) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("reason", "NO_P0_P1_DEFECT_OR_ROLLBACK");
        detail.put("type", type == null ? "" : type);
        detail.put("triggerReason", trigger == null ? "" : trigger);
        return new ApiException(400, RETRO_TRIGGER_NOT_MET,
                "事故复盘必须关联至少一条 P0/P1 缺陷或近期被回滚的需求", detail);
    }

    public static ApiException incidentScopeRequired() {
        return new ApiException(400, RETRO_INCIDENT_SCOPE_REQUIRED,
                "事故复盘必须填写事故影响范围（incidentScope）", Map.of());
    }

    public static ApiException releaseRequired() {
        return new ApiException(400, RETRO_RELEASE_REQUIRED,
                "阶段复盘（PHASE）必须关联一个版本（releaseId）", Map.of());
    }

    public static ApiException requirementLimit(int limit) {
        return new ApiException(400, RETRO_REQUIREMENT_LIMIT,
                "关联需求最多 " + limit + " 条", Map.of("limit", limit));
    }

    public static ApiException requirementOutOfScope(long requirementId) {
        return new ApiException(404, RETRO_REQUIREMENT_OUT_OF_SCOPE,
                "关联需求不存在或不在你的数据范围内", Map.of("requirementId", requirementId));
    }

    public static ApiException ownerNotFound(long userId) {
        return new ApiException(400, RETRO_OWNER_NOT_FOUND, "负责人不存在或已停用",
                Map.of("userId", userId));
    }

    public static ApiException closed(long retroId) {
        return new ApiException(409, RETRO_CLOSED, "复盘单已关闭，不能再修改",
                Map.of("retroId", retroId, "status", RetroRules.STATUS_CLOSED));
    }

    public static ApiException cancelled(long retroId) {
        return new ApiException(409, RETRO_CANCELLED, "复盘单已取消，不能再修改",
                Map.of("retroId", retroId, "status", RetroRules.STATUS_CANCELLED));
    }

    public static ApiException closedForActions(long retroId, String status) {
        return new ApiException(409, RetroRules.STATUS_CLOSED.equals(status) ? RETRO_CLOSED : RETRO_CANCELLED,
                "复盘单已结束，不能再维护改进措施",
                Map.of("retroId", retroId, "status", status == null ? "" : status));
    }

    public static ApiException conflict(long retroId) {
        return new ApiException(409, RETRO_CONFLICT, "复盘单已被其他人修改，请刷新后重试",
                Map.of("retroId", retroId));
    }

    public static ApiException invalidTransition(long retroId, String from, String action) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("retroId", retroId);
        detail.put("from", from == null ? "" : from);
        detail.put("action", action == null ? "" : action);
        detail.put("allowed", RetroRules.transitionsFrom(from));
        return new ApiException(409, ILLEGAL_TRANSITION,
                "当前状态不允许该动作：" + from + " --" + action + "-->", detail);
    }

    public static ApiException incidentReportRequired(long retroId, int attachmentCount) {
        return new ApiException(409, RETRO_INCIDENT_REPORT_REQUIRED,
                "事故复盘提交评审前必须上传至少一个故障报告附件",
                Map.of("retroId", retroId, "attachmentCount", attachmentCount));
    }

    /** R4 的 409：detail.openSeqs 是「还没收口」的措施序号（门禁断言这个键名）。 */
    public static ApiException actionsOpen(long retroId, List<Integer> openSeqs) {
        // Lead m00451 §3：detail 固定为 { openSeqs: number[] }（前端按这个形状解）。
        return new ApiException(409, RETRO_ACTIONS_OPEN,
                "还有改进措施未完成，不能关闭复盘",
                Map.of("openSeqs", List.copyOf(openSeqs)));
    }

    public static ApiException dueDateInvalid(String dueDate, String minimum) {
        return new ApiException(400, RETRO_DUE_DATE_INVALID,
                "改进措施的截止日期不能早于" + minimum,
                Map.of("dueDate", dueDate == null ? "" : dueDate, "minimum", minimum));
    }

    public static ApiException actionStatusInvalid(String status) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("status", status == null ? "" : status);
        detail.put("allowed", RetroRules.actionStatuses());
        return new ApiException(400, RETRO_ACTION_STATUS_INVALID,
                "措施状态不合法", detail);
    }

    public static ApiException verifiedImmutable(long actionId) {
        return new ApiException(409, RETRO_ACTION_VERIFIED, "已验收的措施不能再修改",
                Map.of("actionId", actionId));
    }

    public static ApiException actionNotDeletable(long actionId, String status) {
        return new ApiException(409, RETRO_ACTION_NOT_DELETABLE,
                "只有 OPEN 措施可以删除（当前状态 " + (status == null ? "" : status) + "）",
                Map.of("actionId", actionId, "status", status == null ? "" : status));
    }

    /** Lead m00451 §4：已发过到期提醒的措施不可删，前端按错误码而不是靠自己猜。 */
    public static ApiException actionReminded(long actionId, String reminderSentAt) {
        return new ApiException(409, RETRO_ACTION_REMINDED,
                "该措施已发过到期提醒，不能再删除；请把它标记为 CANCELLED",
                Map.of("actionId", actionId, "reminderSentAt",
                        reminderSentAt == null ? "" : reminderSentAt));
    }

    public static ApiException notAllowed(long retroId, long userId) {
        return new ApiException(403, RETRO_NOT_ALLOWED,
                "只有复盘负责人或具备措施管理权限的人可以操作",
                Map.of("retroId", retroId, "userId", userId));
    }

    /** 手动扫描入口的准入：只有 PLATFORM_ADMIN / PMO（契约 §5 R5 的「平台级维护动作」）。 */
    public static ApiException scanForbidden() {
        return new ApiException(403, RETRO_NOT_ALLOWED,
                "只有平台管理员或 PMO 可以手动触发到期提醒扫描", Map.of());
    }

    public static ApiException titleRequired() {
        return new ApiException(400, RETRO_TITLE_REQUIRED, "title 必填", Map.of());
    }

    public static ApiException actionContentRequired() {
        return new ApiException(400, RETRO_ACTION_CONTENT_REQUIRED, "content 必填", Map.of());
    }

    /**
     * 入参缺字段（Lead m00754 S4-3）：契约为必填但仓库没有专用错误码，沿用既有的
     * {@code 400 VALIDATION_FAILED}，detail 固定带 {@code field}，前端据此定位表单控件。
     */
    public static ApiException validation(String field) {
        return new ApiException(400, "VALIDATION_FAILED", "缺少必填字段：" + field,
                Map.of("field", field));
    }
}
