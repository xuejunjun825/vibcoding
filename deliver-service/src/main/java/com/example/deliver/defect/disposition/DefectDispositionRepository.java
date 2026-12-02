package com.example.deliver.defect.disposition;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

/**
 * {@code defect_disposition} 的仓库。
 *
 * <p>只放「按缺陷 / 状态取行」的小查询；列表与汇总是跨表读（缺陷 + 版本 + 目标版本 code），
 * 走 {@code LegacyDefectReadModel} 的 {@code ScopedJdbc}，不在 JPA 里手写 JPQL 拼 join——
 * 数据范围收窄只有 SQL 里那一处 {@code /*scope:d*}{@code /} 标记能保证。</p>
 */
public interface DefectDispositionRepository
        extends JpaRepository<DefectDispositionEntity, Long> {

    /** 历史（含 CLOSED / SUPERSEDED），新的在前。 */
    List<DefectDispositionEntity> findByTenantIdAndDefectIdOrderByIdDesc(long tenantId,
                                                                         long defectId);

    /** 在案处置：契约 §5 R2 的唯一性下最多一行。 */
    Optional<DefectDispositionEntity> findFirstByTenantIdAndDefectIdAndStatusOrderByIdDesc(
            long tenantId, long defectId, String status);

    /** 逾期扫描的候选集：本租户 + ACTIVE + 截止日早于今天。 */
    List<DefectDispositionEntity> findByTenantIdAndStatusAndDueDateBefore(long tenantId,
                                                                          String status,
                                                                          LocalDate today);

    Optional<DefectDispositionEntity> findByIdAndTenantId(long id, long tenantId);

    long countByTenantIdAndStatus(long tenantId, String status);
}
