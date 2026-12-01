package com.example.req.customfield;

import java.util.List;
import java.util.Map;

import com.example.platform.common.error.ApiException;

/**
 * r50 自定义字段域的错误码（契约 §5）。
 *
 * <p>与 {@code RequirementErrors} 同一手法：码是稳定契约（QA 与前端按码分支），消息是给人看的
 * 中文，{@code detail} 带定位信息（哪个字段、哪个值、期望什么）。控制器不自己拼错误 JSON，
 * 统一由 {@code ApiExceptionHandler} 渲染成 {@code {code, message, detail}}。</p>
 *
 * <p>为什么错误码常量集中在这里而不是散在服务里：契约 §5 把它们逐条列了出来，集中一处才能
 * 一眼核对「12 个码都落地了」，测试也按同一份常量断言。</p>
 */
public final class CustomFieldErrors {

    public static final String INVALID_BIZ_TYPE = "INVALID_BIZ_TYPE";
    public static final String INVALID_FIELD_TYPE = "INVALID_FIELD_TYPE";
    public static final String INVALID_OPTIONS = "INVALID_OPTIONS";
    public static final String INVALID_FIELD_CODE = "INVALID_FIELD_CODE";
    public static final String DUPLICATE_FIELD_CODE = "DUPLICATE_FIELD_CODE";
    public static final String IMMUTABLE_FIELD_PROPERTY = "IMMUTABLE_FIELD_PROPERTY";
    public static final String FIELD_REQUIRED = "FIELD_REQUIRED";
    public static final String FIELD_TYPE_MISMATCH = "FIELD_TYPE_MISMATCH";
    public static final String FIELD_OPTION_INVALID = "FIELD_OPTION_INVALID";
    public static final String FIELD_USER_NOT_FOUND = "FIELD_USER_NOT_FOUND";
    public static final String FIELD_DISABLED = "FIELD_DISABLED";
    public static final String FIELD_NOT_FOUND = "FIELD_NOT_FOUND";

    private CustomFieldErrors() {
    }

    public static ApiException invalidBizType(String bizType) {
        return new ApiException(400, INVALID_BIZ_TYPE,
                "不支持的业务对象类型：" + bizType,
                Map.of("bizType", String.valueOf(bizType),
                        "allowed", List.copyOf(CustomFieldRules.BIZ_TYPES)));
    }

    public static ApiException invalidFieldType(String valueType) {
        return new ApiException(400, INVALID_FIELD_TYPE,
                "不支持的字段类型：" + valueType,
                Map.of("valueType", String.valueOf(valueType),
                        "allowed", List.copyOf(CustomFieldRules.VALUE_TYPES)));
    }

    public static ApiException invalidOptions(String reason) {
        return new ApiException(400, INVALID_OPTIONS, "字段选项不合法：" + reason,
                Map.of("reason", reason));
    }

    public static ApiException invalidFieldCode(String code) {
        return new ApiException(400, INVALID_FIELD_CODE,
                "字段编码不合法：" + code + "（要求 " + CustomFieldRules.CODE_PATTERN.pattern() + "）",
                Map.of("code", String.valueOf(code),
                        "pattern", CustomFieldRules.CODE_PATTERN.pattern()));
    }

    public static ApiException duplicateFieldCode(String code, String bizType, Long scopeProjectId) {
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        detail.put("code", code);
        detail.put("bizType", bizType);
        detail.put("scopeProjectId", scopeProjectId);
        return new ApiException(409, DUPLICATE_FIELD_CODE,
                "同一业务对象下字段编码已存在：" + code, detail);
    }

    public static ApiException immutableProperty(List<String> properties) {
        return new ApiException(400, IMMUTABLE_FIELD_PROPERTY,
                "字段的编码/类型/业务对象/作用域创建后不可修改：" + String.join(",", properties),
                Map.of("fields", List.copyOf(properties)));
    }

    public static ApiException fieldRequired(String code, String name) {
        return new ApiException(400, FIELD_REQUIRED,
                "必填自定义字段为空：" + name + "（" + code + "）",
                Map.of("fieldCode", code, "fieldName", name));
    }

    public static ApiException fieldTypeMismatch(String code, String expected, Object actual) {
        return new ApiException(400, FIELD_TYPE_MISMATCH,
                "自定义字段值类型不符：" + code + " 期望 " + expected,
                Map.of("fieldCode", code, "expected", expected, "actual", String.valueOf(actual)));
    }

    public static ApiException fieldOptionInvalid(String code, Object value, List<String> options) {
        return new ApiException(400, FIELD_OPTION_INVALID,
                "自定义字段值不在可选项内：" + code,
                Map.of("fieldCode", code, "value", String.valueOf(value),
                        "options", List.copyOf(options)));
    }

    public static ApiException fieldUserNotFound(String code, Object userId) {
        return new ApiException(400, FIELD_USER_NOT_FOUND,
                "自定义字段填写的用户不存在：" + userId,
                Map.of("fieldCode", code, "userId", String.valueOf(userId)));
    }

    public static ApiException fieldDisabled(String code) {
        return new ApiException(400, FIELD_DISABLED,
                "自定义字段已停用：" + code, Map.of("fieldCode", code));
    }

    /** 按定义 id 找不到定义（管理员改/删一条不存在的定义）。 */
    public static ApiException fieldNotFound(Long id) {
        return new ApiException(404, FIELD_NOT_FOUND,
                "自定义字段不存在或不可见", Map.of("id", String.valueOf(id)));
    }

    /**
     * 筛选里用了未定义的字段编码。
     *
     * <p>契约 §4 明确这条是 <b>400</b>（不是 404）：筛选参数写错属于请求格式错误，页面要提示
     * 「不存在的筛选字段」而不是「资源不存在」。与按 id 找不到定义的 404 分开，{@code detail.where}
     * 让两种场景在同一条码下仍可区分。</p>
     */
    public static ApiException fieldNotFoundForFilter(String code, String bizType) {
        return new ApiException(400, FIELD_NOT_FOUND,
                "筛选使用了未定义的自定义字段：" + code,
                Map.of("fieldCode", code, "bizType", bizType, "where", "filter"));
    }

    /** 值挂在不存在（或跨租户不可见）的业务对象上。 */
    public static ApiException bizObjectNotFound(String bizType, Long bizId) {
        return new ApiException(404, "NOT_FOUND",
                "业务对象不存在或不可见：" + bizType + "#" + bizId,
                Map.of("bizType", bizType, "bizId", String.valueOf(bizId)));
    }

    /** 契约没有专用码的入参问题（缺名称、项目不存在等），沿用仓库既有的 400 VALIDATION_FAILED。 */
    public static ApiException validation(String message, Map<String, Object> detail) {
        return new ApiException(400, "VALIDATION_FAILED", message, detail);
    }
}
