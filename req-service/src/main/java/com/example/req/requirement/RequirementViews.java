package com.example.req.requirement;

import com.example.req.pdr.PdrViews;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import com.example.req.release.FlowChainViews;
import com.example.req.release.ReleaseLevel;

/** 需求对外视图（记录型 DTO，Controller 直接序列化）。 */
public final class RequirementViews {

    private RequirementViews() {
    }

    /** 父需求人天/完成度汇总，父与子共用同一算法。 */
    public record Rollup(long childCount, long doneCount, BigDecimal estimateDays,
                         BigDecimal actualDays, int progressPercent) {
        public static final Rollup EMPTY = new Rollup(0, 0, BigDecimal.ZERO, BigDecimal.ZERO, 0);
    }

    public record Child(long id, String code, String type, String status, String title,
                        Long ownerUserId, BigDecimal estimateDays, BigDecimal actualDays) {
    }

    /**
     * 详情里的「能否拆解」前置信息：只描述类型/状态，不含权限（权限由前端 can('req:split') 另判）。
     * {@link #from} 是 409 与详情共用的唯一映射点，保证 reason 与错误 message 逐字一致。
     */
    public record DecomposeGate(boolean allowed, String reason, String parentStatus, Object required) {
        public static DecomposeGate from(RequirementRules.ParentGate gate, String parentStatus) {
            if (gate == null) {
                return new DecomposeGate(false, null, parentStatus, null);
            }
            return new DecomposeGate(gate.allowed(), gate.message(), parentStatus, gate.required());
        }
    }

    /** 列表/详情共用的主档字段。 */
    public record View(Long id, String code, String type, String status, String priority, String title,
                       String description, Long parentId, String parentCode, Long domainId,
                       Long originOrgId, Long ownerUserId, Long ownerVendorId, Long assigneeVendorId,
                       Long releaseId, BigDecimal estimateDays, BigDecimal actualDays, String mrUrl,
                       LocalDate expectedDeliveryDate, LocalDate planStartDate, LocalDate planEndDate,
                       LocalDateTime closedAt, LocalDateTime updatedAt,
                       Rollup rollup, List<String> allowedActions, Map<String, Object> permissions,
                       Long projectId, DecomposeGate decomposeGate,
                       /*
                        * r47 需求池运营：跟单热度。两个字段放在 View 上、由
                        * RequirementFollowQuery 统一批量查，列表（RequirementPoolQuery）与详情
                        * （RequirementService.toView）必须走同一个来源——r27 的教训正是「列表加了、
                        * 详情忘了」，同一需求两个页面显示不同的热度/「我也需要」状态。
                        *
                        * followCount 含自己；followedByMe 由调用者视角算出（系统作用域恒 false）。
                        */
                       long followCount, boolean followedByMe,
                       /*
                        * r47 需求池运营/合并：合并后的可追溯信息。close_reason 与 merged_into_id 是
                        * V23 新增的两列，详情与列表都要能读到——门禁 P3-1 与前端「已并入 X」提示都
                        * 依赖 detail.view 上的这两个字段，只落库不回读等于运营看不到合并去向。
                        */
                       String closeReason, Long mergedIntoId,
                       /*
                        * r49 四级项目模型：需求挂到「项目 / 产品 / 模块」。七个字段成对出现
                        * （id + 展示名），四个出口（列表/详情/导出/版本详情）必须同源，
                        * 由 RequirementProjectRefQuery 的同一句 SQL 批量填充——名字不在这里回查，
                        * 否则四个出口各写一段 JOIN，改了展示口径就会漏一处。
                        *
                        * 历史需求三对全为 null（V25 之前没有这些列）。
                        */
                       String projectCode, String projectName,
                       Long productId, String productName,
                       Long moduleId, String moduleName,
                       /*
                        * r53 迭代挂载：需求当前所属迭代（id + 展示名）。与项目三对字段同一手法，
                        * 四个出口（列表/详情/导出）同源——列表由 RequirementPoolQuery 的
                        * LEFT JOIN sprint 一次取回，详情由 RequirementSprintQuery 单条回查；
                        * 未入迭代时两列都为 null。
                        */
                       Long sprintId, String sprintName,
                       /*
                        * r50 自定义字段：{@code {code: value}}，按生效字段的 sortNo 排列。
                        *
                        * 四个出口（列表/详情/导出/GET /custom-fields/values）必须逐字一致（契约 §5 R8），
                        * 所以值统一由 CustomFieldQuery.valuesByBizIds 批量取、同一个 decode 产出；
                        * 列表一次 IN 查询，禁止逐行回查（100 行 = 100 次往返）。
                        *
                        * 没有字段的租户/对象得到空 Map 而不是 null：前端与导出都不必分支。
                        */
                       Map<String, Object> customFields,
                       /* tags 必须是最后一个参数：lint L22 静态锁住「构造器签名以必填 List<TagView> tags 收尾」，
                        * tags 一旦被默认成空表或改成可选，详情就会静默丢标签（r39 Q-1 的原始缺陷）。 */
                       List<TagView> tags) {

        /*
         * 只有一个构造器，`tags` 是必填参数（r39 Q-1）。
         *
         * 原来还有一个把 tags 默认成 List.of() 的兼容构造器，结果详情路径（RequirementService.toView）
         * 每次都拿到空标签：列表有「大需求」chip、详情没有，用户看到的是两个不同的需求
         * （AC-14 §9.2 要求列表与详情同源）。删掉兼容构造器后，「忘记传标签」从运行期静默丢数据
         * 变成编译错误——新增调用点无法再悄悄丢掉标签。lint L22 静态锁住这条。
         */
    }

