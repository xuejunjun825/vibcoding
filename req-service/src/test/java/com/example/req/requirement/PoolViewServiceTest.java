package com.example.req.requirement;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import com.example.platform.contract.ScopeTier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * r54 保存视图的服务层规则（DESIGN-POOL-QUERY §3.2 / §5 R2–R4、R6 / §8 S3、S6、S7）。
 *
 * <p>覆盖四组不变量：可见性隔离（他人 PRIVATE 与跨租户都是 404）、写权限（非属主 403
 * NOT_VIEW_OWNER、普通角色建 SHARED 403 SHARED_VIEW_REQUIRES_ADMIN）、默认唯一（同事务清旧）、
 * 审计动作名（CREATE/UPDATE/DELETE/DEFAULT 各一条）。</p>
 *
 * <p>仓储用 Mockito 打桩——这些是「行级规则」，SQL 是否拼对由 {@code RequirementPoolQuery}
 * 一侧负责；数据库层的行为由 platform-demo-reset / curl 的证据覆盖。</p>
 */
class PoolViewServiceTest {

    private static final long TENANT = 1L;
    private static final long ME = 9L;

    private PoolViewRepository repository;
    private AuditService audit;
    private PoolViewService service;

    @BeforeEach
    void setUp() {
        repository = mock(PoolViewRepository.class);
        audit = mock(AuditService.class);
        service = new PoolViewService(repository, audit, null);

        when(repository.findByTenantIdAndOwnerIdAndName(anyLong(), anyLong(), anyString()))
                .thenReturn(Optional.empty());
        when(repository.lockDefaults(anyLong(), anyLong())).thenReturn(List.of());
        when(repository.saveAndFlush(any())).thenAnswer(invocation -> {
            PoolViewEntity entity = invocation.getArgument(0);
            if (entity.getId() == null) {
                entity.setId(101L);
            }
            return entity;
        });
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        TenantContext.set(new DataScope(TENANT, ScopeTier.TENANT, Set.of(), null, ME, Set.of()));
        TenantContext.setPrincipal(new TenantContext.Principal(
                ME, "po1", "产品经理-张", "t1", "演示租户", List.of("PRODUCT"), Set.of(), null));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private void loginAs(String role, String name) {
        TenantContext.setPrincipal(new TenantContext.Principal(
                ME, "u", name, "t1", "演示租户", List.of(role), Set.of(), null));
    }

    private static PoolViewEntity entity(long id, long ownerId, String name, String scope,
                                         boolean isDefault) {
        PoolViewEntity row = new PoolViewEntity(TENANT, ownerId, name, scope,
                PoolViewViews.canonicalJson(Map.of()), isDefault);
        row.setId(id);
        return row;
    }

    private static PoolViewViews.CreateRequest create(String name, String scope, Boolean isDefault) {
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("filters", Map.of("status", List.of("POOLED", "SCHEDULED")));
        return new PoolViewViews.CreateRequest(name, scope, definition, isDefault);
    }

    // ------------------------------------------------------------------ create

    @Test
    void createStoresTheCanonicalDefinitionAndAudits() {
        PoolViewViews.View view = service.create(create("我的待评审", "PRIVATE", false));

        assertThat(view.id()).isEqualTo(101L);
        assertThat(view.scope()).isEqualTo("PRIVATE");
        assertThat(view.owner()).isTrue();
        assertThat(view.ownerName()).isEqualTo("产品经理-张");
        assertThat(PoolViewViews.canonicalJson(view.definition()))
                .isEqualTo("{\"version\":1,\"filters\":{\"status\":[\"POOLED\",\"SCHEDULED\"]},"
                        + "\"sort\":{\"by\":\"updatedAt\",\"desc\":true},\"columns\":[]}");
        verify(audit).record(eq("POOL_VIEW_CREATE"), eq("pool_view"), eq(101L), any());
    }

    @Test
    void duplicateNameIsAConflict() {
        when(repository.findByTenantIdAndOwnerIdAndName(TENANT, ME, "我的待评审"))
                .thenReturn(Optional.of(entity(7L, ME, "我的待评审", "PRIVATE", false)));

        assertThatThrownBy(() -> service.create(create("我的待评审", "PRIVATE", false)))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo("POOL_VIEW_NAME_TAKEN");
                    assertThat(ex.detail()).containsEntry("field", "name");
                });
        verify(repository, never()).saveAndFlush(any());
        verify(audit, never()).record(anyString(), anyString(), any(), any());
    }

    @Test
    void normalRoleCannotCreateASharedView() {
        assertThatThrownBy(() -> service.create(create("Q4 高风险需求", "SHARED", false)))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(403);
                    assertThat(ex.code()).isEqualTo("SHARED_VIEW_REQUIRES_ADMIN");
                });
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    void pmoMayCreateASharedView() {
        loginAs("PMO", "PMO-李");

        PoolViewViews.View view = service.create(create("Q4 高风险需求", "SHARED", false));

        assertThat(view.scope()).isEqualTo("SHARED");
        assertThat(view.isDefault()).isFalse();
    }

    @Test
    void sharedViewCannotBeTheDefault() {
        loginAs("PLATFORM_ADMIN", "平台管理员");

        assertThatThrownBy(() -> service.create(create("Q4 高风险需求", "SHARED", true)))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(400);
                    assertThat(ex.detail()).containsEntry("field", "isDefault");
                });
    }

    @Test
    void creatingADefaultClearsThePreviousDefaultInTheSameTransaction() {
        PoolViewEntity oldDefault = entity(5L, ME, "旧默认", "PRIVATE", true);
        when(repository.lockDefaults(TENANT, ME)).thenReturn(List.of(oldDefault));

        service.create(create("新默认", "PRIVATE", true));

        assertThat(oldDefault.getIsDefault()).isFalse();
        verify(repository).save(oldDefault);
    }

    // ------------------------------------------------------------------ read

    @Test
    void anotherUsersPrivateViewIsNotFound() {
        when(repository.findByTenantIdAndId(TENANT, 8L))
                .thenReturn(Optional.of(entity(8L, 77L, "别人的私货", "PRIVATE", false)));

        assertThatThrownBy(() -> service.detail(8L))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(404);
                    assertThat(ex.code()).isEqualTo("NOT_FOUND");
                });
    }

    @Test
    void crossTenantViewIsNotFound() {
        when(repository.findByTenantIdAndId(TENANT, 42L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.detail(42L))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.status()).isEqualTo(404));
    }

    @Test
    void resolveIsReadOnlyAndReturnsFlattenedParams() {
        PoolViewEntity row = new PoolViewEntity(TENANT, ME, "我的待评审", "PRIVATE",
                PoolViewViews.canonicalJson(Map.of(
                        "filters", Map.of("status", List.of("PENDING_REVIEW")),
                        "sort", Map.of("by", "priority", "desc", false))),
                false);
        row.setId(12L);
        when(repository.findByTenantIdAndId(TENANT, 12L)).thenReturn(Optional.of(row));

        PoolViewService.Resolution resolution = service.resolve(12L);

        assertThat(resolution.params()).containsEntry("status", "PENDING_REVIEW");
        assertThat(resolution.sortBy()).isEqualTo("priority");
        assertThat(resolution.sortDesc()).isFalse();
        // §3.2：打开视图不能写库、不能写审计、不能刷新 updated_at。
        verify(repository, never()).save(any());
        verify(repository, never()).saveAndFlush(any());
        verify(audit, never()).record(anyString(), anyString(), any(), any());
    }

    @Test
    void listHidesOtherPeoplesPrivateViews() {
        when(repository.findByTenantIdOrderByIdAsc(TENANT)).thenReturn(List.of(
                entity(1L, ME, "我的", "PRIVATE", false),
                entity(2L, 77L, "别人的", "PRIVATE", false),
                entity(3L, 77L, "共享的", "SHARED", false)));

        PoolViewViews.ListResponse response = service.list(null);

        assertThat(response.total()).isEqualTo(2);
        assertThat(response.items()).extracting(PoolViewViews.View::name)
                .containsExactly("我的", "共享的");
    }

    // ------------------------------------------------------------------ update / delete

    @Test
    void updatingSomeoneElsesSharedViewNeedsTheOwnerOrAnAdminRole() {
        when(repository.findByTenantIdAndId(TENANT, 3L))
                .thenReturn(Optional.of(entity(3L, 77L, "共享的", "SHARED", false)));

        assertThatThrownBy(() -> service.update(3L,
                new PoolViewViews.UpdateRequest("改名", null, null, null)))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(403);
                    assertThat(ex.code()).isEqualTo("NOT_VIEW_OWNER");
                });
    }

    @Test
    void settingTheDefaultThroughUpdateAuditsTheDefaultAction() {
        PoolViewEntity row = entity(4L, ME, "我的", "PRIVATE", false);
        when(repository.findByTenantIdAndId(TENANT, 4L)).thenReturn(Optional.of(row));

        PoolViewViews.View view = service.update(4L,
                new PoolViewViews.UpdateRequest(null, null, null, true));

        assertThat(view.isDefault()).isTrue();
        verify(audit).record(eq("POOL_VIEW_DEFAULT"), eq("pool_view"), eq(4L), any());
    }

    @Test
    void deletingSomeoneElsesPrivateViewIsNotFoundNotForbidden() {
        when(repository.findByTenantIdAndId(TENANT, 8L))
                .thenReturn(Optional.of(entity(8L, 77L, "别人的私货", "PRIVATE", false)));

        assertThatThrownBy(() -> service.delete(8L))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.status()).isEqualTo(404));
    }

    @Test
    void adminMayDeleteASharedViewOfAnotherOwner() {
        loginAs("PLATFORM_ADMIN", "平台管理员");
        PoolViewEntity row = entity(3L, 77L, "共享的", "SHARED", false);
        when(repository.findByTenantIdAndId(TENANT, 3L)).thenReturn(Optional.of(row));

        service.delete(3L);

        verify(repository).delete(row);
        verify(audit).record(eq("POOL_VIEW_DELETE"), eq("pool_view"), eq(3L), any());
    }

    @Test
    void defaultOnDeleteIsNotRequired() {
        PoolViewEntity row = entity(6L, ME, "我的", "PRIVATE", true);
        when(repository.findByTenantIdAndId(TENANT, 6L)).thenReturn(Optional.of(row));

        service.delete(6L);

        // 删掉默认视图是正常操作（R4 的「清除默认不能报错」），不需要先取消默认。
        verify(repository).delete(row);
    }

    @Test
    void invalidScopeIsRejected() {
        assertThatThrownBy(() -> service.list("EVERYTHING"))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(400);
                    assertThat(ex.detail()).containsEntry("field", "scope");
                });
    }

    @Test
    void sharedScopeListReturnsTheTenantWideSharedViews() {
        when(repository.findByTenantIdAndScopeOrderByIdAsc(TENANT, "SHARED")).thenReturn(List.of(
                entity(3L, 77L, "共享的", "SHARED", false)));

        PoolViewViews.ListResponse response = service.list("shared");

        assertThat(response.total()).isEqualTo(1);
        assertThat(response.items().get(0).owner()).isFalse();
    }

    @Test
    void emptyNameIsRejected() {
        assertThatThrownBy(() -> service.create(create("   ", "PRIVATE", false)))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(400);
                    assertThat(ex.detail()).containsEntry("field", "name");
                });
    }

    @Test
    void auditDetailCarriesTheViewIdentity() {
        service.create(create("我的待评审", "PRIVATE", false));

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<Map<String, Object>> captor =
                org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(audit).record(eq("POOL_VIEW_CREATE"), eq("pool_view"), eq(101L), captor.capture());

        // §5 R6：审计要能回答「谁动了哪个视图」——viewId/name/scope 三个键缺一不可。
        assertThat(captor.getValue()).containsEntry("viewId", 101L)
                .containsEntry("name", "我的待评审")
                .containsEntry("scope", "PRIVATE");
    }
}
