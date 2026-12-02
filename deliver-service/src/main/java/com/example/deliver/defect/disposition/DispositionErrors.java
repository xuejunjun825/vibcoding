package com.example.deliver.defect.disposition;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.platform.common.error.ApiException;

/**
 * 遗留缺陷处置的错误工厂（DESIGN-LEGACY-DEFECT §5 R1–R6）。
 *
 * <p>错误码单独一处：QA 要能区分「版本还没发布」（{@code RELEASE_NOT_PUBLISHED}）、「缺陷已关」
 * （{@code DEFECT_ALREADY_CLOSED}）、「已有一条在案处置」（{@code DISPOSITION_EXISTS}）与
 * 「豁免被严重级拦下」（{@code WAIVE_FORBIDDEN_SEVERITY}）——这四种都是 409，只有 code + detail
 * 能把它们分开。detail 是诊断体而不是契约：值一律用可序列化的标量（id / 枚举 / 日期字符串）。</p>
 */
public final class DispositionErrors {

    public static final String DEFECT_NOT_FOUND = "DEFECT_NOT_FOUND";
    public static final String DEFECT_FORBIDDEN = "DEFECT_FORBIDDEN";
    public static final String DISPOSITION_NOT_FOUND = "DISPOSITION_NOT_FOUND";
    public static final String RELEASE_NOT_PUBLISHED = "RELEASE_NOT_PUBLISHED";
    public static final String DEFECT_ALREADY_CLOSED = "DEFECT_ALREADY_CLOSED";
    public static final String DISPOSITION_EXISTS = "DISPOSITION_EXISTS";
    public static final String DISPOSITION_NOT_ACTIVE = "DISPOSITION_NOT_ACTIVE";
    public static final String TARGET_RELEASE_INVALID = "TARGET_RELEASE_INVALID";
    public static final String WAIVE_FORBIDDEN_SEVERITY = "WAIVE_FORBIDDEN_SEVERITY";
    public static final String WAIVE_REASON_TOO_SHORT = "WAIVE_REASON_TOO_SHORT";
    public static final String WAIVE_CLOSING_REQUIRED = "WAIVE_CLOSING_REQUIRED";
    public static final String VALIDATION_FAILED = "VALIDATION_FAILED";
    public static final String FORBIDDEN = "FORBIDDEN";

    private DispositionErrors() {
    }

    /** 404：缺陷不存在（或不属于本租户）。与「不在你的数据范围」用不同 code 区分。 */
    public static ApiException defectNotFound(long defectId) {
        return new ApiException(404, DEFECT_NOT_FOUND, "缺陷不存在",
                detail("defectId", defectId));
    }

    /**
     * 403：缺陷在本租户内，但不在调用者的数据范围内。
     *
     * <p>与 {@code DefectService.DataScopeGuard} 同形（code {@code FORBIDDEN}），因为前端把这两种
     * 403 当同一件事处理；处置侧多带一个 {@code reason} 便于日志定位。</p>
     */
    public static ApiException defectForbidden(long defectId) {
        return new ApiException(403, FORBIDDEN, "该缺陷不在你的数据范围内",
                detail("defectId", defectId, "reason", "SCOPE"));
    }

    /** 404：处置记录不存在（或不属于本租户）。 */
    public static ApiException dispositionNotFound(long dispositionId) {
        return new ApiException(404, DISPOSITION_NOT_FOUND, "处置记录不存在",
                detail("dispositionId", dispositionId));
    }

    /** R1：只有已发布（PUBLISHED）版本的遗留缺陷才能登记处置。 */
    public static ApiException releaseNotPublished(Long releaseId, String releaseStatus) {
        return new ApiException(409, RELEASE_NOT_PUBLISHED,
                "只有已发布版本的遗留缺陷才能登记处置",
                detail("releaseId", releaseId, "releaseStatus", releaseStatus));
    }

    /** R1：缺陷已关闭，没有「遗留」可言。 */
    public static ApiException defectClosed(long defectId, String defectCode, String defectStatus) {
        return new ApiException(409, DEFECT_ALREADY_CLOSED, "缺陷已关闭，不能登记遗留处置",
                detail("defectId", defectId, "defectCode", defectCode,
                        "defectStatus", defectStatus));
    }

    /** R2：同一缺陷只允许一条在案（ACTIVE）处置。 */
    public static ApiException dispositionExists(long dispositionId) {
        return new ApiException(409, DISPOSITION_EXISTS, "该缺陷已有在案处置",
                detail("dispositionId", dispositionId));
    }

