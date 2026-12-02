package com.example.req.deploy;

import com.example.req.release.ReleaseEntity;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

import static com.example.req.deploy.DeployOrderService.ORDER_TYPE_PROD_RELEASE;
import static com.example.req.deploy.DeployOrderService.ORDER_TYPE_USER_TEST;

/**
 * r52 发布单据化的纯判定（契约 §5 R1–R4 + 审批链选择）。
 *
 * <p><b>为什么单独成类</b>：R1–R4 是"给定单据 + 版本 + 今天，应该放行还是报哪个码"，
 * 与数据库无关；{@link DeployOrderService} 只负责取数（版本、候选用户测试单、附件）再调这里。
 * 抽出来以后单测可以精确构造边界（前 3 天 / 前 2 天、前 1 天 / 当天），
 * 不需要为了测一条时间窗去搭 20 个 mock 的提交链路。</p>
 *
 * <p><b>null 的语义</b>：{@code orderType == null} 表示"未迁移的老单"（V28 之前创建、或单测直接
 * new 的内存对象）——所有 R1–R4 一律跳过，审批走 {@code REQ_DEPLOY}。这与 S7 的回归口径一致：
 * 老单的行为不能因为新规则上线而改变。落库时实体 {@code @PrePersist} 会兜底成 PROD_RELEASE，
 * 所以 null 只会出现在"还没有经过一次保存"的对象上。</p>
 */
public final class ReleaseOrderRules {

    /** 用户测试单至少提前 3 天提交（契约 §5 R3）。 */
    public static final int USER_TEST_LEAD_DAYS = 3;

    /** 生产发版单至少提前 1 天提交（契约 §5 R3）。 */
    public static final int PROD_RELEASE_LEAD_DAYS = 1;

    private ReleaseOrderRules() {
    }

