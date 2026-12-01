package com.example.req.customfield;

/**
 * 「这个业务对象存在、且当前用户看得见」的判定端口（契约 §5 R7）。
 *
 * <p>为什么是接口而不是直接查表：自定义字段要被六种业务对象复用，而它们的可见性规则各不相同
 * （需求的可见性由数据范围 + 项目成员决定，缺陷/任务各自还有自己的规则）。把判定抽成端口后，
 * {@code customfield} 包不反过来依赖 {@code requirement} 包——那样 {@code RequirementService}
 * 与 {@code CustomFieldService} 会互相 import，形成包级循环，日后谁想拆模块都要先解这个结。</p>
 */
public interface CustomFieldBizGuard {

    /**
     * 对象必须存在且可见；不存在（含跨租户）→ 404。
     *
     * <p>为什么 404 而不是 403：与 {@code RequirementService.requireVisible} 同口径——
     * 「不可见」与「不存在」对调用方必须不可区分，否则 id 探测就能枚举别人的数据。</p>
     */
    void requireVisible(String bizType, Long bizId);

    /**
     * 对象所属项目（用于解析项目级生效字段）；没有项目维度时返回 {@code null}。
     */
    Long projectOf(String bizType, Long bizId);
}
