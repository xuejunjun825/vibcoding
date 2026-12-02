package com.example.req.requirement;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

/**
 * {@code pool_view} 仓储。
 *
 * <p>查询方法全部带 {@code tenantId}：租户是隔离的第一维，忘了带就变成跨租户读（§5 R2）。
 * 用 {@code findByTenantIdAndId} 而不是 {@code findById} 让「忘了租户」在编译期就要多写一个参数，
 * 比在服务层补一个 {@code if} 更难漏。</p>
 */
public interface PoolViewRepository extends JpaRepository<PoolViewEntity, Long> {

    Optional<PoolViewEntity> findByTenantIdAndId(Long tenantId, Long id);

    List<PoolViewEntity> findByTenantIdAndOwnerIdOrderByIdAsc(Long tenantId, Long ownerId);

    List<PoolViewEntity> findByTenantIdAndScopeOrderByIdAsc(Long tenantId, String scope);

    List<PoolViewEntity> findByTenantIdOrderByIdAsc(Long tenantId);

    List<PoolViewEntity> findByTenantIdAndOwnerIdAndIsDefaultTrue(Long tenantId, Long ownerId);

    Optional<PoolViewEntity> findByTenantIdAndOwnerIdAndName(Long tenantId, Long ownerId, String name);

    boolean existsByTenantIdAndOwnerIdAndName(Long tenantId, Long ownerId, String name);

    /**
     * 取该用户当前的默认视图并加行锁。
     *
     * <p>「设默认 / 取消默认」是读旧默认 → 清旧默认 → 写新默认三步。没有锁时两个并发请求可能
     * 各自读到「旧的 A」而把 B 和自己都写成默认（R4 被破坏）；锁住属主这一行把三步串起来。
     * 用 PESSIMISTIC_WRITE 而不是先删后插：清空再建会让 {@code id} 变化，前端持有的默认视图 id
     * 会突然失效。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from PoolViewEntity v where v.tenantId = :tenantId and v.ownerId = :ownerId"
            + " and v.isDefault = true")
    List<PoolViewEntity> lockDefaults(@Param("tenantId") Long tenantId, @Param("ownerId") Long ownerId);
}
