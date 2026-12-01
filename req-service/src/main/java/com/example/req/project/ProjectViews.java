package com.example.req.project;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 项目组（r41）与项目主数据（r49）的请求/响应契约。
 *
 * <p>项目组只服务于一件事：PDR 评审发起时「从名册里挑评审人」。因此四个读字段之外不加任何
 * 派生量（进度、成员数、需求数都不在这里算）——那些是交付域的工作台口径，放进本包会让两个
 * 页面各自维护一份统计，数字必然分叉。</p>
 *
 * <p>成员角色只有五个（{@code PO/PM/DEV/QA/SME}，设计 §4.1）。它是「在项目里担什么角色」，
 * 与 {@code sys_role}（平台 RBAC 角色）无关：同一个人可以是 PRODUCT 角色而在某个项目里是 SME。</p>
 *
 * <p>r49 在同一个文件里补了「项目组 / 产品 / 模块 / 项目-产品」四组契约：它们和项目是同一张
 * 主数据网（组 → 项目 → 产品 → 模块），分成四个文件只会让 {@code ProjectDetail} 与
 * {@code MyProjectView} 各自 import 一遍。原有三个 record 的字段与顺序一律不动，
 * 新字段只做<b>追加</b>（设计 §5「不要改既有接口的既有字段语义；新字段追加在末尾」）。</p>
 */
public final class ProjectViews {

    private ProjectViews() {
    }

    /** 分页外壳：与需求池的 {@code Page} 同形状（items/total/page/size），前端不需要第二套翻页逻辑。 */
    public record Page<T>(List<T> items, long total, int page, int size) {
    }

    /**
     * 项目（列表与详情同形）。
     *
     * <p>r49-g1 追加项目主数据：{@code groupId/groupCode/groupName}（所属项目组）、
     * {@code line}（SELF 自研 / VENDOR 外协）、{@code vendorId/vendorName}（外协厂商，SELF 时为空）、
     * {@code startDate/endDate}（项目起止）。名字而不是 id 的理由与详情页同源：列表一行要显示完，
     * 让前端按 id 回查等于把 N+1 搬到浏览器。旧七个字段顺序不动，新字段只追加在末尾。</p>
     */
    public record ProjectView(long id, String code, String name, Long domainId, Long ownerUserId,
                               String status, LocalDateTime createdAt,
                               Long groupId, String groupCode, String groupName, String line,
                               Long vendorId, String vendorName,
                               LocalDate startDate, LocalDate endDate) {
    }

    /**
     * 新建项目。{@code code} 是租户内唯一短码（uk_project_code），重复 409。
     *
     * <p>r49-g1 追加：{@code groupId} 必须是存在的项目组（否则 400 GROUP_NOT_FOUND）；
     * {@code line} 只允许 SELF/VENDOR（缺失按 SELF，非法 400 INVALID_LINE）；{@code line=VENDOR}
     * 时 {@code vendorId} 必填且必须是启用厂商（400 VENDOR_REQUIRED / VENDOR_NOT_FOUND）；
     * SELF 时 vendorId 被忽略并落库为 NULL；{@code startDate/endDate} 可空，两者都给且
     * start &gt; end → 400 INVALID_DATE_RANGE。</p>
     */
    public record CreateProject(String code, String name, Long domainId, Long ownerUserId,
                                Long groupId, String line, Long vendorId,
                                LocalDate startDate, LocalDate endDate) {

        /** 兼容旧调用（r41 的四个字段）：不绑项目组、自研、无起止日期。 */
        public CreateProject(String code, String name, Long domainId, Long ownerUserId) {
            this(code, name, domainId, ownerUserId, null, null, null, null, null);
        }
    }

