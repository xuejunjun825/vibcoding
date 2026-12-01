package com.example.req.customfield;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

/**
 * {@code custom_field_value} 的读写入口。
 *
 * <p>所有方法都带 {@code tenantId}（隔离口径与租户条件同源，不在服务层另拼一段 WHERE），
 * 并且都以 {@code (bizType, bizId)} 为前缀条件：值的可见性由「业务对象可见」推导，
 * 调用方（{@code RequirementPoolQuery} / {@code RequirementService}）已经做过对象级过滤。
 * 为什么不用 {@code ScopedJdbc} 见 {@link CustomFieldDefRepository} 的类注释。</p>
 */
public interface CustomFieldValueRepository extends JpaRepository<CustomFieldValueEntity, Long> {

    /**
     * 列表/导出的一次批量取值：{@code bizId IN (...)}，禁止 N+1。
     *
     * <p>没有这行的替代方案是逐行回查——20 行一页就是 20 次往返，且每次都要过一遍租户条件。</p>
     */
    List<CustomFieldValueEntity> findByTenantIdAndBizTypeAndBizIdIn(Long tenantId, String bizType,
                                                                   Collection<Long> bizIds);

    List<CustomFieldValueEntity> findByTenantIdAndBizTypeAndBizId(Long tenantId, String bizType,
                                                                 Long bizId);

    Optional<CustomFieldValueEntity> findByTenantIdAndBizTypeAndBizIdAndFieldId(Long tenantId,
                                                                               String bizType,
                                                                               Long bizId,
                                                                               Long fieldId);

    /** 删除定义时级联删值，返回删掉的行数（契约 §4 的 {@code deletedValues}）。 */
    long deleteByTenantIdAndFieldId(Long tenantId, Long fieldId);

    /** 演示数据重置：按业务对象清值（重置脚本按 DELETE_ORDER 清整表，这里是服务层的兜底）。 */
    long deleteByTenantIdAndBizTypeAndBizId(Long tenantId, String bizType, Long bizId);
}
