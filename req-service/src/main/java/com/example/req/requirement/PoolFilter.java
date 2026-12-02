package com.example.req.requirement;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

import com.example.req.customfield.CustomFieldFilters;

/**
 * 需求池筛选条件（AC-11 的 8 个筛选项 + 类型 Tab + 分页）。
 *
 * @param type      BUS/PDR/RD，null 表示全部
 * @param view      agg（父需求聚合）/ flat（平铺）；两者使用完全相同的 WHERE 与排序
 * @param overdue   true 只返回 plan_end_date 已过且未完成的需求
 * @param projectId r49 项目筛选（四级项目模型），null 表示不按项目筛
 * @param productId r49 产品筛选
 * @param moduleId  r49 模块筛选
 * @param customFilters r50 自定义字段筛选（{@code cf_<code>} 已解析成「字段 + 运算符 + 值」）
 * @param sprintId  r53 迭代筛选（{@code GET /requirements?sprintId=}），null 表示不按迭代筛；
 *                  与类型/状态/域/厂商/项目正交
 * @param conditions r54 多值/运算符条件（{@code status=A,B} / {@code priority__ne=P0} /
 *                  {@code __isnull=false}）；与上面六个单值分量 AND 叠加，不互相覆盖（§5 R5）
 * @param sortBy    r54 排序字段（白名单见 {@link PoolQueryParser#SORTABLE}）；默认 {@code updatedAt}
 * @param sortDesc  r54 是否倒序；默认 true（与 r54 之前池子的「最近更新在前」一致）
 */
public record PoolFilter(String type, String keyword, Long parentId, Long releaseId, Long ownerId,
                         String priority, String status, Long domainId, Long vendorId, Long orgId,
                         LocalDate dateFrom, LocalDate dateTo, String view, Boolean overdue,
                         int page, int size, Long projectId, Long productId, Long moduleId,
                         List<CustomFieldFilters.Filter> customFilters, Long sprintId,
                         List<PoolQueryParser.Condition> conditions, String sortBy, boolean sortDesc) {

    /** 兼容构造：r53 的 21 参调用方不传多值条件/排序（默认无后缀条件、最近更新在前）。 */
    public PoolFilter(String type, String keyword, Long parentId, Long releaseId, Long ownerId,
                      String priority, String status, Long domainId, Long vendorId, Long orgId,
                      LocalDate dateFrom, LocalDate dateTo, String view, Boolean overdue,
                      int page, int size, Long projectId, Long productId, Long moduleId,
                      List<CustomFieldFilters.Filter> customFilters, Long sprintId) {
        this(type, keyword, parentId, releaseId, ownerId, priority, status, domainId, vendorId,
                orgId, dateFrom, dateTo, view, overdue, page, size, projectId, productId, moduleId,
                customFilters, sprintId, List.of(), PoolQueryParser.DEFAULT_SORT_BY,
                PoolQueryParser.DEFAULT_SORT_DESC);
    }

    /**
     * 兼容构造：r50 的 20 参调用方（以及所有既有单测）不按迭代筛。
     *
     * <p>r53 把 {@code sprintId} 加在最后一个分量，并用这条 20 参构造保住既有调用点——
     * 与 r49/r50 加 projectId/customFilters 时同一手法：新增一个筛选维度不应该强迫
     * 几十个 {@code new PoolFilter(...)} 全部改写。</p>
     */
    public PoolFilter(String type, String keyword, Long parentId, Long releaseId, Long ownerId,
                      String priority, String status, Long domainId, Long vendorId, Long orgId,
                      LocalDate dateFrom, LocalDate dateTo, String view, Boolean overdue,
                      int page, int size, Long projectId, Long productId, Long moduleId,
                      List<CustomFieldFilters.Filter> customFilters) {
        this(type, keyword, parentId, releaseId, ownerId, priority, status, domainId, vendorId,
                orgId, dateFrom, dateTo, view, overdue, page, size, projectId, productId, moduleId,
                customFilters, null);
    }

    /**
     * 兼容构造：r49 的 19 参调用方（以及所有既有单测）不按自定义字段筛。
     *
     * <p>{@code customFilters} 是 r50 新增的第 20 个分量。检查器用「默认空列表」的兼容构造
     * 保住既有调用点，和 r49 加 projectId/productId/moduleId 时同一手法：新增一个筛选维度
     * 不应该强迫几十个 {@code new PoolFilter(...)} 全部改写。</p>
     */
    public PoolFilter(String type, String keyword, Long parentId, Long releaseId, Long ownerId,
                      String priority, String status, Long domainId, Long vendorId, Long orgId,
                      LocalDate dateFrom, LocalDate dateTo, String view, Boolean overdue,
                      int page, int size, Long projectId, Long productId, Long moduleId) {
        this(type, keyword, parentId, releaseId, ownerId, priority, status, domainId, vendorId,
                orgId, dateFrom, dateTo, view, overdue, page, size, projectId, productId, moduleId,
                List.of());
    }

    /** 兼容构造：r49 之前的 16 参调用方（单测、导出切片）不按项目/产品/模块筛。 */
    public PoolFilter(String type, String keyword, Long parentId, Long releaseId, Long ownerId,
                      String priority, String status, Long domainId, Long vendorId, Long orgId,
                      LocalDate dateFrom, LocalDate dateTo, String view, Boolean overdue,
                      int page, int size) {
        this(type, keyword, parentId, releaseId, ownerId, priority, status, domainId, vendorId,
                orgId, dateFrom, dateTo, view, overdue, page, size, null, null, null);
    }

    public static final int MAX_SIZE = 200;

    public PoolFilter {
        customFilters = customFilters == null ? List.of() : List.copyOf(customFilters);
        conditions = conditions == null ? List.of() : List.copyOf(conditions);
        sortBy = sortBy == null || sortBy.isBlank() ? PoolQueryParser.DEFAULT_SORT_BY : sortBy.trim();
        type = blankToNull(type);
        keyword = blankToNull(keyword);
        priority = blankToNull(priority);
        status = blankToNull(status);
        view = view == null || view.isBlank() ? "flat" : view.toLowerCase(Locale.ROOT);
        if (!"agg".equals(view) && !"flat".equals(view)) {
            view = "flat";
        }
        if (page < 1) {
            page = 1;
        }
        if (size < 1) {
            size = 20;
        }
        size = Math.min(size, MAX_SIZE);
    }

    public boolean aggregate() {
        return "agg".equals(view);
    }

    public int offset() {
        return (page - 1) * size;
    }

    public PoolFilter forExport() {
        return new PoolFilter(type, keyword, parentId, releaseId, ownerId, priority, status,
                domainId, vendorId, orgId, dateFrom, dateTo, view, overdue, 1, MAX_SIZE,
                projectId, productId, moduleId, customFilters, sprintId, conditions, sortBy,
                sortDesc);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
