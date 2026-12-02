package com.example.req.deploy;

import com.example.platform.common.error.ApiException;
import com.example.req.integration.DeliverPlanCoverageClient;
import com.example.req.requirement.RequirementErrors;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 发布单错误工厂。通用码（VALIDATION_FAILED/REASON_REQUIRED/FORBIDDEN/NOT_FOUND）复用需求域工厂，
 * 只有准入相关新增两个：{@link #ADMISSION_FAILED}（AC-12 的断言对象）与
 * {@link #APPROVAL_NOT_CONFIGURED}（没有已发布的 REQ_DEPLOY 流程时明确报错，而不是静默放行）。
 */
public final class DeployErrors {

    public static final String ADMISSION_FAILED = "ADMISSION_FAILED";
    public static final String APPROVAL_NOT_CONFIGURED = "APPROVAL_NOT_CONFIGURED";
    public static final String BIZ_NOT_FOUND = "BIZ_NOT_FOUND";
    public static final String NO_GO_CONFIRM_REQUIRED = "NO_GO_CONFIRM_REQUIRED";

    /** 跳过项未等值确认（AC-8.3）：400，detail 带 skipCount 与逐条跳过项。 */
    public static final String SKIP_NOT_ACKNOWLEDGED = "SKIP_NOT_ACKNOWLEDGED";

    /**
     * 发布单引用了未批准的测试计划（R1）。与交付侧"生成报告"的同名码刻意不合并：
     * 那边 detail 是 {@code {planId,status,allowedStatuses}}（单个报告源计划），
     * 这边是 {@code {planIds,plans,requirementIds,hint}}（发布单的覆盖计划集合）。
     */
    public static final String PLAN_NOT_APPROVED = "PLAN_NOT_APPROVED";

    /** 无法校验测试计划批准状态（R1 fail-closed）：查不到就不放行。 */
    public static final String PLAN_CHECK_UNAVAILABLE = "PLAN_CHECK_UNAVAILABLE";

    /** 409 的处置提示：给人和给前端的下一步，而不是一句"未通过"。 */
    private static final String PLAN_NOT_APPROVED_HINT = "先提交评审并批准计划，或从发布单移除该需求后重试";

    // ---- r52 发布单据化（契约 §5 R1–R4/R7）的机器码。detail 里 null 键会被 ApiException 丢弃，
    // 所以"没有用户测试单"用 status 缺失表达，而不是 status:null（前端拿 has() 判存在即可）。 ----

    /** 400：单据类型只能是 USER_TEST / PROD_RELEASE。 */
    public static final String INVALID_ORDER_TYPE = "INVALID_ORDER_TYPE";

    /** 400：目标环境与单据类型不匹配（R1）。detail {orderType, env, allowed[]}。 */
    public static final String INVALID_TARGET_ENV = "INVALID_TARGET_ENV";

    /** 409：单据类型创建后不可改（R1）。 */
    public static final String IMMUTABLE_ORDER_TYPE = "IMMUTABLE_ORDER_TYPE";

    /** 409：生产发版单缺少已通过的用户测试单（R2）。 */
    public static final String USER_TEST_REQUIRED = "USER_TEST_REQUIRED";

    /** 409：该用户测试单已被另一张生产发版单使用（R2）。 */
    public static final String USER_TEST_ALREADY_USED = "USER_TEST_ALREADY_USED";

    /** 409：超过最晚提交日（R3）。 */
    public static final String SUBMIT_WINDOW_EXCEEDED = "SUBMIT_WINDOW_EXCEEDED";

    /** 409：版本要求联调但生产发版单没有联调报告（R4）。 */
    public static final String INTEROP_REPORT_REQUIRED = "INTEROP_REPORT_REQUIRED";

    /** 409：用户测试单一旦被生产单引用就不可替换（R8）。 */
    public static final String IMMUTABLE_USER_TEST_LINK = "IMMUTABLE_USER_TEST_LINK";

    /** 409：只有用户测试单可以登记用户测试结果（R7）。 */
    public static final String NOT_USER_TEST_ORDER = "NOT_USER_TEST_ORDER";

    /** 400：用户测试结果只能是 PASS / FAIL（R7）。 */
    public static final String INVALID_USER_TEST_RESULT = "INVALID_USER_TEST_RESULT";

    private DeployErrors() {
    }

    /**
     * 准入未通过。单独成类是为了让 {@code submit} 的 {@code @Transactional(noRollbackFor=…)}
     * 仍提交已落库的准入快照——失败了也要留下证据，而不是随异常一起回滚。
     */
    public static final class AdmissionFailedException extends ApiException {

        private final transient List<AdmissionItem> items;

        public AdmissionFailedException(List<AdmissionItem> items, List<String> failedCodes) {
            super(409, ADMISSION_FAILED,
                    "准入未通过（" + failedCodes.size() + " 项）：" + String.join("、", failedCodes),
                    Map.of("items", items, "failed", failedCodes));
            this.items = items;
        }

        public List<AdmissionItem> items() {
            return items;
        }
    }

    /**
     * 跳过项未等值确认（PRD AC-8.3）：400 + 机器码，{@code detail.skipCount} 是服务端算出的跳过数，
     * 前端据此弹"本次有 N 项被跳过，确认请回传 N"。单独成类是为了让 submit 的
     * {@code noRollbackFor} 仍提交已落库的准入快照（用户看得到是哪几项被跳过）。
     */
    public static final class SkipNotAcknowledgedException extends ApiException {

        public SkipNotAcknowledgedException(int skipCount, Integer acknowledged, List<AdmissionItem> items) {
            super(400, SKIP_NOT_ACKNOWLEDGED,
                    "本次准入有 " + skipCount + " 项被跳过（skip ≠ pass），请确认后以 acknowledgedSkipCount="
                            + skipCount + " 重新提交",
                    detail(skipCount, acknowledged, items));
        }

        private static Map<String, Object> detail(int skipCount, Integer acknowledged, List<AdmissionItem> items) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("skipCount", skipCount);
            detail.put("acknowledgedSkipCount", acknowledged == null ? 0 : acknowledged);
            detail.put("skipped", items == null ? List.of() : items.stream()
                    .filter(item -> AdmissionItem.SKIP.equals(item.status()))
                    .map(AdmissionPolicy::toMap)
                    .toList());
            return detail;
        }
    }

    public static SkipNotAcknowledgedException skipNotAcknowledged(int skipCount, Integer acknowledged,
                                                                   List<AdmissionItem> items) {
        return new SkipNotAcknowledgedException(skipCount, acknowledged, items);
    }

    /** 没有可用的需求发布审批流：单据停在 DRAFT（不会静默变 APPROVED）。 */
    public static final class ApprovalNotConfiguredException extends ApiException {

        public ApprovalNotConfiguredException(String detail) {
            this(DeployOrderService.APPROVAL_BIZ_TYPE, detail);
        }

        /** r52：按单据类型报对应的链（REQ_DEPLOY / REQ_USER_TEST / REQ_PROD_RELEASE）。 */
        public ApprovalNotConfiguredException(String bizType, String detail) {
            super(400, APPROVAL_NOT_CONFIGURED, detail, Map.of("bizType", bizType));
        }
    }

    public static AdmissionFailedException admissionFailed(List<AdmissionItem> items) {
        return new AdmissionFailedException(items, AdmissionPolicy.failedCodes(items));
    }

    /**
     * 最新发布评审为 NO-GO 且未二次确认（AC-10.5）：409 + 机器码，前端据此弹"知悉风险并继续"。
     * 确认后仍要过第 6 项质量门，NO-GO 不是放行开关，只是把决策责任显式落到 PMO 身上。
     */
    public static ApiException noGoConfirmRequired(long reviewId) {
        return new ApiException(409, NO_GO_CONFIRM_REQUIRED,
                "最新发布评审为 NO-GO，需 PMO 二次确认后才能提交",
                Map.of("reviewId", reviewId));
    }

    /**
     * 409：发布单覆盖到待批准的测试计划（R1）。
     *
     * <p>机器可读位置统一是 {@code detail.planIds}（与既有 409 的 {@code detail.failedRules} 同规格），
     * {@code message} 同时带 {@code #id}，便于人读与文本断言；{@code plans} 是逐计划明细，
     * 前端能直接渲染"哪张计划、什么状态、覆盖了哪些需求"。</p>
     */
    public static ApiException planNotApproved(List<DeliverPlanCoverageClient.PlanRef> plans,
                                               List<Long> requirementIds) {
        List<DeliverPlanCoverageClient.PlanRef> safePlans = plans == null ? List.of() : plans;
        List<Long> planIds = safePlans.stream().map(DeliverPlanCoverageClient.PlanRef::id).toList();
        String refs = planIds.stream().map(id -> "#" + id).reduce((left, right) -> left + "、" + right)
                .orElse("#?");
        return new ApiException(409, PLAN_NOT_APPROVED,
                "发布单引用了未批准的测试计划 " + refs + "，请先完成计划评审批准或移除对应需求",
                Map.of("planIds", planIds,
                        "plans", safePlans,
                        "requirementIds", requirementIds == null ? List.of() : requirementIds,
                        "hint", PLAN_NOT_APPROVED_HINT));
    }

    /**
     * 503：覆盖查询不可用（超时/连接失败/载荷异常）。fail-closed —— 校验不了就不落单，
     * 绝不把"没查到"当成"没有待批计划"。
     */
    public static ApiException planCheckUnavailable(String reason) {
        return new ApiException(503, PLAN_CHECK_UNAVAILABLE,
                "暂时无法校验测试计划批准状态，请稍后重试",
                Map.of("reason", reason == null ? "" : reason));
    }

    public static ApprovalNotConfiguredException approvalNotConfigured(String bizType) {
        return new ApprovalNotConfiguredException(bizType,
                "没有匹配的已发布审批流程（bizType=" + bizType + "），请先在审批流配置中发布对应流程");
    }

    public static ApprovalNotConfiguredException approvalNotConfigured() {
        return new ApprovalNotConfiguredException(
                "没有匹配的已发布审批流程（bizType=" + DeployOrderService.APPROVAL_BIZ_TYPE + "），"
                        + "请先在审批流配置中发布需求发布流程");
    }

    public static ApiException illegalTransition(String action, String status) {
        return new ApiException(409, RequirementErrors.ILLEGAL_TRANSITION,
                "当前状态不允许该动作：" + status + " --" + action,
                Map.of("from", status, "action", action,
                        "allowedActions", DeployOrderStates.allowedActions(status)));
    }

    public static ApiException validation(String message) {
        return RequirementErrors.validation(message);
    }

    public static ApiException validation(String message, Map<String, Object> detail) {
        return RequirementErrors.validation(message, detail);
    }

    public static ApiException notFound(Object id) {
        return RequirementErrors.notFound("发布单", id);
    }

    public static ApiException reasonRequired() {
        return RequirementErrors.reasonRequired();
    }

    public static ApiException forbidden(String message) {
        return RequirementErrors.forbidden(message);
    }

    // ---- r52 工厂：detail 形状即契约 §5，测试按 detail 断言，不靠文案 ----

    public static ApiException invalidOrderType(String raw) {
        return new ApiException(400, INVALID_ORDER_TYPE,
                "单据类型只能是 USER_TEST / PROD_RELEASE",
                Map.of("orderType", raw == null ? "" : raw,
                        "allowed", List.of(DeployOrderService.ORDER_TYPE_USER_TEST,
                                DeployOrderService.ORDER_TYPE_PROD_RELEASE)));
    }

    public static ApiException invalidTargetEnv(String orderType, String env, List<String> allowed) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("orderType", orderType);
        detail.put("env", env == null ? "" : env);
        detail.put("allowed", allowed == null ? List.of() : allowed);
        return new ApiException(400, INVALID_TARGET_ENV,
                "目标环境 " + (env == null ? "" : env) + " 不适用于 " + orderType
                        + " 单据（允许：" + String.join(" / ", allowed == null ? List.of() : allowed) + "）",
                detail);
    }

    public static ApiException immutableOrderType(String current, String requested) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("orderType", current);
        detail.put("requested", requested);
        return new ApiException(409, IMMUTABLE_ORDER_TYPE,
                "单据类型创建后不可修改（当前 " + current + "）", detail);
    }

    public static ApiException userTestRequired(Long userTestOrderId, String status, String executionResult) {
        Map<String, Object> detail = new LinkedHashMap<>();
        if (userTestOrderId != null) {
            detail.put("userTestOrderId", userTestOrderId);
        }
        if (status != null) {
            detail.put("status", status);
        }
        if (executionResult != null) {
            detail.put("executionResult", executionResult);
        }
        if (detail.isEmpty()) {
            // 一张候选都没有时，契约 §5 的三个键全为空；补一句怎么办，避免 detail 序列化成 null。
            detail.put("hint", "先在版本内建一张用户测试单，登记执行通过（EXECUTED + PASS）后再提交本单");
        }
        return new ApiException(409, USER_TEST_REQUIRED,
                "生产发版单必须先有一张已执行通过（EXECUTED + PASS）的用户测试单", detail);
    }

    public static ApiException userTestAlreadyUsed(Long userTestOrderId, Long usedByOrderId, String usedByOrderCode) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("userTestOrderId", userTestOrderId);
        if (usedByOrderId != null) {
            detail.put("usedByOrderId", usedByOrderId);
        }
        if (usedByOrderCode != null) {
            detail.put("usedByOrderCode", usedByOrderCode);
        }
        return new ApiException(409, USER_TEST_ALREADY_USED,
                "该用户测试单已被生产发版单 " + (usedByOrderCode == null ? "" : usedByOrderCode + " ")
                        + "使用，一张用户测试单只能支撑一张生产单", detail);
    }

    public static ApiException submitWindowExceeded(String orderType, java.time.LocalDate plannedDate,
                                                    java.time.LocalDate mustSubmitBefore,
                                                    java.time.LocalDate now) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("orderType", orderType);
        detail.put("plannedDate", plannedDate == null ? null : plannedDate.toString());
        detail.put("mustSubmitBefore", mustSubmitBefore == null ? null : mustSubmitBefore.toString());
        detail.put("now", now == null ? null : now.toString());
        return new ApiException(409, SUBMIT_WINDOW_EXCEEDED,
                orderType + " 单据最晚须在 " + mustSubmitBefore + " 前提交（计划日 " + plannedDate + "）", detail);
    }

    public static ApiException interopReportRequired(Long attachmentId) {
        return interopReportRequired(null, attachmentId);
    }

    public static ApiException interopReportRequired(Long releaseId, Long attachmentId) {
        Map<String, Object> detail = new LinkedHashMap<>();
        if (releaseId != null) {
            detail.put("releaseId", releaseId);
        }
        if (attachmentId != null) {
            detail.put("attachmentId", attachmentId);
        }
        return new ApiException(409, INTEROP_REPORT_REQUIRED,
                "该版本已标记需要联调，生产发版单必须上传联调报告附件", detail);
    }

    public static ApiException immutableUserTestLink(Long current, Long requested) {
        Map<String, Object> detail = new LinkedHashMap<>();
        if (current != null) {
            detail.put("userTestOrderId", current);
        }
        if (requested != null) {
            detail.put("requested", requested);
        }
        return new ApiException(409, IMMUTABLE_USER_TEST_LINK,
                "用户测试单关联一旦固化不可修改", detail);
    }

    public static ApiException notUserTestOrder(Long orderId, String orderType) {
        return new ApiException(409, NOT_USER_TEST_ORDER,
                "只有用户测试单可以登记用户测试结果（当前类型 " + orderType + "）",
                Map.of("orderId", orderId, "orderType", orderType == null ? "" : orderType));
    }

    public static ApiException invalidUserTestResult(String result) {
        return new ApiException(400, INVALID_USER_TEST_RESULT,
                "用户测试结果只能是 PASS / FAIL",
                Map.of("result", result == null ? "" : result));
    }
}
