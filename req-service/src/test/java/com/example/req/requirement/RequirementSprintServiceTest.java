package com.example.req.requirement;

import java.util.Optional;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.req.requirement.RequirementSprintQuery.SprintRef;
import com.example.req.requirement.RequirementViews.SprintAssignResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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
 * r53 §4.2 需求挂载校验（5 条）：目标迭代必须存在且 PLANNING/ACTIVE、终态需求不可挂载、
 * null 表示移出、重复挂载幂等。
 */
class RequirementSprintServiceTest {

    private RequirementRepository repository;
    private RequirementService requirementService;
    private RequirementSprintQuery sprintQuery;
    private AuditService audit;
    private RequirementSprintService service;
    private RequirementEntity requirement;

    @BeforeEach
    void setUp() {
        repository = mock(RequirementRepository.class);
        requirementService = mock(RequirementService.class);
        sprintQuery = mock(RequirementSprintQuery.class);
        audit = mock(AuditService.class);
        // 权限组件为 null：这里测的是状态/归属校验；动作级权限由 RbacSeederTest 与路由表测试覆盖。
        service = new RequirementSprintService(repository, requirementService, sprintQuery,
                null, audit);
        requirement = new RequirementEntity();
        requirement.setId(42L);
        requirement.setTenantId(1L);
        requirement.setType("RD");
        requirement.setStatus("DOING");
        requirement.setOwnerUserId(7L);
        requirement.setReporterId(8L);
    }

    @Test
    void unknownSprintIsNotAssignable() {
        when(sprintQuery.find(404L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.apply(requirement, 404L))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo("SPRINT_NOT_ASSIGNABLE");
                    assertThat(ex.detail()).containsEntry("sprintId", 404L);
                });
        verify(repository, never()).save(any());
    }

    @Test
    void closedSprintIsNotAssignable() {
        when(sprintQuery.find(5L)).thenReturn(Optional.of(new SprintRef(5L, "old", "CLOSED")));

        assertThatThrownBy(() -> service.apply(requirement, 5L))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo("SPRINT_NOT_ASSIGNABLE");
                    assertThat(ex.detail()).containsEntry("status", "CLOSED");
                });
    }

    @Test
    void terminalRequirementCannotMove() {
        when(sprintQuery.find(5L)).thenReturn(Optional.of(new SprintRef(5L, "S1", "ACTIVE")));
        requirement.setStatus("DONE");

        assertThatThrownBy(() -> service.apply(requirement, 5L))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo("REQUIREMENT_TERMINAL");
                });
        verify(repository, never()).save(any());
    }

    @Test
    void nullSprintRemovesTheAssignmentAndAuditsBothSides() {
        requirement.setSprintId(5L);

        SprintAssignResult result = service.apply(requirement, null);

        assertThat(result.sprintId()).isNull();
        assertThat(result.previousSprintId()).isEqualTo(5L);
        assertThat(requirement.getSprintId()).isNull();
        verify(repository).save(requirement);
        verify(audit).record(eq("req.action.sprint_assign"), eq(RequirementService.BIZ_TYPE),
                eq(42L), eq(java.util.Map.of("requirementId", 42L,
                        "fromSprintId", 5L, "toSprintId", 0L)));
    }

    @Test
    void assigningTheSameSprintTwiceIsIdempotent() {
        requirement.setSprintId(5L);
        when(sprintQuery.find(5L)).thenReturn(Optional.of(new SprintRef(5L, "S1", "PLANNING")));

        SprintAssignResult result = service.apply(requirement, 5L);

        assertThat(result.sprintId()).isEqualTo(5L);
        assertThat(result.sprintName()).isEqualTo("S1");
        verify(repository, never()).save(any());
        verify(audit, never()).record(any(), any(), anyLong(), any());
    }
}
