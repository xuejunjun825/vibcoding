package com.example.deliver.sprint;

import java.time.LocalDate;
import java.util.List;

import com.example.deliver.sprint.SprintViews.CreateSprint;
import com.example.deliver.sprint.SprintViews.UpdateSprint;
import com.example.deliver.task.TaskService;
import com.example.deliver.task.TaskViews.TaskView;
import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * r53 §4.1 迭代状态机（6 条断言）：PLANNING 才能改/启动、同版本最多一个 ACTIVE、
 * 关闭仍受「未完成任务」约束。
 */
class SprintServiceTest {

    private static final long TENANT = 1L;
    private static final long USER = 99L;

    private SprintRepository repository;
    private TaskService tasks;
    private AuditService audit;
    private SprintScopeQuery scopeQuery;
    private SprintService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(DataScope.system(TENANT));
        repository = mock(SprintRepository.class);
        tasks = mock(TaskService.class);
        audit = mock(AuditService.class);
        scopeQuery = mock(SprintScopeQuery.class);
        service = new SprintService(repository, tasks, audit, scopeQuery);
        when(tasks.bySprint(anyLong())).thenReturn(List.of());
        when(scopeQuery.visible(anyLong())).thenReturn(true);
        when(repository.save(any(SprintEntity.class))).thenAnswer(inv -> {
            SprintEntity entity = inv.getArgument(0);
            if (entity.getId() == null) {
                ReflectionTestUtils.setField(entity, "id", 1L);
            }
            return entity;
        });
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private static SprintEntity sprint(long id, String status, Long releaseId) {
        SprintEntity entity = new SprintEntity();
        ReflectionTestUtils.setField(entity, "id", id);
        entity.setTenantId(TENANT);
        entity.setName("DEMO-SPRINT-1");
        entity.setStartDate(LocalDate.of(2026, 11, 20));
        entity.setEndDate(LocalDate.of(2026, 12, 10));
        entity.setStatus(status);
        entity.setReleaseId(releaseId);
        return entity;
    }

    private static TaskView task(long id, String status) {
        return new TaskView(id, 1L, 2L, "t" + id, null, 7L, null,
                null, null, status, 0, 1L, null, null);
    }

    @Test
    void createStartsAsPlanning() {
        SprintViews.SprintView view = service.create(new CreateSprint(5L, "S1", "g",
                LocalDate.of(2026, 11, 20), LocalDate.of(2026, 12, 10), null));

        assertThat(view.status()).isEqualTo("PLANNING");
        verify(audit).record(eq("SPRINT_CREATE"), eq("SPRINT"), any(), any());
    }

    @Test
    void startMovesPlanningToActive() {
        SprintEntity entity = sprint(1L, "PLANNING", 5L);
        when(repository.findById(1L)).thenReturn(java.util.Optional.of(entity));
        when(scopeQuery.activeSprintInRelease(5L, 1L)).thenReturn(null);

        SprintViews.SprintView view = service.start(1L);

        assertThat(view.status()).isEqualTo("ACTIVE");
        verify(audit).record(eq("SPRINT_START"), eq("SPRINT"), eq(1L), any());
    }

    @Test
    void startRefusesWhenTheSameReleaseAlreadyHasAnActiveSprint() {
        when(repository.findById(1L)).thenReturn(java.util.Optional.of(sprint(1L, "PLANNING", 5L)));
        when(scopeQuery.activeSprintInRelease(5L, 1L)).thenReturn(9L);

        assertThatThrownBy(() -> service.start(1L))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo("SPRINT_ALREADY_ACTIVE");
                    assertThat(ex.detail()).containsEntry("activeSprintId", 9L);
                });
        verify(repository, never()).save(any());
    }

    @Test
    void updateIsRefusedOutsidePlanning() {
        when(repository.findById(1L)).thenReturn(java.util.Optional.of(sprint(1L, "ACTIVE", 5L)));

        assertThatThrownBy(() -> service.update(1L, new UpdateSprint(null, "renamed", null, null, null, null)))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo("SPRINT_NOT_PLANNING");
                });
    }

    @Test
    void closeStillRefusesWhileTasksAreOpen() {
        when(repository.findById(1L)).thenReturn(java.util.Optional.of(sprint(1L, "ACTIVE", 5L)));
        when(tasks.bySprint(1L)).thenReturn(List.of(task(11L, "DOING")));

        assertThatThrownBy(() -> service.close(1L))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo("SPRINT_HAS_OPEN_TASKS");
                });
    }

    @Test
    void actionDispatchesStartAndRejectsUnknownVerbs() {
        when(repository.findById(1L)).thenReturn(java.util.Optional.of(sprint(1L, "PLANNING", null)));

        assertThat(service.action(1L, "start").status()).isEqualTo("ACTIVE");
        assertThatThrownBy(() -> service.action(1L, "freeze"))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.status()).isEqualTo(400));
    }

    @Test
    void listAppliesTheScopeQueryInsteadOfTheTenantOnlyRepositoryMethod() {
        when(scopeQuery.ids(5L, "ACTIVE")).thenReturn(List.of(2L));
        when(repository.findAllById(List.of(2L))).thenReturn(List.of(sprint(2L, "ACTIVE", 5L)));

        List<SprintViews.SprintView> views = service.list(5L, "active");

        assertThat(views).extracting(SprintViews.SprintView::id).containsExactly(2L);
        verify(scopeQuery).ids(5L, "ACTIVE");
    }
}
