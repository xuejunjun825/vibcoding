package com.example.req.project;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import com.example.platform.contract.ScopeTier;
import com.example.req.sys.SysDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * r49 契约 §4/§5 的服务层校验：每条错误码一条用例 + 每条正常路径一条。
 *
 * <p>不连库：{@link SysDb} 由 {@link FakeDb} 替身喂结果，审计与项目服务是 Mockito 替身。
 * 这里验证的是「哪个入参触发哪个错误码」「正常路径把哪些值写进去」，SQL 文本本身由
 * curl 实测（scripts/project-model-verify.sh）覆盖。</p>
 */
class ProjectCatalogServiceTest {

    private static final long TENANT = 1L;
    private static final long USER = 7L;

    private final FakeDb db = new FakeDb();
    private final AuditService audit = mock(AuditService.class);
    private final ProjectService projects = mock(ProjectService.class);
    private final ProjectCatalogService service = new ProjectCatalogService(db, audit, projects);

    @BeforeEach
    void setUp() {
        TenantContext.set(DataScope.of(TENANT, ScopeTier.DOMAIN, Set.of(1L), null, USER, Set.of()));
        TenantContext.setPrincipal(new TenantContext.Principal(
                USER, "pm", "项目经理", "t1", "演示租户", List.of("PMO"), Set.of(1L), null));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------------ 项目组

    @Test
    @DisplayName("createGroup 成功：落库后用 id 回查并返回视图")
    void createGroupSucceeds() {
        db.insertId = 5L;
        db.rowResult = groupRow(5L, "PG-SUPPLY", "供应链平台组", "ACTIVE", 2L);

        ProjectViews.GroupView view = service.createGroup(
                new ProjectViews.CreateGroup("PG-SUPPLY", "供应链平台组", USER, "ACTIVE", "备注"));

        assertThat(view.id()).isEqualTo(5L);
        assertThat(view.code()).isEqualTo("PG-SUPPLY");
        assertThat(view.projectCount()).isEqualTo(2L);
        assertThat(db.inserts).hasSize(1);
        assertThat(db.inserts.get(0)).contains("INSERT INTO project_group");
    }

    @Test
    @DisplayName("createGroup 短码重复：409 DUPLICATE_CODE（唯一键由 DB 判定）")
    void createGroupDuplicateCode() {
        db.insertFailure = new DuplicateKeyException("uk_pg_code");

        assertThatThrownBy(() -> service.createGroup(
                new ProjectViews.CreateGroup("PG-SUPPLY", "供应链平台组", USER, "ACTIVE", "")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(409);
                    assertThat(api.code()).isEqualTo("DUPLICATE_CODE");
                });
    }

    @Test
    @DisplayName("createGroup 短码格式非法：400 VALIDATION_FAILED")
    void createGroupInvalidCode() {
        assertThatThrownBy(() -> service.createGroup(
                new ProjectViews.CreateGroup("pg lower", "供应链平台组", USER, "ACTIVE", "")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code())
                        .isEqualTo("VALIDATION_FAILED"));
    }

    @Test
    @DisplayName("createGroup 状态非法：400 INVALID_STATUS")
    void createGroupInvalidStatus() {
        assertThatThrownBy(() -> service.createGroup(
                new ProjectViews.CreateGroup("PG-SUPPLY", "供应链平台组", USER, "DELETED", "")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code())
                        .isEqualTo("INVALID_STATUS"));
    }

    @Test
    @DisplayName("group 不存在：404 GROUP_NOT_FOUND")
    void groupMissing() {
        db.rowResult = null;

        assertThatThrownBy(() -> service.group(99L))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(404);
                    assertThat(api.code()).isEqualTo("GROUP_NOT_FOUND");
                });
    }

    // ------------------------------------------------------------------ 产品 / 模块

    @Test
    @DisplayName("createModule 未指定产品：400 PRODUCT_REQUIRED（模块必须挂产品）")
    void createModuleRequiresProduct() {
        assertThatThrownBy(() -> service.createModule(
                new ProjectViews.CreateModule(null, "MOD-TRADE-ORDER", "下单", 1, "ACTIVE")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(400);
                    assertThat(api.code()).isEqualTo("PRODUCT_REQUIRED");
                });
    }

    @Test
    @DisplayName("createModule 产品不存在：404 PRODUCT_NOT_FOUND")
    void createModuleUnknownProduct() {
        db.rowResult = null;

        assertThatThrownBy(() -> service.createModule(
                new ProjectViews.CreateModule(3L, "MOD-TRADE-ORDER", "下单", 1, "ACTIVE")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(404);
                    assertThat(api.code()).isEqualTo("PRODUCT_NOT_FOUND");
                });
    }

    @Test
    @DisplayName("createModule 成功：写入 product_id 并回查")
    void createModuleSucceeds() {
        db.productRow = productRow(3L, "PRD-TRADE");
        db.moduleRow = new Object[]{9L, 3L, "MOD-TRADE-ORDER", "下单", 1, "ACTIVE"};
        db.insertId = 9L;

        ProjectViews.ModuleView view = service.createModule(
                new ProjectViews.CreateModule(3L, "MOD-TRADE-ORDER", "下单", 1, "ACTIVE"));

        assertThat(view.productId()).isEqualTo(3L);
        assertThat(view.name()).isEqualTo("下单");
        assertThat(db.inserts.get(db.inserts.size() - 1)).contains("INSERT INTO module");
    }

    @Test
    @DisplayName("module 不存在：404 MODULE_NOT_FOUND")
    void moduleMissing() {
        db.rowResult = null;

        assertThatThrownBy(() -> service.module(77L))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(404);
                    assertThat(api.code()).isEqualTo("MODULE_NOT_FOUND");
                });
    }

    // ------------------------------------------------------------------ R4 / R5

    @Test
    @DisplayName("R4：项目未启用该产品 → 400 PRODUCT_NOT_IN_PROJECT（detail 带 projectId/productId）")
    void productNotEnabledOnProject() {
        db.countResult = 0L;

        assertThatThrownBy(() -> service.requireProductInProject(1L, 3L))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(400);
                    assertThat(api.code()).isEqualTo("PRODUCT_NOT_IN_PROJECT");
                    assertThat(api.detail()).containsEntry("projectId", 1L)
                            .containsEntry("productId", 3L);
                });
    }

    @Test
    @DisplayName("R4：项目已启用该产品 → 通过")
    void productEnabledOnProject() {
        db.countResult = 1L;

        service.requireProductInProject(1L, 3L);

        assertThat(db.counts).hasSize(1);
        assertThat(db.counts.get(0)).contains("project_product").contains("active = 1");
    }

    @Test
    @DisplayName("R5：模块的父产品 ≠ 需求产品 → 400 MODULE_MISMATCH")
    void moduleProductMismatch() {
        db.moduleRow = new Object[]{9L, 4L, "MOD-STOCK-IN", "入库", 1, "ACTIVE"};

        assertThatThrownBy(() -> service.requireModuleMatchesProduct(9L, 3L))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(400);
                    assertThat(api.code()).isEqualTo("MODULE_MISMATCH");
                    assertThat(api.detail()).containsEntry("moduleProductId", 4L)
                            .containsEntry("productId", 3L);
                });
    }

    @Test
    @DisplayName("R5：模块与产品同属一个产品 → 通过")
    void moduleProductMatches() {
        db.moduleRow = new Object[]{9L, 3L, "MOD-TRADE-ORDER", "下单", 1, "ACTIVE"};

        service.requireModuleMatchesProduct(9L, 3L);

        assertThat(db.rowSql).contains("FROM module");
    }

    @Test
    @DisplayName("R5：只挂模块不指定产品 → 400 MODULE_MISMATCH")
    void moduleWithoutProduct() {
        db.moduleRow = new Object[]{9L, 3L, "MOD-TRADE-ORDER", "下单", 1, "ACTIVE"};

        assertThatThrownBy(() -> service.requireModuleMatchesProduct(9L, null))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code())
                        .isEqualTo("MODULE_MISMATCH"));
    }

    // ------------------------------------------------------------------ 替身

    private static Object[] productRow(long id, String code) {
        return new Object[]{id, code, "产品", USER, "ACTIVE", "", 0L, LocalDateTime.now()};
    }

    private static Object[] groupRow(long id, String code, String name, String status, long count) {
        return new Object[]{id, code, name, USER, status, "", count, LocalDateTime.now()};
    }

    /** 只实现被测代码用到的方法；其余保持 SysDb 的语义（不连库即可）。 */
    private static final class FakeDb extends SysDb {

        private Object[] rowResult;
        private Object[] productRow;
        private Object[] moduleRow;
        private RuntimeException insertFailure;
        private long insertId = 1L;
        private long countResult;
        private final List<String> inserts = new java.util.ArrayList<>();
        private final List<String> counts = new java.util.ArrayList<>();
        private String rowSql = "";

        @Override
        public Optional<Object[]> row(String sql, Object... params) {
            rowSql = sql;
            if (sql.contains("FROM product")) {
                return Optional.ofNullable(productRow);
            }
            if (sql.contains("FROM module")) {
                return Optional.ofNullable(moduleRow);
            }
            return Optional.ofNullable(rowResult);
        }

        @Override
        public List<Object[]> rows(String sql, Object... params) {
            return List.of();
        }

        @Override
        public List<Object> scalars(String sql, Object... params) {
            return List.of();
        }

        @Override
        public long count(String sql, Object... params) {
            counts.add(sql);
            return countResult;
        }

        @Override
        public int update(String sql, Object... params) {
            return 1;
        }

        @Override
        public long insert(String sql, Object... params) {
            if (insertFailure != null) {
                throw insertFailure;
            }
            inserts.add(sql);
            return insertId;
        }
    }
}
