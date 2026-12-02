package com.example.deliver.sprint;

import java.time.LocalDate;
import java.util.List;

import com.example.deliver.sprint.SprintViews.Burndown;
import com.example.deliver.sprint.SprintViews.CreateSprint;
import com.example.deliver.sprint.SprintViews.SprintAction;
import com.example.deliver.sprint.SprintViews.SprintBoard;
import com.example.deliver.sprint.SprintViews.SprintRequirement;
import com.example.deliver.sprint.SprintViews.SprintView;
import com.example.deliver.sprint.SprintViews.UpdateSprint;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/sprints")
public class SprintController {

    private final SprintService sprints;

    public SprintController(SprintService sprints) {
        this.sprints = sprints;
    }

    /** r53 §4.1：{@code releaseId} / {@code status} 可选过滤。 */
    @GetMapping
    public List<SprintView> list(@RequestParam(required = false) Long releaseId,
                                 @RequestParam(required = false) String status) {
        return sprints.list(releaseId, status);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public SprintView create(@RequestBody CreateSprint cmd) {
        return sprints.create(cmd);
    }

    @GetMapping("/{id}")
    public SprintView detail(@PathVariable long id) {
        return sprints.detail(id);
    }

    @GetMapping("/{id}/board")
    public SprintBoard board(@PathVariable long id) {
        return sprints.board(id);
    }

    /** 409 {@code SPRINT_HAS_OPEN_TASKS} while any task is not DONE. */
    @PostMapping("/{id}/close")
    public SprintView close(@PathVariable long id) {
        return sprints.close(id);
    }

    /** r53 §4.1：只有 PLANNING 能改，否则 409 {@code SPRINT_NOT_PLANNING}。 */
    @PutMapping("/{id}")
    public SprintView update(@PathVariable long id, @RequestBody UpdateSprint cmd) {
        return sprints.update(id, cmd);
    }

    /** r53 §4.1：{@code {"action":"start"}} / {@code {"action":"close"}}。 */
    @PostMapping("/{id}/actions")
    public SprintView action(@PathVariable long id, @RequestBody SprintAction cmd) {
        return sprints.action(id, cmd == null ? null : cmd.action());
    }

    /** r53 §4.1：迭代需求清单（按 priority, code）。 */
    @GetMapping("/{id}/requirements")
    public List<SprintRequirement> requirements(@PathVariable long id) {
        return sprints.requirements(id);
    }

    /** r53 §5.1：燃尽图；空迭代返回空 points + reason，不是 404。 */
    @GetMapping("/{id}/burndown")
    public Burndown burndown(@PathVariable long id,
                             @RequestParam(required = false) LocalDate from,
                             @RequestParam(required = false) LocalDate to) {
        return sprints.burndown(id, from, to);
    }
}
