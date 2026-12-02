package com.example.deliver.defect.disposition;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.example.platform.common.error.ApiException;

/**
 * 遗留缺陷处置的纯规则（DESIGN-LEGACY-DEFECT §5 R1–R4 + R6 的逾期判定）。
 *
 * <p>为什么规则要能脱离 Spring / 数据库单独调用：这些判定是契约的<b>文字</b>（「WAIVE 的理由至少
 * 10 字」「P0/P1 不允许豁免」「截止日早于今天即在案即逾期」），它们的对错不该用一条要起库、要
 * 造数据的集成测试来论证。{@code DispositionRulesTest} 因此只有入参与异常码，没有 mock。</p>
 *
 * <p>服务层在这里只做三件事：装配（读库、算 today）、调用（本类）、落库 + 审计。任何「要不要拒」
 * 的判断如果散在 service 里，两侧（创建 / 更新）就会各写一遍并慢慢漂移——更新路径按新 measure
 * 重校 R3/R4 是契约原话，因此它和创建路径必须走同一份实现。</p>
 */
public final class DispositionRules {

    /** 处置措施：修 / 顺延 / 豁免（契约 §3 的 measure 白名单）。 */
    public static final String FIX_NOW = "FIX_NOW";
    public static final String DEFER_TO_RELEASE = "DEFER_TO_RELEASE";
    public static final String WAIVE = "WAIVE";
    public static final List<String> MEASURES = List.of(FIX_NOW, DEFER_TO_RELEASE, WAIVE);

    /** 处置状态：在案 / 已关 / 已被取代（取代只读，没有规则会产出它，见报告里的偏离说明）。 */
    public static final String ACTIVE = "ACTIVE";
    public static final String CLOSED = "CLOSED";
    public static final String SUPERSEDED = "SUPERSEDED";
    public static final List<String> STATUSES = List.of(ACTIVE, CLOSED, SUPERSEDED);

    public static final String RELEASE_PUBLISHED = "PUBLISHED";

    /** 豁免理由的最小长度（契约 §5 R4：「WAIVE 理由 ≥ 10 字」）。 */
    public static final int WAIVE_REASON_MIN = 10;
    public static final int REASON_MAX = 500;
    public static final int CLOSING_CONDITION_MAX = 300;

    /** P0/P1 不允许豁免：高危缺陷只能修或顺延（契约 §5 R4）。 */
    private static final Set<String> WAIVE_FORBIDDEN_SEVERITIES = Set.of("P0", "P1");

    private DispositionRules() {
    }

    // ------------------------------------------------------------------ 字段规格化

