package com.example.req.release;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

/** `req_baseline_item` 的查询面；写入只经由 {@code saveAll}（一次事务整批落）。 */
public interface ReqBaselineItemRepository extends JpaRepository<ReqBaselineItemEntity, ReqBaselineItemEntity.Key> {

    List<ReqBaselineItemEntity> findByBaselineIdOrderByRequirementIdAsc(Long baselineId);

    List<ReqBaselineItemEntity> findByBaselineIdInOrderByBaselineIdAscRequirementIdAsc(Collection<Long> baselineIds);
}