    /** 单据类型归一：空白 → null（老单）；大小写不敏感；未知值 400。 */
    public static String normalizeOrderType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        if (!ORDER_TYPE_USER_TEST.equals(value) && !ORDER_TYPE_PROD_RELEASE.equals(value)) {
            throw DeployErrors.invalidOrderType(raw);
        }
        return value;
    }

    /** 老单（orderType=null）不受新规则约束。 */
    public static boolean isLegacy(String orderType) {
        return orderType == null || orderType.isBlank();
    }

    /** R1：USER_TEST 只能到 TEST/UAT，PROD_RELEASE 只能到 PROD。 */
    public static void requireValidTargetEnv(String orderType, String env) {
        if (isLegacy(orderType)) {
            return;
        }
        List<String> allowed = ORDER_TYPE_USER_TEST.equals(orderType)
                ? List.of("TEST", "UAT")
                : List.of("PROD");
        String normalized = env == null ? "" : env.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw DeployErrors.invalidTargetEnv(orderType, env, allowed);
        }
    }

    /**
     * R3 的计划日：优先 {@code planned_release_date}，为空才回退 {@code end_date}（契约 §5 R3）。
     *
     * <p>契约要求显式回退；两列在实体上都是 {@code nullable=false}，但历史数据/单测可能缺值，
     * 两个都为空时返回 null，由调用方跳过时间窗（宁可少拦，也不因为一条脏数据让所有提交 500）。
     */
    public static LocalDate plannedDate(ReleaseEntity release) {
        if (release == null) {
            return null;
        }
        return release.getPlannedReleaseDate() != null
                ? release.getPlannedReleaseDate()
                : release.getEndDate();
    }

    /** R3 的最晚提交日：计划日 − 提前天数；类型未知或计划日缺失返回 null。 */
    public static LocalDate mustSubmitBefore(String orderType, LocalDate plannedDate) {
        if (isLegacy(orderType) || plannedDate == null) {
            return null;
        }
        int leadDays = ORDER_TYPE_USER_TEST.equals(orderType) ? USER_TEST_LEAD_DAYS : PROD_RELEASE_LEAD_DAYS;
        return plannedDate.minusDays(leadDays);
    }

    /** 按今天算是否已过最晚提交日（详情页的只读提示；提交时服务端会再算一次）。 */
    public static boolean isLate(String orderType, LocalDate plannedDate, LocalDate today) {
        LocalDate deadline = mustSubmitBefore(orderType, plannedDate);
        return deadline != null && today != null && today.isAfter(deadline);
    }

    /** R3 提交闸门：超过最晚提交日 → 409 {@code SUBMIT_WINDOW_EXCEEDED}。 */
    public static void requireSubmitWindow(String orderType, LocalDate plannedDate, LocalDate today) {
        LocalDate deadline = mustSubmitBefore(orderType, plannedDate);
        if (deadline == null || today == null) {
            return;
        }
        if (today.isAfter(deadline)) {
            throw DeployErrors.submitWindowExceeded(orderType, plannedDate, deadline, today);
        }
    }

    /**
     * R4 联调报告：仅当版本 {@code interconnect=true} 且本单是生产发版单时要求附件，
     * 且附件必须真实存在且挂在本单上（biz_type='DEPLOY_ORDER'、biz_id=order.id）。
     *
     * @param attachmentId     单据上固化的附件 id（可为 null）
     * @param attachmentExists 该 id 是否存在于"本单的附件列表"里（由调用方查 attachment 表）
     */
    public static void requireInteropReport(String orderType, boolean interconnect, Long attachmentId,
                                            boolean attachmentExists) {
        requireInteropReport(orderType, interconnect, null, attachmentId, attachmentExists);
    }

    /** 带版本 id 的重载：409 的 detail 要能指回版本（契约 §5 {@code {releaseId, attachmentId?}}）。 */
    public static void requireInteropReport(String orderType, boolean interconnect, Long releaseId,
                                            Long attachmentId, boolean attachmentExists) {
        if (isLegacy(orderType) || !ORDER_TYPE_PROD_RELEASE.equals(orderType) || !interconnect) {
            return;
        }
        if (attachmentId == null || !attachmentExists) {
            throw DeployErrors.interopReportRequired(releaseId, attachmentId);
        }
    }

    /**
     * R2 两段式：为生产发版单选出一张可用的用户测试单。
     *
     * <p>已固化（{@code userTestOrderId != null}）→ 只认那一张，不再重新挑选：
     * 否则用户测试单事后被改回 FAIL，生产单会"自动换一张"继续提交，两段式的留痕就失去意义。</p>
     *
     * @param userTests 同一版本下的用户测试单（按 id 倒序，最新在前）
     * @return 选中的用户测试单；本单不是生产发版单时返回 null
     * @throws com.example.platform.common.error.ApiException 409 {@code USER_TEST_REQUIRED}
     */
    public static DeployOrderEntity selectUserTest(DeployOrderEntity order, List<DeployOrderEntity> userTests) {
        if (isLegacy(order.getOrderType()) || !ORDER_TYPE_PROD_RELEASE.equals(order.getOrderType())) {
            return null;
        }
        List<DeployOrderEntity> candidates = userTests == null ? List.of() : userTests;
        Long fixedId = order.getUserTestOrderId();
        if (fixedId != null) {
            return candidates.stream()
                    .filter(candidate -> fixedId.equals(candidate.getId()))
                    .filter(ReleaseOrderRules::passed)
                    .findFirst()
                    .orElseThrow(() -> DeployErrors.userTestRequired(fixedId, statusOf(candidates, fixedId),
                            resultOf(candidates, fixedId)));
        }
        return candidates.stream()
                .filter(ReleaseOrderRules::passed)
                .findFirst()
                .orElseThrow(() -> {
                    DeployOrderEntity latest = candidates.isEmpty() ? null : candidates.get(0);
                    return DeployErrors.userTestRequired(
                            latest == null ? null : latest.getId(),
                            latest == null ? null : latest.getStatus(),
                            latest == null ? null : latest.getExecutionResult());
                });
    }

    /**
     * R2 去重：一张用户测试单只能支撑一张生产发版单。
     *
     * @param usedBy 已引用该用户测试单的生产发版单（可含本单自身，本单会被排除）
     */
    public static void requireNotReused(DeployOrderEntity order, DeployOrderEntity userTest,
                                        List<DeployOrderEntity> usedBy) {
        if (order == null || userTest == null || userTest.getId() == null) {
            return;
        }
        DeployOrderEntity other = (usedBy == null ? List.<DeployOrderEntity>of() : usedBy).stream()
                .filter(candidate -> candidate.getId() != null && !candidate.getId().equals(order.getId()))
                .filter(candidate -> userTest.getId().equals(candidate.getUserTestOrderId()))
                .findFirst()
                .orElse(null);
        if (other != null) {
            throw DeployErrors.userTestAlreadyUsed(userTest.getId(), other.getId(), other.getCode());
        }
    }

    /** 用户测试单是否"已执行且通过"（R2 的唯一合格条件）。 */
    public static boolean passed(DeployOrderEntity userTest) {
        return userTest != null
                && DeployOrderStates.EXECUTED.equals(userTest.getStatus())
                && "PASS".equals(userTest.getExecutionResult());
    }

    /**
     * R6：按单据类型选审批 bizType。老单（null）继续走 {@code REQ_DEPLOY}，
     * 不迁移、不重发审批——在途实例仍钉在旧定义上。
     */
    public static String approvalBizType(String orderType) {
        if (ORDER_TYPE_USER_TEST.equals(orderType)) {
            return DeployOrderService.APPROVAL_BIZ_TYPE_USER_TEST;
        }
        if (ORDER_TYPE_PROD_RELEASE.equals(orderType)) {
            return DeployOrderService.APPROVAL_BIZ_TYPE_PROD_RELEASE;
        }
        return DeployOrderService.APPROVAL_BIZ_TYPE;
    }

    private static String statusOf(List<DeployOrderEntity> candidates, Long id) {
        return candidates.stream().filter(candidate -> id.equals(candidate.getId()))
                .map(DeployOrderEntity::getStatus).findFirst().orElse(null);
    }

    private static String resultOf(List<DeployOrderEntity> candidates, Long id) {
        return candidates.stream().filter(candidate -> id.equals(candidate.getId()))
                .map(DeployOrderEntity::getExecutionResult).findFirst().orElse(null);
    }
}
