package com.example.req.customfield;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 一条自定义字段定义（表 {@code custom_field_def}，V26）。
 *
 * <p>时间戳与操作人列（{@code created_at/updated_at/created_by/updated_by}）<b>不在实体里</b>：
 * 四列都由数据库默认值/ON UPDATE 维护，映射进来只会多一处可写的真相；Hibernate 的
 * {@code ddl-auto=validate} 只校验映射过的列，未映射的列不参与校验。</p>
 *
 * <p>{@code optionsJson} 用 {@code String} + {@code columnDefinition="json"} 映射（与
 * {@code automation_rule.condition_json} 同一手法）：{@code [{value,label}]} 的解析与规范化都在
 * {@link CustomFieldRules} 里做，实体不持有 Jackson 类型。</p>
 */
@Entity
@Table(name = "custom_field_def")
public class CustomFieldDefEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "biz_type", nullable = false, length = 24)
    private String bizType;

    @Column(name = "code", nullable = false, length = 48)
    private String code;

    @Column(name = "name", nullable = false, length = 64)
    private String name;

    @Column(name = "value_type", nullable = false, length = 16)
    private String valueType;

    @Column(name = "required", nullable = false)
    private Boolean required;

    @Column(name = "default_value", length = 512)
    private String defaultValue;

    @Column(name = "options_json", columnDefinition = "json")
    private String optionsJson;

    /** NULL = 租户级字段；非空 = 只在项目内生效（契约 §3.1）。 */
    @Column(name = "scope_project_id")
    private Long scopeProjectId;

    @Column(name = "enabled", nullable = false)
    private Boolean enabled;

    @Column(name = "sort_no", nullable = false)
    private Integer sortNo;

    protected CustomFieldDefEntity() {
    }

    public CustomFieldDefEntity(Long tenantId, String bizType, String code, String name,
                                String valueType) {
        this.tenantId = tenantId;
        this.bizType = bizType;
        this.code = code;
        this.name = name;
        this.valueType = valueType;
        this.required = Boolean.FALSE;
        this.enabled = Boolean.TRUE;
        this.sortNo = 0;
    }

    public Long getId() {
        return id;
    }

    /**
     * 仅供测试与演示夹具回填主键（生产路径一律由 IDENTITY 生成）。
     *
     * <p>与 {@code DeployOrderEntity.setId} 同一手法：单测要构造「已存在的定义」时没有别的入口，
     * 用反射反而让实体结构一改就集体失效。</p>
     */
    public void setId(Long id) {
        this.id = id;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public String getBizType() {
        return bizType;
    }

    public String getCode() {
        return code;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getValueType() {
        return valueType;
    }

    public Boolean getRequired() {
        return required;
    }

    public void setRequired(Boolean required) {
        this.required = required;
    }

    public String getDefaultValue() {
        return defaultValue;
    }

    public void setDefaultValue(String defaultValue) {
        this.defaultValue = defaultValue;
    }

    public String getOptionsJson() {
        return optionsJson;
    }

    public void setOptionsJson(String optionsJson) {
        this.optionsJson = optionsJson;
    }

    public Long getScopeProjectId() {
        return scopeProjectId;
    }

    /** 只在创建时赋值：{@code scope_project_id} 属于不可变属性（契约 §5 R2）。 */
    public void setScopeProjectId(Long scopeProjectId) {
        this.scopeProjectId = scopeProjectId;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Integer getSortNo() {
        return sortNo;
    }

    public void setSortNo(Integer sortNo) {
        this.sortNo = sortNo;
    }
}
