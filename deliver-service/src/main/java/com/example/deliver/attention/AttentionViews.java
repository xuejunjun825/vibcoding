package com.example.deliver.attention;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 逾期中心的响应形状（DESIGN-ATTENTION-CENTER §4）。
 *
 * <p>全部是 record，字段名就是 HTTP 契约：前端按 §4 取 {@code overdueDays} 与 {@code link}，
 * 改名等于改契约。date 一律 {@link LocalDate}（JSON 里 {@code 2026-12-01}）——逾期是「日历日
 * 之差」，不是时刻之差，带时间的时间戳会把「今天到期」重新变成时区问题。</p>
 */
public final class AttentionViews {

    private AttentionViews() {
    }

    /**
     * 一条逾期对象。
     *
     * <p>{@code link} 是<b>派生</b>字段（{@link AttentionOverdueCatalog.Type#link}），不落库：
     * 落库会在前端路由变化后变成一批指向旧地址的死链。{@code overdueDays} 同理，由
     * {@code DATEDIFF(今天, 截止日)} 当场算——存下来第二天就是错的。</p>
     *
     * <p>{@code ownerId / ownerName / domainId / domainName} 可空：迭代与发布单没有负责人，
     * 发布单的域来自关联版本。前端对 null 显示「—」，不在后端编造一个「未分配」用户。</p>
     */
    public record Item(long id, String type, String code, String title, String status,
                       String severity, Long ownerId, String ownerName, Long domainId,
                       String domainName, LocalDate dueDate, long overdueDays, String link) {
    }

    /**
     * 一页清单。{@code total} 与 {@code /attention/summary} 的 {@code total} 是<b>同一个数</b>
     * （同一份 union SQL、同一组筛选），契约 R1 因此不是「两边算得一样」而是「只算一次」。
     */
    public record ItemsPage(List<Item> items, long total, int page, int size) {
    }

    /**
     * 汇总：{@code byType} 五类齐全（没有逾期的类型给 0，前端不必判空），{@code bySeverity}
     * 五档齐全；两个 map 的合计都等于 {@code total}。
     */
    public record Summary(long total, Map<String, Long> byType,
                          Map<String, Long> bySeverity, LocalDateTime generatedAt) {
    }

    /**
     * 工作量视图的一行：{@code key} 是人 id 或域 id（字符串形式，前端当不透明键用），
     * {@code name} 是展示名。
     *
     * <p>{@code totalHours / doneHours} 与 {@code overdueCount / itemCount} 是两组不同口径：
     * 前者是区间内任务的计划工时（完成部分 = 其中 DONE 的），后者是该人/域在逾期清单里的条数与
     * 区间内任务条数——把两者混成一个指标会让「没活但欠着」的人看起来和「活多但不欠」的人一样。</p>
     */
    public record WorkloadRow(String key, String name, double totalHours, double doneHours,
                              long overdueCount, long itemCount) {
    }

    /** 工作量视图：回显查询区间与分组维度，前端据此判断「这页是不是我要的窗口」。 */
    public record Workload(LocalDate from, LocalDate to, String groupBy, List<WorkloadRow> rows) {
    }

    /**
     * 提醒扫描结果：{@code scanned} = 本次扫到的逾期对象总数（去重前的清单长度），
     * {@code reminded} = 本次真正写出的通知条数（按人，每人每天最多一条）。
     */
    public record ReminderScanResult(int scanned, int reminded) {
    }
}
