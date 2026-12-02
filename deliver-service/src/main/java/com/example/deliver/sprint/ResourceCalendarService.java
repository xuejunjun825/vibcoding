package com.example.deliver.sprint;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.example.deliver.support.Rows;
import com.example.platform.common.error.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * r53 §5.2：资源日历（按人按天的工作量分布 + 超容量冲突）。
 *
 * <p>只读，读的是 task 表（未完成任务）；容量默认 8h，可由 {@code resource.daily.capacity} 覆盖。
 * 人员不在当前数据范围内时返回空集而不是 403——「看不到这个人」与「这个人没有工作」在日历上
 * 是同一个答案，用 403 会泄漏人员是否存在。</p>
 */
@Service
public class ResourceCalendarService {

    private final SprintScopeQuery query;
    private final BigDecimal dailyCapacity;

    public ResourceCalendarService(SprintScopeQuery query,
                                   @Value("${resource.daily.capacity:8}") BigDecimal dailyCapacity) {
        this.query = query;
        this.dailyCapacity = dailyCapacity;
    }

    @Transactional(readOnly = true)
    public SprintViews.ResourceCalendar calendar(LocalDate from, LocalDate to, Long userId) {
        return calendar(from, to, userId, null);
    }

    /**
     * r53 G3：容量没有写入入口（全库无配置表），因此允许按请求覆盖日容量——只读仿真，
     * 不落库、不影响其它请求；门禁用它验证「容量口径变了，冲突随之消失」这一不变式。
     */
    public SprintViews.ResourceCalendar calendar(LocalDate from, LocalDate to, Long userId,
                                                 BigDecimal capacityOverride) {
        BigDecimal capacity = capacityOverride == null || capacityOverride.signum() <= 0
                ? dailyCapacity : capacityOverride;
        if (from == null || to == null) {
            throw new ApiException(400, "VALIDATION_FAILED", "from / to 必填（yyyy-MM-dd）", null);
        }
        if (to.isBefore(from)) {
            throw new ApiException(400, "VALIDATION_FAILED", "to 不能早于 from", null);
        }
        List<Map<String, Object>> rows = query.unfinishedTasks(from, to, userId);
        List<SprintMetrics.CalendarTask> tasks = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            tasks.add(new SprintMetrics.CalendarTask(
                    Rows.toLong(Rows.object(row, "id"), 0L),
                    Rows.toLong(Rows.object(row, "assignee_id")),
                    Rows.str(row, "user_name"),
                    Rows.toDecimal(Rows.object(row, "estimate_hours")),
                    Rows.toDate(Rows.object(row, "start_date")),
                    Rows.toDate(Rows.object(row, "due_date"))));
        }
        SprintMetrics.CalendarResult result =
                SprintMetrics.calendar(from, to, capacity, tasks);
        List<LocalDate> dates = new ArrayList<>();
        for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
            dates.add(date);
        }
        return new SprintViews.ResourceCalendar(from, to, SprintMetrics.scale(capacity), dates,
                result.rows(), result.conflicts(), result.skippedTaskIds());
    }
}
