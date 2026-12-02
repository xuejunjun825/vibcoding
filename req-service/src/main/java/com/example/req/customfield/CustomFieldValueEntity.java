package com.example.req.customfield;

import java.math.BigDecimal;
import java.time.LocalDate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 一条自定义字段值（表 {@code custom_field_value}，V26）。
 *
 * <p>四列按 {@link CustomFieldRules#columnOf(String)} 只填一列：{@code NUMBER → value_number}、
 * {@code DATE → value_date}、{@code MULTI_SELECT → value_json}、其余 {@code → value_text}。
 * 未用到的三列保持 NULL，读时按同一映射反解——不解析 JSON 就能做范围筛选。</p>
 *
 * <p>{@code updated_at} 由数据库 ON UPDATE 维护，不映射（见 {@code CustomFieldDefEntity} 的说明）。</p>
 */
@Entity
@Table(name = "custom_field_value")
public class CustomFieldValueEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "field_id", nullable = false)
    private Long fieldId;

    @Column(name = "biz_type", nullable = false, length = 24)
    private String bizType;

    @Column(name = "biz_id", nullable = false)
    private Long bizId;

    @Column(name = "value_text", length = 1024)
    private String valueText;

    @Column(name = "value_number", precision = 18, scale = 4)
    private BigDecimal valueNumber;

    @Column(name = "value_date")
    private LocalDate valueDate;

    @Column(name = "value_json", columnDefinition = "json")
    private String valueJson;

    protected CustomFieldValueEntity() {
    }

    public CustomFieldValueEntity(Long tenantId, Long fieldId, String bizType, Long bizId) {
        this.tenantId = tenantId;
        this.fieldId = fieldId;
        this.bizType = bizType;
        this.bizId = bizId;
    }

    /** 清空四列：全量替换写值时先清再按类型落一列，避免旧类型的残留列继续可读。 */
    public void clearValue() {
        this.valueText = null;
        this.valueNumber = null;
        this.valueDate = null;
        this.valueJson = null;
    }

    public Long getId() {
        return id;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public Long getFieldId() {
        return fieldId;
    }

    public String getBizType() {
        return bizType;
    }

    public Long getBizId() {
        return bizId;
    }

    public String getValueText() {
        return valueText;
    }

    public void setValueText(String valueText) {
        this.valueText = valueText;
    }

    public BigDecimal getValueNumber() {
        return valueNumber;
    }

    public void setValueNumber(BigDecimal valueNumber) {
        this.valueNumber = valueNumber;
    }

    public LocalDate getValueDate() {
        return valueDate;
    }

    public void setValueDate(LocalDate valueDate) {
        this.valueDate = valueDate;
    }

    public String getValueJson() {
        return valueJson;
    }

    public void setValueJson(String valueJson) {
        this.valueJson = valueJson;
    }
}
