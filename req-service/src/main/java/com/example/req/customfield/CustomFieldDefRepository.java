package com.example.req.customfield;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * {@code custom_field_def} 的读写入口。
 *
 * <p>为什么用 Spring Data JPA 而不是直连 SQL：{@code scripts/tests/lint.sh} 的 L9 只允许
 * {@code ScopedJdbc} 与已知白名单出现 {@code JdbcTemplate}，而这两张表<b>没有</b>域/厂商/组织列，
 * 注册进 {@code ScopeSql} 只能落 {@code TableSpec.NONE} —— 那会让 SELF 档（{@code SUB_BUSINESS}）
 * 读到 {@code 1 = 0}，把字段表单一并挡掉（见 {@code ScopeSql} 的 fail-closed 分支）。r49 的
 * {@code project/} 提供了另一条既有做法：写走 JPA，隔离列在方法名里显式带上 {@code tenantId}。
 * 这里沿用后者，租户边界由每个方法名的 {@code TenantId} 条件保证。</p>
 *
 * <p>没有「按项目生效」的派生查询：定义表很小（演示数据 4 行），按 bizType 全取后在
 * {@link CustomFieldRules#mergeEffective} 里筛，比给每个组合各写一条 SQL 更难写错。</p>
 */
public interface CustomFieldDefRepository extends JpaRepository<CustomFieldDefEntity, Long> {

    Optional<CustomFieldDefEntity> findByIdAndTenantId(Long id, Long tenantId);

    List<CustomFieldDefEntity> findByTenantIdAndBizTypeOrderBySortNoAscIdAsc(Long tenantId,
                                                                            String bizType);

    /**
     * 租户下全部定义（不限业务对象），管理页「全部」视图用。
     *
     * <p>为什么不让 {@code bizType = null} 走上面那条：JPQL 里 {@code biz_type = null} 恒为
     * unknown，会静默返回空列表——参数少传一个就变成「什么都没有」，比报错更难查。</p>
     */
    List<CustomFieldDefEntity> findByTenantIdOrderByBizTypeAscSortNoAscIdAsc(Long tenantId);

    /** R1 的唯一性判定（租户级）：同一业务对象下同级 code 不能重复。 */
    boolean existsByTenantIdAndBizTypeAndCodeAndScopeProjectIdIsNull(Long tenantId, String bizType,
                                                                    String code);

    /** R1 的唯一性判定（项目级）。 */
    boolean existsByTenantIdAndBizTypeAndCodeAndScopeProjectId(Long tenantId, String bizType,
                                                               String code, Long scopeProjectId);

    /**
     * 值 → 定义 的批量反查（列表/导出的 {@code {code: value}} 需要 code，不能只拿 field_id）。
     *
     * <p>一条 {@code IN}：与 {@code RequirementProjectRefQuery#forRequirements} 同一手法，
     * 100 行的页面不做 100 次回查。</p>
     */
    @Query("select d from CustomFieldDefEntity d where d.tenantId = :tenantId and d.id in :ids")
    List<CustomFieldDefEntity> findAllByTenantIdAndIdIn(@Param("tenantId") Long tenantId,
                                                        @Param("ids") List<Long> ids);
}