    /**
     * 更新项目：所有字段可空，空表示不改（PUT 在本资源上是 patch 语义，见服务层注释）。
     *
     * <p>r49-g1 追加的五个字段同 create 的校验；已绑厂商的项目换成 SELF 会把 vendor_id 置 NULL，
     * 因此「改成自研」不需要先单独清厂商。</p>
     */
    public record UpdateProject(String name, Long ownerUserId, String status,
                                Long groupId, String line, Long vendorId,
                                LocalDate startDate, LocalDate endDate) {

        /** 兼容旧调用（r41 的三个字段）。 */
        public UpdateProject(String name, Long ownerUserId, String status) {
            this(name, ownerUserId, status, null, null, null, null, null);
        }
    }

    /** 成员（带用户名的原因是评审人选择器要直接显示，不让前端再查一次用户表）。 */
    public record MemberView(long id, long projectId, long userId, String username,
                             String roleInProject, boolean active, LocalDateTime joinedAt) {
    }

    /** 新增成员：{@code roleInProject} 缺省 DEV。 */
    public record AddMember(Long userId, String roleInProject) {
    }

    /**
     * 项目详情：{@code members} 之外追加 r49 的四组派生量。
     *
     * <p>{@code groupName / line / vendorName} 是展示用的名字而不是 id——项目切换器要一行显示完，
     * 让前端按 id 回查三张表等于把 N+1 搬到浏览器。{@code productIds} 是该项目<b>已启用</b>的产品
     * 集（{@code project_product.active = 1}），{@code memberCount} 是在册（{@code active = 1}）
     * 成员数：两者都用列表页同一口径的批量查询算出，不在循环里数。</p>
     */
    public record ProjectDetail(ProjectView project, List<MemberView> members,
                                String groupName, String line, String vendorName,
                                List<Long> productIds, long memberCount) {
    }

    // ------------------------------------------------------------------ 项目组

    /** 项目组（列表与详情同形）。{@code projectCount} 是该组下的项目数（只数 ACTIVE 项目）。 */
    public record GroupView(long id, String code, String name, Long ownerUserId, String status,
                            String note, long projectCount, LocalDateTime createdAt) {
    }

    /** 新建项目组：{@code code} 租户内唯一（uk_pg_code），重复 409 DUPLICATE_CODE。 */
    public record CreateGroup(String code, String name, Long ownerUserId, String status,
                              String note) {
    }

    /** 更新项目组：字段可空表示不改。 */
    public record UpdateGroup(String name, Long ownerUserId, String status, String note) {
    }

    // ------------------------------------------------------------------ 产品

    /** 产品（跨项目共享）。{@code moduleCount} 是该产品下模块数。 */
    public record ProductView(long id, String code, String name, Long ownerUserId, String status,
                              String note, long moduleCount, LocalDateTime createdAt) {
    }

    public record CreateProduct(String code, String name, Long ownerUserId, String status,
                                String note) {
    }

    public record UpdateProduct(String name, Long ownerUserId, String status, String note) {
    }

    /** 模块。{@code productId} 非空是契约（模块必须挂产品），只在读方向回显。 */
    public record ModuleView(long id, long productId, String code, String name, int sortNo,
                             String status) {
    }

    /** 新建模块：{@code productId} 必填，缺失 400 PRODUCT_REQUIRED；{@code sortNo} 缺省 0。 */
    public record CreateModule(Long productId, String code, String name, Integer sortNo,
                               String status) {
    }

    /** 更新模块：{@code productId} 不可改（换产品等于换归属，需求上的历史 product_id 会失去解释）。 */
    public record UpdateModule(String name, Integer sortNo, String status) {
    }

    /** 项目 × 产品的全量替换请求：空数组表示「该项目不再启用任何产品」。 */
    public record ProjectProductsRequest(List<Long> productIds) {
    }

    /**
     * 「我参与的项目」：项目切换器的数据源（设计 §4）。
     *
     * <p>{@code memberRole} 是我在该项目里的项目角色（PO/PM/DEV/QA/SME）；管理者不在成员名册里时
     * 回 {@code null}（他是靠 project:manage 全见，不是靠名册）。</p>
     */
    public record MyProjectView(long id, String code, String name, String groupName, String line,
                                String vendorName, String memberRole) {
    }
}
