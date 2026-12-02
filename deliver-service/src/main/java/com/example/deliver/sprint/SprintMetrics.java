package com.example.deliver.sprint;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * r53 §5 的两条口径，写成不依赖 Spring / JDBC 的纯函数：燃尽图与资源日历。
 *
 * <p>把它们抽出来的理由不是「分层好看」，而是这两条等式必须能被单测逐位断言：燃尽图的
 * 首日 = 总量、末日 = 0，资源日历的每日均摊与 &gt;8h 冲突。任何一次「顺手改成四舍五入」
 * 都会在单测里现形，而不是等到验收报告里逐日手算才发现差 0.1。</p>
 *
 * <p>统一约定：小时数一律 {@link RoundingMode#HALF_UP} 保留 1 位（契约 §5「保留 1 位」），
 * 计算过程用未舍入的 BigDecimal 累加，只在出口舍入，避免逐日误差累积。</p>
 */
public final class SprintMetrics {

    /** 单日容量默认 8h；可由 {@code resource.daily.capacity} 覆盖（契约 §5.2）。 */
    public static final BigDecimal DEFAULT_DAILY_CAPACITY = new BigDecimal("8");

    private static final BigDecimal ZERO = BigDecimal.ZERO;

    private SprintMetrics() {
    }

    /** 燃尽图的一行输入：任务的估算、是否 DONE、完成时刻（updated_at）。 */
    public record TaskEntry(BigDecimal estimateHours, boolean done, LocalDateTime updatedAt) {
    }

    /** 资源日历的一行输入：任务、负责人、估算、起止日。 */
    public record CalendarTask(long id,
                               Long userId,
                               String userName,
                               BigDecimal hours,
                               LocalDate startDate,
                               LocalDate dueDate) {
    }

    public record CalendarResult(List<SprintViews.ResourceRow> rows,
                                 List<SprintViews.ResourceConflict> conflicts,
                                 List<Long> skippedTaskIds) {
    }

    /**
     * 燃尽图（契约 §5.1）。
     *
     * <p>窗口已在调用方裁剪到迭代区间；这里只负责逐日等式：</p>
     * <ul>
     *   <li>{@code remaining(d) = total − Σ(hours | status = DONE AND updated_at ≤ d 23:59:59)}</li>
     *   <li>{@code done(d)} = 同一个 Σ（累计完成量）</li>
     *   <li>{@code ideal(d)} 从首日 total 线性降到末日 0，1 位小数</li>
     * </ul>
     *
     * <p>DONE 但 {@code updated_at} 为空的历史数据按「已完成」计入——它现在确实是 DONE，
     * 把它算成未完成会让剩余量永远降不到 0。</p>
     */
    public static List<SprintViews.BurndownPoint> burndown(LocalDate from, LocalDate to,
                                                           List<TaskEntry> tasks) {
        if (from == null || to == null || from.isAfter(to)) {
            return List.of();
        }
        BigDecimal total = ZERO;
        for (TaskEntry task : tasks) {
            if (task.estimateHours() != null) {
                total = total.add(task.estimateHours());
            }
        }
        long days = to.toEpochDay() - from.toEpochDay() + 1;
        List<SprintViews.BurndownPoint> points = new ArrayList<>((int) days);
        for (long i = 0; i < days; i++) {
            LocalDate date = from.plusDays(i);
            LocalDateTime cutoff = date.atTime(23, 59, 59);
            BigDecimal done = ZERO;
            for (TaskEntry task : tasks) {
                if (!task.done()) {
                    continue;
                }
                if (task.updatedAt() != null && task.updatedAt().isAfter(cutoff)) {
                    continue;
                }
                if (task.estimateHours() != null) {
                    done = done.add(task.estimateHours());
                }
            }
            BigDecimal remaining = total.subtract(done).max(ZERO);
            points.add(new SprintViews.BurndownPoint(date, ideal(total, i, days),
                    scale(remaining), scale(done)));
        }
        return points;
    }

    /** 理想剩余：首日 total、末日 0；只有一天时按「区间末尾」取 0。 */
    static BigDecimal ideal(BigDecimal total, long index, long days) {
        if (days <= 1) {
            return scale(ZERO);
        }
        BigDecimal fraction = BigDecimal.valueOf(days - 1 - index)
                .divide(BigDecimal.valueOf(days - 1), 6, RoundingMode.HALF_UP);
        return scale(total.multiply(fraction));
    }

    /**
     * 资源日历（契约 §5.2）：未完成任务按天均摊到负责人，逐日与容量比较。
     *
     * <ul>
     *   <li>起止都缺 → 跳过并进 {@code skippedTaskIds}（契约明确要求列出，不静默丢）；</li>
     *   <li>只缺一头 → 全额记到存在的那一天（due 优先，缺 due 用 start）；</li>
     *   <li>几天 → 每天 {@code hours / days} 保 1 位，余数补在最后一天，保证合计不漂移；</li>
     *   <li>窗口外的天不产生行；窗口内没有工作量的天也不产生行（不把日历填满）。</li>
     * </ul>
     */
    public static CalendarResult calendar(LocalDate from, LocalDate to, BigDecimal capacity,
                                          List<CalendarTask> tasks) {
        BigDecimal cap = capacity == null ? DEFAULT_DAILY_CAPACITY : capacity;
        Map<Long, String> names = new LinkedHashMap<>();
        Map<Long, Map<LocalDate, BigDecimal>> hours = new LinkedHashMap<>();
        Map<Long, Map<LocalDate, List<Long>>> taskIds = new LinkedHashMap<>();
        List<Long> skipped = new ArrayList<>();

        for (CalendarTask task : tasks) {
            if (task.startDate() == null && task.dueDate() == null) {
                skipped.add(task.id());
                continue;
            }
            BigDecimal amount = task.hours() == null ? ZERO : task.hours();
            names.putIfAbsent(task.userId(), task.userName() == null
                    ? "user-" + task.userId() : task.userName());
            if (task.startDate() == null || task.dueDate() == null) {
                LocalDate anchor = task.dueDate() != null ? task.dueDate() : task.startDate();
                add(hours, taskIds, task, anchor, amount);
                continue;
            }
            long span = task.dueDate().toEpochDay() - task.startDate().toEpochDay() + 1;
            if (span <= 0) {
                add(hours, taskIds, task, task.dueDate(), amount);
                continue;
            }
            BigDecimal perDay = amount.divide(BigDecimal.valueOf(span), 1, RoundingMode.HALF_UP);
            BigDecimal allocated = ZERO;
            for (long i = 0; i < span; i++) {
                LocalDate date = task.startDate().plusDays(i);
                BigDecimal dayAmount = i == span - 1 ? amount.subtract(allocated) : perDay;
                allocated = allocated.add(dayAmount);
                add(hours, taskIds, task, date, dayAmount);
            }
        }

        List<SprintViews.ResourceRow> rows = new ArrayList<>();
        List<SprintViews.ResourceConflict> conflicts = new ArrayList<>();
        for (Map.Entry<Long, Map<LocalDate, BigDecimal>> entry : hours.entrySet()) {
            long userId = entry.getKey();
            Map<LocalDate, BigDecimal> byDate = new TreeMap<>(entry.getValue());
            BigDecimal total = ZERO;
            List<SprintViews.ResourceDay> days = new ArrayList<>();
            for (Map.Entry<LocalDate, BigDecimal> day : byDate.entrySet()) {
                LocalDate date = day.getKey();
                BigDecimal assigned = day.getValue();
                if (date.isBefore(from) || date.isAfter(to)) {
                    continue;
                }
                days.add(new SprintViews.ResourceDay(date, scale(assigned)));
                total = total.add(assigned);
                if (assigned.compareTo(cap) > 0) {
                    conflicts.add(new SprintViews.ResourceConflict(userId, names.get(userId),
                            date, scale(assigned), scale(cap),
                            List.copyOf(taskIds.get(userId).get(date))));
                }
            }
            rows.add(new SprintViews.ResourceRow(userId, names.get(userId), scale(total), days));
        }
        rows.sort(Comparator.comparingLong(SprintViews.ResourceRow::userId));
        conflicts.sort(Comparator.comparing(SprintViews.ResourceConflict::date)
                .thenComparingLong(SprintViews.ResourceConflict::userId));
        skipped.sort(Comparator.naturalOrder());
        return new CalendarResult(rows, conflicts, skipped);
    }

    private static void add(Map<Long, Map<LocalDate, BigDecimal>> hours,
                            Map<Long, Map<LocalDate, List<Long>>> taskIds,
                            CalendarTask task, LocalDate date, BigDecimal amount) {
        if (date == null) {
            return;
        }
        hours.computeIfAbsent(task.userId(), key -> new LinkedHashMap<>())
                .merge(date, amount, BigDecimal::add);
        taskIds.computeIfAbsent(task.userId(), key -> new LinkedHashMap<>())
                .computeIfAbsent(date, key -> new ArrayList<>()).add(task.id());
    }

    static BigDecimal scale(BigDecimal value) {
        return value.setScale(1, RoundingMode.HALF_UP);
    }
}
