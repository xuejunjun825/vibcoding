package com.example.req.release;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 基线的对外视图（契约 §4 / §4.1 的 JSON 形状）。
 *
 * <p>记录类型直接决定序列化字段名：{@code frozenAt} / {@code memberCount} / {@code totalEstimateDays}
 * / {@code contentHash} 是页面与门禁共同读取的契约字段，改名等于改接口。{@code changeCode} 可空——
 * 无变更单证据时为 null，而不是省略键。</p>
 */
public final class ReqBaselineViews {

    private ReqBaselineViews() {
    }

    /** 快照行；字段顺序与 §5 的规范序列化一致，导出列也按它取。 */
    public record Item(
            long requirementId,
            String code,
            String type,
            String status,
            Long parentId,
            String priority,
            Long domainId,
            Long ownerUserId,
            Long assigneeVendorId,
            BigDecimal estimateDays,
            BigDecimal actualDays,
            String title) {
    }

    /** 列表/详情共用的元数据。 */
    public record Summary(
            long id,
            long releaseId,
            String code,
            String status,
            LocalDateTime frozenAt,
            int memberCount,
            BigDecimal totalEstimateDays,
            String contentHash,
            String note,
            Long createdBy,
            LocalDateTime createdAt) {
    }

    /** 详情 = 元数据 + 快照行（按 requirement_id 升序）。 */
    public record Detail(
            long id,
            long releaseId,
            String code,
            String status,
            LocalDateTime frozenAt,
            int memberCount,
            BigDecimal totalEstimateDays,
            String contentHash,
            String note,
            Long createdBy,
            LocalDateTime createdAt,
            List<Item> items) {
    }

    /** 当前成员里有、基线里没有。 */
    public record Added(long requirementId, String code, String title, String status) {
    }

    /** 基线里有、当前成员里没有。 */
    public record Removed(long requirementId, String code, String title, String statusAtSnapshot) {
    }

    /** 同一需求、同一字段的逐字段差异；{@code changeCode} 为空表示锁定后没有 APPLIED 的变更单碰过它。 */
    public record Changed(
            long requirementId,
            String code,
            String field,
            String before,
            String after,
            String changeCode) {
    }

    /** 差异比较的对象：CURRENT（默认）或某条历史基线。 */
    public record Against(String kind, Long baselineId) {

        public static Against current() {
            return new Against("CURRENT", null);
        }

        public static Against baseline(long baselineId) {
            return new Against("BASELINE", baselineId);
        }
    }

    /** 基线自身在差异结果里的引用块。 */
    public record BaselineRef(long id, String code, LocalDateTime frozenAt, String contentHash) {
    }

    public record DiffSummary(int addedCount, int removedCount, int changedCount) {
    }

    /** §4.1 的整块差异；三个数组永远存在（无差异时是空数组，不是 404）。 */
    public record Diff(
            BaselineRef baseline,
            Against against,
            List<Added> added,
            List<Removed> removed,
            List<Changed> changed,
            DiffSummary summary) {
    }
}
