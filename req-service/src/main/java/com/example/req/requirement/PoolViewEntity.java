package com.example.req.requirement;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * 需求池保存视图（表 {@code pool_view}，迁移 V31）。
 *
 * <p>一行 = 某个用户保存的一组「筛选 + 排序 + 列」。{@code definition} 里存的是<b>规范化后的
 * JSON 文本</b>（{@link PoolViewViews#normalizeDefinition} 的产物，键顺序固定、列白名单已裁剪），
 * 不是原始请求体：读回来再写出去必须逐字节相同，否则「前端改了名字但没动定义」的更新会让
 * 定义悄悄变形，用户下次打开视图就发现筛选条件变了。</p>
 *
 * <p><b>时间戳为什么由应用写</b>：表的默认值与 {@code ON UPDATE CURRENT_TIMESTAMP(3)} 仍然保留
 * （演示重置的裸 SQL 插入靠它），但 ORM 路径显式赋值——插入后 JPA 不会回读数据库生成的列，
 * 若让默认值生效，创建响应里的 {@code createdAt} 就是 {@code null}，前端刚建完视图拿到的对象
 * 与随后 {@code GET} 到的对象字段不一致。应用内写一份、库里兜底一份，两边不冲突。</p>
 *
 * <p><b>{@code @Version} 保留</b>：与仓库其余实体一致，乐观锁让「两个标签页同时改同一个视图」
 * 变成可见的 {@code OptimisticLockException}，而不是后写覆盖先写。迁移里 {@code version INT
 * DEFAULT 0} 与 JPA 的初始版本 0 对齐。</p>
 */
@Entity
@Table(name = "pool_view")
public class PoolViewEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "owner_id", nullable = false)
    private Long ownerId;

    @Column(name = "name", nullable = false, length = 64)
    private String name;

    /** {@code PRIVATE} / {@code SHARED}；隔离规则见 {@link PoolViewService}。 */
    @Column(name = "scope", nullable = false, length = 16)
    private String scope;

    /** 规范化 JSON（§4.2）。TEXT 而非 VARCHAR：列白名单 + 6 个维度 × 4 种写法可以很长。 */
    @Column(name = "definition", nullable = false)
    private String definition;

    /** 仅 PRIVATE 可为真；同一用户至多一条为真（服务层同事务清旧值，§3.2 / R4）。 */
    @Column(name = "is_default", nullable = false)
    private Boolean isDefault = Boolean.FALSE;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private int version;

    protected PoolViewEntity() {
    }

    public PoolViewEntity(long tenantId, long ownerId, String name, String scope, String definition,
                          boolean isDefault) {
        this.tenantId = tenantId;
        this.ownerId = ownerId;
        this.name = name;
        this.scope = scope;
        this.definition = definition;
        this.isDefault = isDefault;
    }

    public boolean isPrivate() {
        return PoolViewService.SCOPE_PRIVATE.equals(scope);
    }

    /**
     * 测试夹具用：模拟「已落库」的行。生产代码里 id 只由数据库生成，本类不暴露任何业务 setter。
     */
    void setId(Long id) {
        this.id = id;
    }

    public Long getId() {
        return id;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public Long getOwnerId() {
        return ownerId;
    }

    public String getName() {
        return name;
    }

    public String getScope() {
        return scope;
    }

    public String getDefinition() {
        return definition;
    }

    public Boolean getIsDefault() {
        return isDefault;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public int getVersion() {
        return version;
    }

    public void setName(String name) {
        this.name = name;
    }

    public void setScope(String scope) {
        this.scope = scope;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }

    public void setDefinition(String definition) {
        this.definition = definition;
    }

    public void setIsDefault(boolean isDefault) {
        this.isDefault = isDefault;
    }
}