    /**
     * measure 白名单。大小写与空白都容错（{@code "waive "} → {@code WAIVE}），但值本身不做同义映射：
     * 契约的三个值是英文枚举，前端按钮文案与它们是两回事。
     */
    public static String measure(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!MEASURES.contains(value)) {
            throw DispositionErrors.measureInvalid(value.isEmpty() ? null : value, MEASURES);
        }
        return value;
    }

    /**
     * 处置状态白名单（列表的 {@code status} 过滤参数）。
     *
     * <p>与 measure 不同，这里不做「非法值忽略」的宽容：过滤条件写错就是查错数据，
     * 静默返回空列表会让人以为「没有遗留缺陷」。</p>
     */
    public static String dispositionStatus(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(value)) {
            throw DispositionErrors.statusInvalid(value.isEmpty() ? null : value, STATUSES);
        }
        return value;
    }

    /**
     * 理由：所有 measure 都必填；WAIVE 额外要求 ≥ {@value #WAIVE_REASON_MIN} 字。
     *
     * <p>长度按 {@link String#codePointCount} 算「字」，不按 {@code length()}：中文/emoji 在
     * UTF-16 里是 1–2 个 char，用 {@code length()} 会让「十个汉字」有时只有 9 个 code point——
     * 而人的直觉是数看到的字。</p>
     */
    public static String reason(String raw, String measure) {
        String value = raw == null ? "" : raw.trim();
        int length = value.codePointCount(0, value.length());
        if (length > REASON_MAX) {
            throw DispositionErrors.tooLong("reason", REASON_MAX, length);
        }
        if (WAIVE.equals(measure)) {
            // 空理由也算「太短」：豁免是全流程里唯一一个「不修也能关」的出口，理由为空与理由 3 个字
            // 是同一类问题，用同一个码表达，前端只需要一条提示。
            if (length < WAIVE_REASON_MIN) {
                throw DispositionErrors.waiveReasonTooShort(WAIVE_REASON_MIN, length);
            }
            return value;
        }
        if (value.isEmpty()) {
            throw DispositionErrors.required("reason", "处置理由");
        }
        return value;
    }

    /**
     * 关闭条件：必填（契约 §3 的 closing_condition 是 NOT NULL，且它是「怎么算关掉」的唯一凭据）。
     *
     * <p>WAIVE 的缺失走 {@code WAIVE_CLOSING_REQUIRED}（Lead 裁决 §11 第 4 条）：豁免单没有关闭条件，
     * 事后没人能判断这个缺陷到底算不算处理完，所以它与普通 {@code VALIDATION_FAILED} 分开报。</p>
     */
    public static String closingCondition(String raw, String measure) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            if (WAIVE.equals(measure)) {
                throw DispositionErrors.waiveClosingRequired();
            }
            throw DispositionErrors.required("closingCondition", "关闭条件");
        }
        int length = value.codePointCount(0, value.length());
        if (length > CLOSING_CONDITION_MAX) {
            throw DispositionErrors.tooLong("closingCondition", CLOSING_CONDITION_MAX, length);
        }
        return value;
    }

    /** 截止日：必填。允许过去的日子——「登记时就已逾期」是真实存在的状态（演示数据里就有）。 */
    public static LocalDate dueDate(LocalDate raw) {
        if (raw == null) {
            throw DispositionErrors.dueDateRequired();
        }
        return raw;
    }

    // ------------------------------------------------------------------ R1 版本 / 缺陷前置

    /** R1：只有已发布版本的遗留缺陷才能登记。releaseId 为 null（缺陷没挂版本）视同未发布。 */
    public static void assertReleasePublished(Long releaseId, String releaseStatus) {
        if (releaseId == null || !RELEASE_PUBLISHED.equals(releaseStatus)) {
            throw DispositionErrors.releaseNotPublished(releaseId,
                    releaseStatus == null ? "NONE" : releaseStatus);
        }
    }

    /** R1：缺陷已关闭就没有「遗留」可言。 */
    public static void assertDefectOpen(long defectId, String defectCode, String defectStatus) {
        if (CLOSED.equals(defectStatus)) {
            throw DispositionErrors.defectClosed(defectId, defectCode, defectStatus);
        }
    }

    /** 更新 / 关闭只对 ACTIVE 生效；CLOSED 与 SUPERSEDED 都是只读历史。 */
    public static void assertActive(long dispositionId, String status) {
        if (!ACTIVE.equals(status)) {
            throw DispositionErrors.notActive(dispositionId, status);
        }
    }

    // ------------------------------------------------------------------ R3 顺延

    /** 目标版本的最小观测面：只要 id / code / status，规则不关心发布日期与门禁。 */
    public record ReleaseSnapshot(long id, String code, String status) {
    }

    /**
     * R3：DEFER 必须指向一个「存在的、未发布的、与缺陷当前版本不同」的目标版本。
     *
     * <p>非 DEFER 一律返回 {@code null}：契约里 target_release_id 只对顺延有意义，FIX_NOW/WAIVE
     * 带着目标版本是前端残留字段，落库只会让报表出现「修了但也顺延到某版本」的假象。</p>
     */
    public static Long targetReleaseId(String measure, Long requested, Long currentReleaseId,
                                       ReleaseSnapshot target) {
        if (!DEFER_TO_RELEASE.equals(measure)) {
            return null;
        }
        if (requested == null) {
            throw DispositionErrors.targetReleaseInvalid(null, "MISSING");
        }
        if (target == null) {
            throw DispositionErrors.targetReleaseInvalid(requested, "NOT_FOUND");
        }
        if (requested.equals(currentReleaseId)) {
            throw DispositionErrors.targetReleaseInvalid(requested, "SAME_AS_CURRENT");
        }
        if (RELEASE_PUBLISHED.equals(target.status())) {
            throw DispositionErrors.targetReleaseInvalid(requested, "PUBLISHED");
        }
        return requested;
    }

    // ------------------------------------------------------------------ R4 豁免

    /**
     * R4：P0/P1 不允许豁免。
     *
     * <p>严重级为空按「不可豁免」处理？不——空严重级不是高危，它会被 {@code DefectEntity} 的
     * NOT NULL 挡住，走到这里时一定非空；因此只对 P0/P1 抛 409，其余放行。</p>
     */
    public static void assertWaivable(String measure, String severity) {
        if (!WAIVE.equals(measure)) {
            return;
        }
        String normalised = severity == null ? "" : severity.trim().toUpperCase(Locale.ROOT);
        if (WAIVE_FORBIDDEN_SEVERITIES.contains(normalised)) {
            throw DispositionErrors.waiveForbidden(normalised);
        }
    }

    // ------------------------------------------------------------------ R6 逾期

    /**
     * R6：逾期 = 仍在案且截止日<b>早于</b>今天（当天到期不算逾期）。
     *
     * <p>判定只依赖这三个值，因此列表、汇总、扫描、单测用的是同一行代码——契约 §5 R6 的
     * 「列表上打逾期标记」与「每日扫描催办」如果各写一份，两次判定迟早会差一天。</p>
     */
    public static boolean overdue(String status, LocalDate dueDate, LocalDate today) {
        if (!ACTIVE.equals(status) || dueDate == null || today == null) {
            return false;
        }
        return dueDate.isBefore(today);
    }

    /** 便于把非法 measure 之类回显给前端：不做异常化，只做规范化。 */
    public static String normaliseOrNull(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return MEASURES.contains(value) ? value : null;
    }

    /** 非 400/409 的兜底：调用点不希望把 {@link ApiException} 以外的异常透出成 500。 */
    public static ApiException unexpected(String what) {
        return new ApiException(400, DispositionErrors.VALIDATION_FAILED,
                what + " 不合法", DispositionErrors.map("field", what));
    }
}
