package com.example.deliver.sprint;

import java.time.LocalDate;

import com.example.deliver.sprint.SprintViews.ResourceCalendar;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** r53 §5.2：{@code GET /resources/calendar?from=&to=&userId=}。 */
@RestController
@RequestMapping("/resources")
public class ResourceCalendarController {

    private final ResourceCalendarService calendars;

    public ResourceCalendarController(ResourceCalendarService calendars) {
        this.calendars = calendars;
    }

    @GetMapping("/calendar")
    public ResourceCalendar calendar(@RequestParam(required = false) LocalDate from,
                                     @RequestParam(required = false) LocalDate to,
                                     @RequestParam(required = false) Long userId,
                                     @RequestParam(required = false) java.math.BigDecimal capacityHours) {
        return calendars.calendar(from, to, userId, capacityHours);
    }
}
