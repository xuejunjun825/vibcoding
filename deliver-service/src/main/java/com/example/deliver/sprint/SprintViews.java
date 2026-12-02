package com.example.deliver.sprint;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import com.example.deliver.task.TaskViews.TaskView;

public final class SprintViews {

    private SprintViews() {
    }

    public record CreateSprint(Long releaseId,
                               String name,
                               String goal,
                               LocalDate startDate,
                               LocalDate endDate,
                               BigDecimal capacityDays) {
    }

    public record SprintView(long id,
                             Long releaseId,
                             String name,
                             String goal,
                             LocalDate startDate,
                             LocalDate endDate,
                             BigDecimal capacityDays,
                             String status,
                             long taskCount,
                             long doneCount,
                             BigDecimal completionRate,
                             LocalDateTime updatedAt) {
    }

    /**
     * The board is grouped server-side so every client renders the same four columns in the same
     * order, and can never invent a fifth.
     */
    public record SprintBoard(SprintView sprint,
                              Map<String, List<TaskView>> columns,
                              List<String> columnOrder,
                              long openTasks) {
    }

    /** r53：编辑只发生在 PLANNING；null 字段表示「不改这一项」。 */
    public record UpdateSprint(Long releaseId,
                               String name,
                               String goal,
                               LocalDate startDate,
                               LocalDate endDate,
                               BigDecimal capacityDays) {
    }

    /** r53：POST /sprints/{id}/actions 的载荷，action ∈ {start, close}。 */
    public record SprintAction(String action) {
    }

    /** r53 §4.1：迭代需求清单（读 requirement 表，按 priority, code 排序）。 */
    public record SprintRequirement(long id,
                                    String code,
                                    String title,
                                    String type,
                                    String status,
                                    String priority,
                                    BigDecimal estimateDays,
                                    Long sprintId) {
    }

    /** r53 §5.1：燃尽图一天一个点，小时数一律 1 位小数。 */
    public record BurndownPoint(LocalDate date,
                                BigDecimal idealRemainingHours,
                                BigDecimal remainingHours,
                                BigDecimal doneHours) {
    }

    /**
     * r53 §5.1 的响应。
     *
     * <p>{@code points} 为空时 {@code reason} 说明原因（{@code SPRINT_HAS_NO_TASKS} /
     * {@code SPRINT_WINDOW_EMPTY}），不是 404——空迭代是合法状态，不是不可见。</p>
     */
    public record Burndown(long sprintId,
                           LocalDate from,
                           LocalDate to,
                           BigDecimal totalHours,
                           List<BurndownPoint> points,
                           String reason) {
    }

    /** r53 §5.2：某人某天的工作量；只出现有工作量的天，不把日历填满。 */
    public record ResourceDay(LocalDate date, BigDecimal hours) {
    }

    public record ResourceRow(long userId,
                              String userName,
                              BigDecimal totalHours,
                              List<ResourceDay> days) {
    }

    public record ResourceConflict(long userId,
                                   String userName,
                                   LocalDate date,
                                   BigDecimal assignedHours,
                                   BigDecimal capacityHours,
                                   List<Long> taskIds) {
    }

    public record ResourceCalendar(LocalDate from,
                                   LocalDate to,
                                   BigDecimal capacityHours,
                                   List<LocalDate> dates,
                                   List<ResourceRow> rows,
                                   List<ResourceConflict> conflicts,
                                   List<Long> skippedTaskIds) {
    }
}