    /** 更新/关闭：只有 ACTIVE 的处置可以改，历史行只读。 */
    public static ApiException notActive(long dispositionId, String status) {
        return new ApiException(409, DISPOSITION_NOT_ACTIVE, "只有在案的处置可以修改或关闭",
                detail("dispositionId", dispositionId, "status", status));
    }

    /** R3：measure 白名单之外。 */
    public static ApiException measureInvalid(String value, List<String> allowed) {
        return new ApiException(400, VALIDATION_FAILED, "measure 只能是 " + String.join("/", allowed),
                detail("field", "measure", "value", value, "allowed", allowed));
    }

    public static ApiException statusInvalid(String value, List<String> allowed) {
        return new ApiException(400, VALIDATION_FAILED, "status 只能是 " + String.join("/", allowed),
                detail("field", "status", "value", value, "allowed", allowed));
    }

    /** R3：DEFER 的目标版本不合法（缺失 / 不存在 / 已发布 / 与当前版本相同）。 */
    public static ApiException targetReleaseInvalid(Long targetReleaseId, String reason) {
        return new ApiException(400, TARGET_RELEASE_INVALID, targetReleaseMessage(reason),
                detail("targetReleaseId", targetReleaseId, "reason", reason));
    }

    private static String targetReleaseMessage(String reason) {
        return switch (reason == null ? "" : reason) {
            case "MISSING" -> "顺延必须指定目标版本";
            case "NOT_FOUND" -> "目标版本不存在";
            case "PUBLISHED" -> "目标版本已发布，顺延只能指向未发布版本";
            case "SAME_AS_CURRENT" -> "目标版本不能是缺陷当前所属版本";
            default -> "目标版本不合法";
        };
    }

    /** R4：P0/P1 不允许豁免。 */
    public static ApiException waiveForbidden(String severity) {
        return new ApiException(409, WAIVE_FORBIDDEN_SEVERITY,
                "P0/P1 缺陷不允许豁免，必须修复或顺延", detail("severity", severity));
    }

    /** 必填文本缺失。 */
    public static ApiException required(String field, String label) {
        return new ApiException(400, VALIDATION_FAILED, label + "不能为空",
                detail("field", field));
    }

    /** 文本超长（reason 500 / closingCondition 300）。 */
    public static ApiException tooLong(String field, int max, int actual) {
        return new ApiException(400, VALIDATION_FAILED, field + " 不能超过 " + max + " 字",
                detail("field", field, "max", max, "actual", actual));
    }

    /** R4：WAIVE 的理由太短——豁免必须留下可复核的书面理由。 */
    public static ApiException waiveReasonTooShort(int min, int actual) {
        return new ApiException(400, WAIVE_REASON_TOO_SHORT,
                "豁免理由至少 " + min + " 字（当前 " + actual + " 字）",
                detail("field", "reason", "min", min, "actual", actual));
    }

    /**
     * R4：WAIVE 缺关闭条件。
     *
     * <p>单独一个码而不是并进 {@code VALIDATION_FAILED}：门禁 S4 要分别断言「理由太短」与
     * 「缺关闭条件」两个分支，前者证明文字门槛，后者证明「豁免必须说明凭什么算关掉」。</p>
     */
    public static ApiException waiveClosingRequired() {
        return new ApiException(400, WAIVE_CLOSING_REQUIRED, "豁免必须写明关闭条件",
                detail("field", "closingCondition"));
    }

    /** 截止日缺失。 */
    public static ApiException dueDateRequired() {
        return new ApiException(400, VALIDATION_FAILED, "截止日期不能为空",
                detail("field", "dueDate"));
    }

    /** 非管理员/PMO 触发提醒扫描（与复盘 {@code reminder-scan} 同口径）。 */
    public static ApiException scanForbidden() {
        return new ApiException(403, FORBIDDEN, "只有平台管理员 / PMO 可以触发逾期提醒扫描",
                detail("reason", "SCAN_FORBIDDEN"));
    }

    /** 请求体缺失。 */
    public static ApiException bodyRequired() {
        return new ApiException(400, VALIDATION_FAILED, "请求体不能为空", Map.of("field", "body"));
    }

    /** detail 用 {@link LinkedHashMap}：{@code Map.of} 不接受 null 值，而「这一维不适用」是常态。 */
    private static Map<String, Object> detail(Object... keyValues) {
        Map<String, Object> detail = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            if (keyValues[i] != null) {
                detail.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
            }
        }
        return detail;
    }

    /** 供规格化后回写 detail（例如逾期日期）。 */
    static Map<String, Object> map(Object... keyValues) {
        return detail(keyValues);
    }

    static String iso(LocalDate date) {
        return date == null ? null : date.toString();
    }
}
