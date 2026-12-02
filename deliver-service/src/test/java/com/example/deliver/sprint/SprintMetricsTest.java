package com.example.deliver.sprint;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import com.example.deliver.sprint.SprintMetrics.CalendarResult;
import com.example.deliver.sprint.SprintMetrics.CalendarTask;
import com.example.deliver.sprint.SprintMetrics.TaskEntry;
import com.example.deliver.sprint.SprintViews.BurndownPoint;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * r53 §5.1：燃尽图等式。
 *
 * <p>四条断言分别钉死：首日 = 总量 / 末日 = 0、DONE 的 cutoff 语义、剩余量不为负、
 * 单日窗口不出现「首日既是总量又是 0」的自相矛盾。</p>
 */
class SprintMetricsBurndownTest {

    private static final LocalDate FROM = LocalDate.of(2026, 11, 20);
    private static final LocalDate TO = LocalDate.of(2026, 11, 24);

    private static TaskEntry task(String hours, boolean done, LocalDateTime doneAt) {
        return new TaskEntry(new BigDecimal(hours), done, doneAt);
    }

    @Test
    void idealStartsAtTotalAndEndsAtZero() {
        List<BurndownPoint> points = SprintMetrics.burndown(FROM, TO, List.of(
                task("16", false, null), task("8", true, LocalDateTime.of(2026, 11, 21, 18, 0))));

        assertThat(points).hasSize(5);
        assertThat(points.get(0).idealRemainingHours()).isEqualByComparingTo("24.0");
        assertThat(points.get(points.size() - 1).idealRemainingHours()).isEqualByComparingTo("0.0");
        // 线性：24 → 18 → 12 → 6 → 0
        assertThat(points).extracting(BurndownPoint::idealRemainingHours)
                .containsExactly(new BigDecimal("24.0"), new BigDecimal("18.0"),
                        new BigDecimal("12.0"), new BigDecimal("6.0"), new BigDecimal("0.0"));
    }

    @Test
    void doneHoursOnlyCountFromTheDayTheTaskWasUpdated() {
        LocalDateTime doneAt = LocalDateTime.of(2026, 11, 22, 10, 0);
        List<BurndownPoint> points = SprintMetrics.burndown(FROM, TO,
                List.of(task("10", true, doneAt), task("6", false, null)));

        // 11-20/11-21 还没完成：剩余 16；11-22 当天 23:59:59 之后算完成：剩余 6。
        assertThat(points).extracting(BurndownPoint::remainingHours)
                .containsExactly(new BigDecimal("16.0"), new BigDecimal("16.0"),
                        new BigDecimal("6.0"), new BigDecimal("6.0"), new BigDecimal("6.0"));
        assertThat(points).extracting(BurndownPoint::doneHours)
                .containsExactly(new BigDecimal("0.0"), new BigDecimal("0.0"),
                        new BigDecimal("10.0"), new BigDecimal("10.0"), new BigDecimal("10.0"));
    }

    @Test
    void remainingNeverGoesNegativeWhenDoneExceedsTheSum() {
        // 历史数据里估算被改小过：DONE 的小时数大于当前总量时，剩余量按 0 处理，不出现 -2。
        List<BurndownPoint> points = SprintMetrics.burndown(FROM, FROM.plusDays(1),
                List.of(task("8", true, LocalDateTime.of(2026, 11, 20, 9, 0)),
                        task("-2", false, null)));

        assertThat(points.get(1).remainingHours()).isEqualByComparingTo("0.0");
    }

    @Test
    void singleDayWindowUsesZeroIdealInsteadOfDividingByZero() {
        List<BurndownPoint> points = SprintMetrics.burndown(FROM, FROM,
                List.of(task("4", false, null)));

        assertThat(points).hasSize(1);
        assertThat(points.get(0).date()).isEqualTo(FROM);
        assertThat(points.get(0).idealRemainingHours()).isEqualByComparingTo("0.0");
        assertThat(points.get(0).remainingHours()).isEqualByComparingTo("4.0");
    }

    @Test
    void emptyTaskListStillProducesAZeroLine() {
        List<BurndownPoint> points = SprintMetrics.burndown(FROM, FROM.plusDays(2), List.of());

        assertThat(points).hasSize(3);
        assertThat(points).allSatisfy(point -> {
            assertThat(point.remainingHours()).isEqualByComparingTo("0.0");
            assertThat(point.doneHours()).isEqualByComparingTo("0.0");
        });
    }

    @Test
    void calendarSpreadsEvenlyAndKeepsTheRemainderOnTheLastDay() {
        CalendarResult result = SprintMetrics.calendar(FROM, TO, new BigDecimal("8"), List.of(
                new CalendarTask(1, 7L, "dev1", new BigDecimal("10"), FROM, FROM.plusDays(2))));

        // 10 / 3 = 3.3 + 3.3 + 3.4，合计仍是 10.0
        assertThat(result.rows()).hasSize(1);
        assertThat(result.rows().get(0).days()).extracting(SprintViews.ResourceDay::hours)
                .containsExactly(new BigDecimal("3.3"), new BigDecimal("3.3"), new BigDecimal("3.4"));
        assertThat(result.rows().get(0).totalHours()).isEqualByComparingTo("10.0");
        assertThat(result.conflicts()).isEmpty();
    }

    @Test
    void overCapacityDayBecomesAConflictWithItsTaskIds() {
        CalendarResult result = SprintMetrics.calendar(FROM, TO, new BigDecimal("8"), List.of(
                new CalendarTask(11, 7L, "dev1", new BigDecimal("6"), FROM, FROM),
                new CalendarTask(12, 7L, "dev1", new BigDecimal("3.5"), FROM, FROM)));

        assertThat(result.conflicts()).hasSize(1);
        assertThat(result.conflicts().get(0).assignedHours()).isEqualByComparingTo("9.5");
        assertThat(result.conflicts().get(0).capacityHours()).isEqualByComparingTo("8.0");
        assertThat(result.conflicts().get(0).taskIds()).containsExactly(11L, 12L);
    }

    @Test
    void raisingCapacityToTenRemovesTheSameConflict() {
        List<CalendarTask> tasks = List.of(
                new CalendarTask(11, 7L, "dev1", new BigDecimal("9.5"), FROM, FROM));

        assertThat(SprintMetrics.calendar(FROM, TO, new BigDecimal("8"), tasks).conflicts())
                .hasSize(1);
        assertThat(SprintMetrics.calendar(FROM, TO, new BigDecimal("10"), tasks).conflicts())
                .isEmpty();
    }

    @Test
    void missingDatesFallBackToTheOneDateThatExistsAndBothMissingIsSkipped() {
        CalendarResult result = SprintMetrics.calendar(FROM, TO, new BigDecimal("8"), List.of(
                new CalendarTask(21, 7L, "dev1", new BigDecimal("4"), null, FROM),
                new CalendarTask(22, 8L, "dev2", new BigDecimal("5"), FROM, null),
                new CalendarTask(23, 9L, "qa1", new BigDecimal("3"), null, null)));

        assertThat(result.skippedTaskIds()).containsExactly(23L);
        assertThat(result.rows()).extracting(SprintViews.ResourceRow::userId)
                .containsExactly(7L, 8L);
        assertThat(result.rows().get(0).days()).containsExactly(
                new SprintViews.ResourceDay(FROM, new BigDecimal("4.0")));
        assertThat(result.rows().get(1).days()).containsExactly(
                new SprintViews.ResourceDay(FROM, new BigDecimal("5.0")));
    }
}
