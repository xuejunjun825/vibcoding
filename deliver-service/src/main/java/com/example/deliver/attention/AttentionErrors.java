package com.example.deliver.attention;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.platform.common.error.ApiException;

/**
 * 逾期中心的错误工厂（DESIGN-ATTENTION-CENTER §4 / §5）。
 *
 * <p>与 r55 的 {@code DispositionErrors} 同形：错误码集中一处、detail 一律用
 * {@link LinkedHashMap}（{@code Map.of} 不接受 null，而「这一维不适用」是常态），调用方只写
 * {@code throw AttentionErrors.xxx(...)}。</p>
 *
 * <p><b>为什么非法枚举值必须带 {@code detail.allowed}</b>：契约 §4 要求 {@code type} /
 * {@code groupBy} 非法时 400 的 detail 里有 {@code allowed} 列表。前端拿它直接渲染下拉框，
 * 门禁 S3 也拿它断言「后端说的是这五个类型」，比在错误文案里塞分隔符稳。</p>
 */
public final class AttentionErrors {

    public static final String VALIDATION_FAILED = "VALIDATION_FAILED";
    /** 非 ADMIN / PMO 触发提醒扫描（契约 §4 R5 指定的 code）。 */
    public static final String SCAN_FORBIDDEN = "SCAN_FORBIDDEN";
    public static final String INVALID_PROJECT_HEADER = "INVALID_PROJECT_HEADER";

    private AttentionErrors() {
    }

    /** {@code type} 不在五类之内：400 + {@code detail.allowed}。 */
    public static ApiException typeInvalid(String value, List<String> allowed) {
        return new ApiException(400, VALIDATION_FAILED,
                "type 必须是 " + String.join(" / ", allowed) + " 之一",
                detail("field", "type", "value", value, "allowed", allowed));
    }

    /** {@code groupBy} 不是 USER / DOMAIN：400 + {@code detail.allowed}。 */
    public static ApiException groupByInvalid(String value, List<String> allowed) {
        return new ApiException(400, VALIDATION_FAILED,
                "groupBy 必须是 " + String.join(" / ", allowed) + " 之一",
                detail("field", "groupBy", "value", value, "allowed", allowed));
    }

    /** {@code severity} 计数档（P0–P3 / NONE）：400 + {@code detail.allowed}。 */
    public static ApiException severityInvalid(String value, List<String> allowed) {
        return new ApiException(400, VALIDATION_FAILED,
                "severity 必须是 " + String.join(" / ", allowed) + " 之一",
                detail("field", "severity", "value", value, "allowed", allowed));
    }

    /** 数值型筛选参数（{@code ownerId} / {@code domainId}）不是正整数：400。 */
    public static ApiException idInvalid(String field, String value) {
        return new ApiException(400, VALIDATION_FAILED, field + " 必须是正整数",
                detail("field", field, "value", value));
    }

    /**
     * 工作量视图的区间缺失（契约 §4：{@code from} / {@code to} 必填）。
     *
     * <p>缺省值是「本周一 ~ 本周日」，但缺省由<b>调用方的默认值</b>填，不是由后端猜——所以
     * 这个错误只在参数存在但为空串时出现。</p>
     */
    public static ApiException rangeRequired(String field) {
        return new ApiException(400, VALIDATION_FAILED, field + " 必填（yyyy-MM-dd）",
                detail("field", field));
    }

    /** {@code from > to}：400（契约 §4），detail 回显两个日期便于前端定位。 */
    public static ApiException rangeInverted(LocalDate from, LocalDate to) {
        return new ApiException(400, VALIDATION_FAILED, "from 不能晚于 to",
                detail("field", "from", "from", from == null ? null : from.toString(),
                        "to", to == null ? null : to.toString()));
    }

    /** {@code X-Project-Id} 不是正整数：400（与 req-service 的 {@code ProjectScope} 同码）。 */
    public static ApiException projectHeaderInvalid(String value) {
        return new ApiException(400, INVALID_PROJECT_HEADER, "X-Project-Id 必须是正整数",
                detail("header", "X-Project-Id", "value", value));
    }

    /**
     * 非平台管理员 / PMO 触发扫描：403 {@code SCAN_FORBIDDEN}（契约 §4 R5）。
     *
     * <p>与 r55 的 {@code FORBIDDEN + reason=SCAN_FORBIDDEN} 不同：本契约把 code 直接写成
     * {@code SCAN_FORBIDDEN}，前端与门禁按 code 判定，所以这里以契约为准（偏离已记录）。</p>
     */
    public static ApiException scanForbidden() {
        return new ApiException(403, SCAN_FORBIDDEN,
                "只有平台管理员 / PMO 可以触发逾期提醒扫描",
                detail("reason", SCAN_FORBIDDEN));
    }

    /** detail 用 {@link LinkedHashMap} 并跳过 null 条目（与 r55 同形）。 */
    private static Map<String, Object> detail(Object... keyValues) {
        Map<String, Object> detail = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            if (keyValues[i] != null) {
                detail.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
            }
        }
        return detail;
    }
}
