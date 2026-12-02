package com.example.deliver.defect.disposition;

import java.time.LocalDate;
import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * {@code defect_disposition} 的一行（V32）。
 *
 * <p>{@code active_key} 是数据库<b>生成列</b>，因此映射成只读字段：它是「同一缺陷至多一条 ACTIVE」
 * 这条不变量的物理载体（{@code uk_disp_active}），应用永远不写它。若把它映射成可写列，插入会直接
 * 报 {@code 3105 Generated column ... cannot be written}——这类错误在测试里表现为「登记接口 500」，
 * 而不是规则拒绝，所以刻意在这里标注。</p>
 *
 * <p>写入路径只有 {@code DefectDispositionService}：创建 / 更新 / 关闭 / 缺陷关闭联动自动关闭。
 * 时间戳（created_at / updated_at / closed_at 中前两个）由 DDL 默认值与 ON UPDATE 维护，
 * 与 {@code defect} 表同一手法。</p>
 */
@Entity
@Table(name = "defect_disposition")
public class DefectDispositionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private long tenantId;

    @Column(name = "defect_id", nullable = false)
    private long defectId;

    /** 登记那一刻缺陷所属的版本（契约 §3：release 在登记时复制，不随缺陷漂移）。 */
    @Column(name = "release_id", nullable = false)
    private long releaseId;

    @Column(nullable = false, length = 16)
    private String measure;

    /** 只对 DEFER_TO_RELEASE 有意义；其余 measure 一律 NULL（见 {@code DispositionRules}). */
    @Column(name = "target_release_id")
    private Long targetReleaseId;

    @Column(nullable = false, length = 500)
    private String reason;

    @Column(name = "closing_condition", nullable = false, length = 300)
    private String closingCondition;

    @Column(name = "due_date", nullable = false)
    private LocalDate dueDate;

    @Column(nullable = false, length = 16)
    private String status = DispositionRules.ACTIVE;

    /** 生成列：IF(status='ACTIVE',1,NULL)，只读。 */
    @Column(name = "active_key", insertable = false, updatable = false)
    private Byte activeKey;

    @Column(name = "created_by")
    private Long createdBy;

    @Column(name = "closed_by")
    private Long closedBy;

    @Column(name = "created_at", insertable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", insertable = false, updatable = false)
    private LocalDateTime updatedAt;

    @Column(name = "closed_at")
    private LocalDateTime closedAt;

    @Version
    @Column(nullable = false)
    private int version;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public long getTenantId() {
        return tenantId;
    }

    public void setTenantId(long tenantId) {
        this.tenantId = tenantId;
    }

    public long getDefectId() {
        return defectId;
    }

    public void setDefectId(long defectId) {
        this.defectId = defectId;
    }

    public long getReleaseId() {
        return releaseId;
    }

    public void setReleaseId(long releaseId) {
        this.releaseId = releaseId;
    }

    public String getMeasure() {
        return measure;
    }

    public void setMeasure(String measure) {
        this.measure = measure;
    }

    public Long getTargetReleaseId() {
        return targetReleaseId;
    }

    public void setTargetReleaseId(Long targetReleaseId) {
        this.targetReleaseId = targetReleaseId;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public String getClosingCondition() {
        return closingCondition;
    }

    public void setClosingCondition(String closingCondition) {
        this.closingCondition = closingCondition;
    }

    public LocalDate getDueDate() {
        return dueDate;
    }

    public void setDueDate(LocalDate dueDate) {
        this.dueDate = dueDate;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Byte getActiveKey() {
        return activeKey;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(Long createdBy) {
        this.createdBy = createdBy;
    }

    public Long getClosedBy() {
        return closedBy;
    }

    public void setClosedBy(Long closedBy) {
        this.closedBy = closedBy;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public LocalDateTime getClosedAt() {
        return closedAt;
    }

    public void setClosedAt(LocalDateTime closedAt) {
        this.closedAt = closedAt;
    }

    public int getVersion() {
        return version;
    }

    public void setVersion(int version) {
        this.version = version;
    }
}
