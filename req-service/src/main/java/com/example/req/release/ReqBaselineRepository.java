package com.example.req.release;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/** `req_baseline` 的查询面；不提供按条件的 UPDATE，改状态只有 {@code markSuperseded} 一条路。 */
public interface ReqBaselineRepository extends JpaRepository<ReqBaselineEntity, Long> {

    List<ReqBaselineEntity> findByTenantIdAndReleaseIdOrderByFrozenAtDescIdDesc(Long tenantId, Long releaseId);

    Optional<ReqBaselineEntity> findFirstByTenantIdAndReleaseIdAndStatusOrderByIdAsc(
            Long tenantId, Long releaseId, String status);

    Optional<ReqBaselineEntity> findByIdAndTenantId(Long id, Long tenantId);

    Optional<ReqBaselineEntity> findByTenantIdAndCode(Long tenantId, String code);

    long countByTenantIdAndReleaseId(Long tenantId, Long releaseId);
}
