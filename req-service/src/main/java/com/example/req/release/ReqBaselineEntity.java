package com.example.req.release;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 一次冻结的元数据（V24 的 {@code req_baseline}）。
 *
 * <p>不变量（契约 §3.3）：ACTIVE 行的内容与 {@code contentHash} 写入后不可改——本类没有
 * 「改 content_hash / member_count / total_estimate_days」的写路径，重拍只会新建一行并把旧行
 * 的 {@code status} 改成 SUPERSEDED。{@code memberCount} / {@code totalEstimateDays} 由
 * {@code ReqBaselineService} 在插入前按 items 算一次，门禁再逐条核对一次。</p>
 */
@Entity
@Table(name = "req_baseline")
public class ReqBaselineEntity {

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_SUPERSEDED = "SUPERSEDED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "release_id", nullable = false)
    private Long releaseId;

    @Column(name = "code", nullable = false, length = 32)
    private String code;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "frozen_at", nullable = false)
    private LocalDateTime frozenAt;

    @Column(name = "member_count", nullable = false)
    private Integer memberCount;

    @Column(name = "total_estimate_days", nullable = false, precision = 10, scale = 2)
    private BigDecimal totalEstimateDays;

    @Column(name = "content_hash", nullable = false, length = 64)
    private String contentHash;

    @Column(name = "note", length = 500)
    private String note;

    @Column(name = "created_by")
    private Long createdBy;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }

    public Long getReleaseId() { return releaseId; }
    public void setReleaseId(Long releaseId) { this.releaseId = releaseId; }

    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public LocalDateTime getFrozenAt() { return frozenAt; }
    public void setFrozenAt(LocalDateTime frozenAt) { this.frozenAt = frozenAt; }

    public Integer getMemberCount() { return memberCount; }
    public void setMemberCount(Integer memberCount) { this.memberCount = memberCount; }

    public BigDecimal getTotalEstimateDays() { return totalEstimateDays; }
    public void setTotalEstimateDays(BigDecimal totalEstimateDays) { this.totalEstimateDays = totalEstimateDays; }

    public String getContentHash() { return contentHash; }
    public void setContentHash(String contentHash) { this.contentHash = contentHash; }

    public String getNote() { return note; }
    public void setNote(String note) { this.note = note; }

    public Long getCreatedBy() { return createdBy; }
    public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
