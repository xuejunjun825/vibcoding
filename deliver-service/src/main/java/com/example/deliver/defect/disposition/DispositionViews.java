package com.example.deliver.defect.disposition;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 遗留缺陷处置的请求/响应形状（DESIGN-LEGACY-DEFECT §4）。
 *
 * <p>全部是 record：HTTP 契约就是这七个类型的字段名，改字段名等于改契约，因此不做 DTO ↔ 实体
 * 的双向映射（实体只负责落库，读路径由 {@code LegacyDefectReadModel} 直接拼 record）。</p>
 */
public final class DispositionViews {

    private DispositionViews() {
    }

    /**
     * 登记请求。
     *
     * <p>{@code dueDate} 用 {@link LocalDate}（JSON 里是 {@code 2026-12-31}）：契约的截止日是
     * 日历日，「今天到期」与「昨天到期」必须能被时区差异以外的因素区分，带时间的 Instant 会把
     * 这个问题引回来。</p>
     */
    public record CreateCommand(String measure, String reason, String closingCondition,
                                LocalDate dueDate, Long targetReleaseId) {
    }

    /**
     * 更新请求：字段可空 = 保持原值。
     *
     * <p>PUT 的语义可以是「整体替换」，但状态机式的资源（只有 ACTIVE 可改）里，前端常常只改一个
     * 字段就回填；把 null 当「不改」比当「清空」安全——真要把理由清空，走的是「关闭 + 重新登记」，
     * 而不是把 NOT NULL 列写空。合流后的值仍然整份过一遍 R3/R4。</p>
     */
    public record UpdateCommand(String measure, String reason, String closingCondition,
                                LocalDate dueDate, Long targetReleaseId) {
    }

    /** 关闭请求：{@code note} 可选，进审计 detail，不进业务列（契约 §4 的 body 只有一个 note）。 */
    public record CloseCommand(String note) {
    }

    /**
     * 一条处置的对外形态。
     *
     * <p>{@code overdue} 是<b>派生</b>字段：由 {@link DispositionRules#overdue} 用「今天」算出来，
     * 不落库。落库会立刻产生「昨天写的 overdue 标记今天还是 false」的时间漂移，而这正是契约
     * §5 R6 要求列表上能看到的东西。</p>
     */
    public record DispositionView(long id, long defectId, String measure, String reason,
                                  String closingCondition,
                                  LocalDate dueDate, Long targetReleaseId, String targetReleaseCode,
                                  String status, boolean overdue, LocalDateTime createdAt,
                                  Long closedBy, LocalDateTime closedAt) {
    }

    /**
     * 遗留列表的一行：缺陷 + 当前在案处置（未登记时 {@code disposition} 为 null）。
     *
     * <p>{@code releaseId} 是缺陷登记时挂的版本（= 处置复制的那个），不是「今天缺陷挂在哪」——
     * 列表按版本过滤时两者必须同源。</p>
     */
    public record LegacyRow(long id, String code, String title, String severity, String priority,
                            String status, Long handlerId, LocalDateTime foundAt, Long releaseId,
                            DispositionView disposition) {

        /** 是否还没登记处置（契约 §4 汇总里的 pending）。 */
        public boolean pending() {
            return disposition == null;
        }
    }

    /**
     * 汇总（契约 §4 {@code /defects/legacy/summary}）：{@code total} 是本版本全部未关闭遗留缺陷，
     * {@code pending} 是其中未登记的，其余按 measure 计数，{@code overdue} 只算在案的逾期。
     */
    public record Summary(Long releaseId, long total, long pending, long fixNow, long defer,
                          long waive, long overdue) {
    }

    /** 逾期扫描结果：{@code scanned} 是在案逾期数，{@code reminded} 是本次真的发出去的通知数。 */
    public record ReminderScanResult(int scanned, int reminded) {
    }
}
