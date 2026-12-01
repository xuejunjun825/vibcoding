package com.example.req.release;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Objects;

/**
 * 基线快照行（V24 的 {@code req_baseline_item}），主键 {@code (baseline_id, requirement_id)}。
 *
 * <p>只存重建差异与导出需要的字段：附件、意见、子需求树都不进来（{@code parent_id} 已足够）。
 * 行一旦写入不再更新——重拍是整条基线复制新 id，而不是在这里 UPDATE。</p>
 */
@Entity
@Table(name = "req_baseline_item")
@IdClass(ReqBaselineItemEntity.Key.class)
public class ReqBaselineItemEntity {

    @Id
    @Column(name = "baseline_id", nullable = false)
    private Long baselineId;

    @Id
    @Column(name = "requirement_id", nullable = false)
    private Long requirementId;

    @Column(name = "code", nullable = false, length = 24)
    private String code;

    @Column(name = "type", nullable = false, length = 8)
    private String type;

    @Column(name = "status", nullable = false, length = 24)
    private String status;

    @Column(name = "parent_id")
    private Long parentId;

    @Column(name = "priority", nullable = false, length = 4)
    private String priority;

    @Column(name = "domain_id", nullable = false)
    private Long domainId;

    @Column(name = "owner_user_id")
    private Long ownerUserId;

    @Column(name = "assignee_vendor_id")
    private Long assigneeVendorId;

    @Column(name = "estimate_days", precision = 6, scale = 1)
    private BigDecimal estimateDays;

    @Column(name = "actual_days", precision = 6, scale = 1)
    private BigDecimal actualDays;

    @Column(name = "title", nullable = false, length = 200)
    private String title;

    /** 复合主键；{@code @IdClass} 需要它，序列化仅用于 JPA 缓存键语义。 */
    public record Key(Long baselineId, Long requirementId) implements Serializable {
        public Key {
            Objects.requireNonNull(baselineId);
            Objects.requireNonNull(requirementId);
        }
    }

    public Long getBaselineId() { return baselineId; }
    public void setBaselineId(Long baselineId) { this.baselineId = baselineId; }

    public Long getRequirementId() { return requirementId; }
    public void setRequirementId(Long requirementId) { this.requirementId = requirementId; }

    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public Long getParentId() { return parentId; }
    public void setParentId(Long parentId) { this.parentId = parentId; }

    public String getPriority() { return priority; }
    public void setPriority(String priority) { this.priority = priority; }

    public Long getDomainId() { return domainId; }
    public void setDomainId(Long domainId) { this.domainId = domainId; }

    public Long getOwnerUserId() { return ownerUserId; }
    public void setOwnerUserId(Long ownerUserId) { this.ownerUserId = ownerUserId; }

    public Long getAssigneeVendorId() { return assigneeVendorId; }
    public void setAssigneeVendorId(Long assigneeVendorId) { this.assigneeVendorId = assigneeVendorId; }

    public BigDecimal getEstimateDays() { return estimateDays; }
    public void setEstimateDays(BigDecimal estimateDays) { this.estimateDays = estimateDays; }

    public BigDecimal getActualDays() { return actualDays; }
    public void setActualDays(BigDecimal actualDays) { this.actualDays = actualDays; }

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
}