    /** 需求标签（r39）：{@code source} 区分人工打标与规则打标，前端据此给出不同样式。 */
    public record TagView(String tag, String source) {
    }

    /**
     * 详情顶层下发的可编辑性规则：只描述「字段 → 原因」，不重复决策。
     *
     * <p>三个数组（{@code editableFields}/{@code changeRequiredFields}/{@code lockedFields}）互斥且
     * 并集恰好 11 个字段，数组本身已表明决策，故元素只留 {@code field + reasonCode}；顺序与
     * contract 的 {@code RequirementEditability.FIELDS} 一致，前端无需再排序。</p>
     */
    public record FieldRule(String field, String reasonCode) {
    }

    /**
     * 详情响应：{@code View} 供列表批量复用，域集合与 Sonar 键只在详情按需装配
     * （放进 {@code View} 会让列表逐行多查一次域关系）。
     */
    public record Detail(View view, List<Child> children, List<String> allowedActions,
                         Map<String, Object> permissions,
                         List<FieldRule> editableFields,
                         List<FieldRule> changeRequiredFields,
                         List<FieldRule> lockedFields,
                         List<Long> domainIds,
                         String sonarProjectKey,
                         WbsEstimateViews.EstimateView estimate,
                         PdrViews.ReviewDetail pdrReview) {
    }

    /** 提交评估 201 响应（{@code instanceId} 供前端直接跳审批单）。 */
    public record EstimateCreated(long instanceId, String status,
                                  WbsEstimateViews.EstimateView estimate) {
    }

    public record Created(long id, String code, String type, String status,
                          List<String> allowedActions) {
    }

    public record TransitionResult(long id, String status, List<String> allowedActions) {
    }

    /**
     * 需求挂载/移出迭代的返回（r53）：只回 id + 迭代 id/名字 + 变更前后，前端据此就地更新列表行。
     *
     * <p>{@code sprintId} 为 null 表示已移出迭代（{@code PUT .../sprint {"sprintId": null}}），
     * 这是合法结果而不是错误——移出与挂入是同一个动作码 {@code req.action.sprint_assign} 的两面。</p>
     */
    public record SprintAssignResult(long id, Long sprintId, String sprintName,
                                     Long previousSprintId) {
    }

    public record Page<T>(List<T> items, long total, int page, int size) {
    }

