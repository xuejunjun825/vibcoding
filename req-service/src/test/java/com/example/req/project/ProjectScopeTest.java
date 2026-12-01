package com.example.req.project;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.example.platform.common.error.ApiException;
import com.example.platform.common.security.PermissionService;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import com.example.platform.contract.ScopeTier;
import com.example.req.sys.SysDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * r49 契约 §4/§5 的项目级隔离判定：{@code X-Project-Id} 三档语义 + 404/403 两个错误码。
 *
 * <p>这里只测 Java 侧判定；「过滤确实进了 SQL」由 {@link #predicateJoinsScopeConditions()} 锁住
 * 条件文本，真正的 SQL 结果由 curl 实测（S4/S5/S7）覆盖。</p>
 */
class ProjectScopeTest {

    private static final long TENANT = 1L;
    private static final long USER = 7L;
    private static final long PROJECT = 42L;

    private final FakeDb db = new FakeDb();
    private final PermissionService permissions = mock(PermissionService.class);
    private final ProjectScope scope = new ProjectScope(db, permissions);

    @AfterEach
    void tearDown() {
        scope.end();
        TenantContext.clear();
    }

    @Test
    @DisplayName("X-Project-Id 非数字：400 INVALID_PROJECT_HEADER")
    void invalidHeader() {
        domainUser(false);

        assertThatThrownBy(() -> scope.begin("abc"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(400);
                    assertThat(api.code()).isEqualTo("INVALID_PROJECT_HEADER");
                });
    }

    @Test
    @DisplayName("X-Project-Id 指向非成员项目：403 PROJECT_FORBIDDEN")
    void foreignProjectHeader() {
        domainUser(false);
        db.memberOf = Set.of();

        assertThatThrownBy(() -> scope.begin(String.valueOf(PROJECT)))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(403);
                    assertThat(api.code()).isEqualTo("PROJECT_FORBIDDEN");
                });
    }

    @Test
    @DisplayName("成员带 X-Project-Id：可见集收窄到该项目")
    void memberHeaderNarrowsFilter() {
        domainUser(false);
        db.memberOf = Set.of(PROJECT);

        scope.begin(String.valueOf(PROJECT));

        assertThat(scope.filter().restricted()).isTrue();
        assertThat(scope.filter().projectIds()).containsExactly(PROJECT);
    }

    @Test
    @DisplayName("不带头的非管理者：按「我参与的活跃项目」过滤，空集合仍受限")
    void noHeaderUsesVisibleProjects() {
        domainUser(false);
        db.visible = new ArrayList<>(List.of(1L, 2L));

        scope.begin(null);

        assertThat(scope.filter().restricted()).isTrue();
        assertThat(scope.filter().projectIds()).containsExactly(1L, 2L);

        db.visible = new ArrayList<>();
        ProjectScope empty = new ProjectScope(db, permissions);
        empty.begin(null);
        assertThat(empty.filter().restricted()).isTrue();
        assertThat(empty.filter().projectIds()).isEmpty();
        // 空集合不能渲染成 IN ()（MySQL 语法错误）：bind 必须换成占位 0。
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        empty.bind(empty.filter(), params);
        assertThat(params.get(ProjectScope.ProjectQueryParams.IDS)).isEqualTo(List.of(0L));
        empty.end();
    }

    @Test
    @DisplayName("管理者（TENANT 档）：不受项目限制，带别人的头也不 403")
    void managerIsUnrestricted() {
        TenantContext.set(DataScope.system(TENANT));
        TenantContext.setPrincipal(principal("admin", List.of("PLATFORM_ADMIN")));

        assertThatCode(() -> scope.begin(String.valueOf(PROJECT))).doesNotThrowAnyException();

        ProjectScope fresh = new ProjectScope(db, permissions);
        fresh.begin(null);
        assertThat(fresh.filter().restricted()).isFalse();
        assertThat(fresh.filter().projectIds()).isEmpty();
        fresh.end();
    }

    @Test
    @DisplayName("管理者（持 project:manage）：不受项目限制")
    void managerByFunction() {
        domainUser(false);
        when(permissions.canFunction(ProjectScope.MANAGE_FUNCTION)).thenReturn(true);

        scope.begin(null);

        assertThat(scope.filter().restricted()).isFalse();
    }

    @Test
    @DisplayName("项目过滤与 scope 条件是可叠加的 AND（R7）")
    void predicateJoinsScopeConditions() {
        domainUser(false);
        db.visible = new ArrayList<>(List.of(1L));

        scope.begin(null);
        ProjectScope.Filter filter = scope.filter();
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        scope.bind(filter, params);

        assertThat(scope.predicate("r"))
                .isEqualTo("(:__projRestricted = FALSE OR r.project_id IS NULL"
                        + " OR r.project_id IN (:__projIds))");
        assertThat(params)
                .containsEntry(ProjectScope.ProjectQueryParams.RESTRICTED, true)
                .containsEntry(ProjectScope.ProjectQueryParams.IDS, List.of(1L));
    }

    @Test
    @DisplayName("详情：非成员读别人项目的行 → 404 NOT_FOUND（与不存在不可区分）")
    void requireRowVisibleHidesForeignRow() {
        domainUser(false);
        db.visible = new ArrayList<>(List.of(1L));

        assertThatThrownBy(() -> scope.requireRowVisible(PROJECT))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(404);
                    assertThat(api.code()).isEqualTo("NOT_FOUND");
                });
        assertThatCode(() -> scope.requireRowVisible(null)).doesNotThrowAnyException();
        assertThatCode(() -> scope.requireRowVisible(1L)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("单行判定：管理者全见、历史行全见、其余看集合")
    void rowVisibleMatrix() {
        assertThat(ProjectScope.rowVisible(true, List.of(), PROJECT)).isTrue();
        assertThat(ProjectScope.rowVisible(false, List.of(), null)).isTrue();
        assertThat(ProjectScope.rowVisible(false, List.of(PROJECT), PROJECT)).isTrue();
        assertThat(ProjectScope.rowVisible(false, List.of(1L), PROJECT)).isFalse();
    }

    // ------------------------------------------------------------------ 替身

    private void domainUser(boolean manager) {
        TenantContext.set(DataScope.of(TENANT, ScopeTier.DOMAIN, Set.of(1L), null, USER, Set.of()));
        TenantContext.setPrincipal(principal("dev1", List.of("DEV")));
        when(permissions.canFunction(ProjectScope.MANAGE_FUNCTION)).thenReturn(manager);
    }

    private static TenantContext.Principal principal(String username, List<String> roles) {
        return new TenantContext.Principal(USER, username, username, "t1", "演示租户", roles,
                Set.of(1L), null);
    }

    private static final class FakeDb extends SysDb {

        private Set<Long> memberOf = Set.of();
        private List<Long> visible = new ArrayList<>();

        @Override
        public long count(String sql, Object... params) {
            long projectId = params.length > 1 ? ((Number) params[1]).longValue() : -1L;
            return memberOf.contains(projectId) ? 1L : 0L;
        }

        @Override
        public List<Object> scalars(String sql, Object... params) {
            return new ArrayList<>(visible);
        }
    }
}
