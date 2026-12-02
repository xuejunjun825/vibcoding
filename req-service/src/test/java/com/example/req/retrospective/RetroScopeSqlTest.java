package com.example.req.retrospective;

import java.util.Set;

import com.example.platform.common.scope.ScopeSql;
import com.example.platform.common.scope.SqlPredicate;
import com.example.platform.contract.DataScope;
import com.example.platform.contract.ScopeTier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 复盘单在 ScopeSql 里的可见性契约（Lead m00754 S7-2/S7-3）。
 *
 * <p>附件锚点走 {@code /*scope:r*}{@code /}，所以这条派生谓词必须同时覆盖「我是负责人」与
 * 「关联需求指派给我方」，并且把 {@code __scopeUser} 一起绑上——之前只写了谓词没绑参数，
 * 上线后表现为上传附件 500（No value supplied for __scopeUser）。</p>
 */
class RetroScopeSqlTest {

    @Test
    @DisplayName("厂商档：owner 或关联需求 assignee_vendor_id，且 __scopeUser 必须绑值")
    void vendorPredicateCoversOwnerAndLinkedRequirement() {
        DataScope vendor = new DataScope(1L, ScopeTier.VENDOR, Set.of(), 77L, 5L, Set.of());
        SqlPredicate predicate = ScopeSql.forTable("retrospective", "r", vendor);

        assertThat(predicate.sql())
                .contains("r.owner_user_id = :__scopeUser")
                .contains("retro_requirement")
                .contains("assignee_vendor_id = :__scopeVendor")
                .contains("r.tenant_id = :__scopeTenant");
        assertThat(predicate.params())
                .containsEntry("__scopeUser", 5L)
                .containsEntry("__scopeVendor", 77L)
                .containsEntry("__scopeTenant", 1L);
    }

    @Test
    @DisplayName("租户档：只加租户谓词，不引入厂商/用户参数")
    void tenantPredicateOnlyHasTenant() {
        DataScope tenant = new DataScope(1L, ScopeTier.TENANT, Set.of(), null, 5L, Set.of());
        SqlPredicate predicate = ScopeSql.forTable("retrospective", "r", tenant);

        assertThat(predicate.sql()).isEqualTo("r.tenant_id = :__scopeTenant");
        assertThat(predicate.params()).containsOnlyKeys("__scopeTenant");
    }

    @Test
    @DisplayName("域档：叠加 domain_id 谓词，不因厂商派生丢掉域限制")
    void domainPredicateStaysOnTop() {
        DataScope domain = new DataScope(1L, ScopeTier.DOMAIN, Set.of(9L), null, 5L, Set.of());
        SqlPredicate predicate = ScopeSql.forTable("retrospective", "r", domain);

        assertThat(predicate.sql()).contains("r.domain_id IN (:__scopeDomains)");
        assertThat(predicate.params()).containsEntry("__scopeDomains", Set.of(9L));
    }
}
