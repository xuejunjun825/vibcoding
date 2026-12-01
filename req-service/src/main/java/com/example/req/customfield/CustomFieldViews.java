package com.example.req.customfield;

import java.util.List;
import java.util.Map;

/**
 * r50 自定义字段的对外视图与请求体（契约 §4）。
 *
 * <p>只有视图类型，没有实体：实体是 JPA 映射（{@code CustomFieldDefEntity} /
 * {@code CustomFieldValueEntity}），对外一律走这里的 record —— 外部契约（字段名、是否必填、
 * 排序）不跟表结构绑在一起，加列不会漏给前端。</p>
 */
public final class CustomFieldViews {

    private CustomFieldViews() {
    }

    /**
     * 一个可选项。
     *
     * <p>{@code value} 是落库值，{@code label} 是页面文案。两者分开是因为演示数据里
     * {@code impact_systems} 的 value 就是 {@code ERP}/{@code WMS}/{@code CRM}（无中文），
     * 而 {@code root_cause_type} 的 label 是「代码缺陷」这类中文——契约 §7 只给了 value 列表，
     * 没给 label，所以 label 缺省时取 value（见 {@code CustomFieldRules#canonicalOptions}）。</p>
     */
    public record Option(String value, String label) {
    }

    /**
     * 定义视图：管理页、生效集、导出表头都用它。
     *
     * <p>{@code required}/{@code enabled} 用 {@code boolean} 而不是 {@code Boolean}：数据库里是
     * NOT NULL，对外没有第三态；缺省就用 false，页面不用为 null 分支。</p>
     */
    public record DefView(Long id, String bizType, String code, String name, String valueType,
                          boolean required, String defaultValue, List<Option> options,
                          Long scopeProjectId, boolean enabled, int sortNo) {
    }

    /** 删除定义的结果：连带删掉多少条值（契约 §4 要求返回 {@code deletedValues}）。 */
    public record DeleteResult(long deletedValues) {
    }

    /**
     * 创建定义（POST /admin/custom-fields）。
     *
     * <p>{@code scopeProjectId} 收的是「项目键」：数字 id（{@code "1091"}）或项目编码
     * （{@code "PRJ-VEN-A"}）都行，由 {@code CustomFieldService#resolveProjectKey} 统一解析成
     * {@code project.id} 再落库。为什么不用 {@code Long}：门禁与前端手里拿到的往往是项目编码
     * （{@code X-Project-Id} 之外的上下文都是编码），若只收数字，调用方得先自己查一次 id，
     * 多一次往返且两边可能各查一遍。空/null = 租户级字段。</p>
     */
    public record DefCommand(String bizType, String code, String name, String valueType,
                             Boolean required, String defaultValue, List<Option> options,
                             String scopeProjectId, Boolean enabled, Integer sortNo) {
    }

    /**
     * 更新定义（PUT /admin/custom-fields/{id}）。
     *
     * <p>可改的是 name/required/defaultValue/options/enabled/sortNo；{@code code}/{@code valueType}/
     * {@code bizType}/{@code scopeProjectId} 也出现在这里<b>不是为了能改</b>，而是为了在请求体里
     * 出现它们时报 R2 的 {@code IMMUTABLE_FIELD_PROPERTY}（而不是安静地忽略，让调用方以为改成功了）。
     * 请求体里没带的属性为 null，表示「本次不改」。</p>
     */
    public record DefUpdate(String name, Boolean required, String defaultValue, List<Option> options,
                            Boolean enabled, Integer sortNo,
                            String code, String valueType, String bizType, String scopeProjectId) {
    }

    /**
     * 全量替换写值（PUT /custom-fields/values）。
     *
     * <p>{@code values} 里没出现的字段视为清空（契约 §4）；值为 null 或空串同样视为清空。</p>
     */
    public record ValuesCommand(Map<String, Object> values) {
    }
}