    public record ReleaseStats(long total, long done, BigDecimal estimateDays, BigDecimal actualDays) {
    }

    public record ParentGroup(Long parentId, String parentCode, String parentTitle,
                              long childCount, long doneCount) {
    }

    /**
     * 版本详情（r30 起还带分级、逐级审批与四段链路）。
     *
     * <p>为什么把 {@code flowChain / approvalLevels / rejected*} 直接挂在这个既有记录上，
     * 而不是另开 {@code GET /releases/{id}/flow}：AC-8 要求「一次 GET 版本详情拿全」，
     * 另开接口会让前端出现两个 loading 态，也让「详情与链路来自不同时刻」成为可能
     * （面板显示 PASS、审批却已因链路过期被驳回）。</p>
     *
     * <p>{@code activeInstanceId} 只指向<b>在途</b>实例；驳回后它为 null，但
     * {@code approvalLevels} 仍是最后一次实例的投影（AC-3 要看到“被哪一级驳回”）。</p>
     */
    public record ReleaseDetail(ReleaseView release, List<View> requirements,
                                List<ParentGroup> groups, ReleaseStats stats, List<View> riskItems,
                                List<MilestoneView> milestones,
                                Long activeInstanceId,
                                List<FlowChainViews.ApprovalLevel> approvalLevels,
                                FlowChainViews.FlowChain flowChain,
                                String rejectedNodeKey, String rejectedNodeName, Long rejectedBy,
                                LocalDateTime rejectedAt, String rejectReason) {
    }

    /**
     * 版本行：等级与两个必填项跟着行一起返回（列表/详情/PATCH 三处同源）。
     *
     * <p>{@code releaseLevelLabel} 由后端给中文（AC-5「中文标签由后端统一」），
     * 前端不再维护等级字典；{@code emergencyReason/previousDeployOrderCode} 恒返回，
     * 由前端按等级决定是否展示，避免「字段缺失」与「值为空」两种空在组件里要写两套分支。</p>
     */
    public record ReleaseView(Long id, String code, String name, Long domainId, String status,
                              LocalDate startDate, LocalDate endDate, LocalDate plannedReleaseDate,
                              String gateMode, LocalDateTime lockedAt, LocalDateTime releasedAt,
                              List<String> allowedActions,
                              String releaseLevel, String releaseLevelLabel,
                              String emergencyReason, String previousDeployOrderCode,
                              boolean interconnect) {

        /** 老调用点兼容：不带等级字段时按常规发布展示。 */
        public ReleaseView(Long id, String code, String name, Long domainId, String status,
                           LocalDate startDate, LocalDate endDate, LocalDate plannedReleaseDate,
                           String gateMode, LocalDateTime lockedAt, LocalDateTime releasedAt,
                           List<String> allowedActions) {
            this(id, code, name, domainId, status, startDate, endDate, plannedReleaseDate, gateMode,
                    lockedAt, releasedAt, allowedActions, ReleaseLevel.NORMAL,
                    ReleaseLevel.label(ReleaseLevel.NORMAL), null, null, false);
        }

        /** r52 兼容：没有 interconnect 列的调用点（列表原生 SQL 之外的旧构造）默认不要求联调。 */
        public ReleaseView(Long id, String code, String name, Long domainId, String status,
                           LocalDate startDate, LocalDate endDate, LocalDate plannedReleaseDate,
                           String gateMode, LocalDateTime lockedAt, LocalDateTime releasedAt,
                           List<String> allowedActions, String releaseLevel, String releaseLevelLabel,
                           String emergencyReason, String previousDeployOrderCode) {
            this(id, code, name, domainId, status, startDate, endDate, plannedReleaseDate, gateMode,
                    lockedAt, releasedAt, allowedActions, releaseLevel, releaseLevelLabel,
                    emergencyReason, previousDeployOrderCode, false);
        }
    }

    public record MilestoneView(Long id, String name, LocalDate plannedDate, String status) {
    }

    public record QuickTest(long executionId, String result) {
    }
}
