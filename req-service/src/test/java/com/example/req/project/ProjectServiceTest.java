package com.example.req.project;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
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
import com.example.req.sys.SysDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * r49-g1：项目的项目组 / 项目线 / 外协厂商 / 起止日期。
 *
 * <p>校验的重点不是「字段存进去了」，而是<b>判定用的是改完之后的项目</b>：只改名字的 PUT 不能把
 * 已有的 VENDOR 项目判成「缺厂商」，改成 SELF 则必须把 vendor_id 清空，否则外协项目会被静默
 * 留在 SELF 条线上。</p>
 */
class ProjectServiceTest {

    private static final long TENANT = 1L;
    private static final long USER = 7L;
    private static final long PROJECT = 100L;
    private static final long GROUP = 3L;
    private static final long VENDOR = 1L;

    private final FakeDb db = new FakeDb();
    private final AuditService audit = mock(AuditService.class);
    private final ProjectService service = new ProjectService(db, audit);

    @BeforeEach
    void setUp() {
        TenantContext.set(DataScope.of(TENANT, ScopeTier.TENANT, Set.of(), null, USER, Set.of()));
        TenantContext.setPrincipal(new TenantContext.Principal(USER, "admin", "管理员", "t1", "演示租户",
                List.of("PLATFORM_ADMIN"), Set.of(), null));
        db.existingGroup = GROUP;
        db.existingVendor = VENDOR;
        db.seedProject();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------------ 创建

    @Test
    @DisplayName("建 VENDOR 项目：组/线/厂商/起止全部落库并回读")
    void createVendorProject() {
        ProjectViews.ProjectView view = service.create(new ProjectViews.CreateProject(
                "PRJ-G1", "门禁外协项目", 3L, 2L, GROUP, "VENDOR", VENDOR,
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 6, 30)));

        assertThat(view.code()).isEqualTo("PRJ-G1");
        assertThat(view.groupId()).isEqualTo(GROUP);
        assertThat(view.groupName()).isEqualTo("供应链平台组");
        assertThat(view.line()).isEqualTo("VENDOR");
        assertThat(view.vendorId()).isEqualTo(VENDOR);
        assertThat(view.vendorName()).isEqualTo("甲方科技");
        assertThat(view.startDate()).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(view.endDate()).isEqualTo(LocalDate.of(2026, 6, 30));
        // 落库参数：0 tenant,1 code,2 name,3 domain,4 owner,5 group,6 line,7 vendor,8 start,9 end
        assertThat(db.lastInsertArgs[5]).isEqualTo(GROUP);
        assertThat(db.lastInsertArgs[6]).isEqualTo("VENDOR");
        assertThat(db.lastInsertArgs[7]).isEqualTo(VENDOR);
    }

    @Test
    @DisplayName("建 SELF 项目时带了 vendorId：被忽略并落库为 NULL")
    void createSelfIgnoresVendor() {
        ProjectViews.ProjectView view = service.create(new ProjectViews.CreateProject(
                "PRJ-G2", "门禁自研项目", 3L, 2L, GROUP, "SELF", VENDOR, null, null));

        assertThat(view.line()).isEqualTo("SELF");
        assertThat(view.vendorId()).isNull();
        assertThat(view.vendorName()).isNull();
        assertThat(db.lastInsertArgs[7]).isNull();
    }

    @Test
    @DisplayName("line 缺省 = SELF")
    void createDefaultsToSelf() {
        ProjectViews.ProjectView view = service.create(new ProjectViews.CreateProject(
                "PRJ-G3", "门禁默认线", 3L, 2L, GROUP, null, null, null, null));

        assertThat(view.line()).isEqualTo("SELF");
        assertThat(db.lastInsertArgs[6]).isEqualTo("SELF");
    }

    @Test
    @DisplayName("项目组不存在：400 GROUP_NOT_FOUND")
    void createUnknownGroup() {
        db.existingGroup = null;

        assertThatThrownBy(() -> service.create(new ProjectViews.CreateProject(
                "PRJ-G4", "门禁坏组", 3L, 2L, 99L, "SELF", null, null, null)))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("GROUP_NOT_FOUND"));
    }

    @Test
    @DisplayName("line 非法：400 INVALID_LINE")
    void createInvalidLine() {
        assertThatThrownBy(() -> service.create(new ProjectViews.CreateProject(
                "PRJ-G5", "门禁坏线", 3L, 2L, GROUP, "OUTSOURCE", null, null, null)))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("INVALID_LINE"));
    }

    @Test
    @DisplayName("VENDOR 缺厂商：400 VENDOR_REQUIRED")
    void createVendorWithoutVendor() {
        assertThatThrownBy(() -> service.create(new ProjectViews.CreateProject(
                "PRJ-G6", "门禁缺厂商", 3L, 2L, GROUP, "VENDOR", null, null, null)))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("VENDOR_REQUIRED"));
    }

    @Test
    @DisplayName("厂商不存在或停用：400 VENDOR_NOT_FOUND")
    void createUnknownVendor() {
        db.existingVendor = null;

        assertThatThrownBy(() -> service.create(new ProjectViews.CreateProject(
                "PRJ-G7", "门禁坏厂商", 3L, 2L, GROUP, "VENDOR", VENDOR, null, null)))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("VENDOR_NOT_FOUND"));
    }

    @Test
    @DisplayName("起止日期倒置：400 INVALID_DATE_RANGE")
    void createInvalidDateRange() {
        assertThatThrownBy(() -> service.create(new ProjectViews.CreateProject(
                "PRJ-G8", "门禁坏日期", 3L, 2L, GROUP, "SELF", null,
                LocalDate.of(2026, 6, 1), LocalDate.of(2026, 1, 1))))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("INVALID_DATE_RANGE"));
    }

    // ------------------------------------------------------------------ 更新

    @Test
    @DisplayName("把自研项目改成外协：组/厂商/日期一起落库")
    void updateToVendor() {
        ProjectViews.ProjectView view = service.update(PROJECT, new ProjectViews.UpdateProject(
                "改名后的项目", 2L, "ACTIVE", GROUP, "VENDOR", VENDOR,
                LocalDate.of(2026, 2, 1), LocalDate.of(2026, 8, 31)));

        assertThat(view.name()).isEqualTo("改名后的项目");
        assertThat(view.line()).isEqualTo("VENDOR");
        assertThat(view.vendorId()).isEqualTo(VENDOR);
        assertThat(view.groupId()).isEqualTo(GROUP);
        assertThat(view.startDate()).isEqualTo(LocalDate.of(2026, 2, 1));
        assertThat(db.lastUpdateArgs[4]).isEqualTo("VENDOR");
        assertThat(db.lastUpdateArgs[5]).isEqualTo(VENDOR);
    }

    @Test
    @DisplayName("外协项目只改名字：沿用原厂商，不判 VENDOR_REQUIRED")
    void updateVendorProjectKeepsVendor() {
        db.seedVendorProject();

        ProjectViews.ProjectView view = service.update(PROJECT, new ProjectViews.UpdateProject(
                "只改名字", 2L, "ACTIVE", null, null, null, null, null));

        assertThat(view.line()).isEqualTo("VENDOR");
        assertThat(view.vendorId()).isEqualTo(VENDOR);
        assertThat(db.lastUpdateArgs[5]).isEqualTo(VENDOR);
    }

    @Test
    @DisplayName("外协项目改成自研：vendor_id 清空")
    void updateVendorToSelfClearsVendor() {
        db.seedVendorProject();

        ProjectViews.ProjectView view = service.update(PROJECT, new ProjectViews.UpdateProject(
                "转自研", 2L, "ACTIVE", null, "SELF", null, null, null));

        assertThat(view.line()).isEqualTo("SELF");
        assertThat(view.vendorId()).isNull();
        assertThat(db.lastUpdateArgs[5]).isNull();
    }

    @Test
    @DisplayName("更新时 line 非法：400 INVALID_LINE")
    void updateInvalidLine() {
        assertThatThrownBy(() -> service.update(PROJECT, new ProjectViews.UpdateProject(
                "坏线", 2L, "ACTIVE", null, "OUTSOURCE", null, null, null)))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("INVALID_LINE"));
    }

    @Test
    @DisplayName("更新成 VENDOR 但缺厂商：400 VENDOR_REQUIRED")
    void updateToVendorWithoutVendor() {
        assertThatThrownBy(() -> service.update(PROJECT, new ProjectViews.UpdateProject(
                "缺厂商", 2L, "ACTIVE", null, "VENDOR", null, null, null)))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("VENDOR_REQUIRED"));
    }

    @Test
    @DisplayName("更新时项目组不存在：400 GROUP_NOT_FOUND")
    void updateUnknownGroup() {
        db.existingGroup = null;

        assertThatThrownBy(() -> service.update(PROJECT, new ProjectViews.UpdateProject(
                "坏组", 2L, "ACTIVE", 99L, null, null, null, null)))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("GROUP_NOT_FOUND"));
    }

    @Test
    @DisplayName("更新时厂商不存在：400 VENDOR_NOT_FOUND")
    void updateUnknownVendor() {
        db.existingVendor = null;

        assertThatThrownBy(() -> service.update(PROJECT, new ProjectViews.UpdateProject(
                "坏厂商", 2L, "ACTIVE", null, "VENDOR", VENDOR, null, null)))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("VENDOR_NOT_FOUND"));
    }

    @Test
    @DisplayName("只改结束日期也要按生效区间校验：400 INVALID_DATE_RANGE")
    void updateInvalidDateRangeAgainstCurrentStart() {
        db.seedProject();
        db.put("startDate", LocalDate.of(2026, 3, 1));

        assertThatThrownBy(() -> service.update(PROJECT, new ProjectViews.UpdateProject(
                "坏日期", 2L, "ACTIVE", null, null, null, null, LocalDate.of(2026, 2, 1))))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("INVALID_DATE_RANGE"));
    }

    @Test
    @DisplayName("项目列表：同一条 JOIN 带出组名与厂商名（一次查询，不在循环里回查）")
    void listCarriesGroupAndVendor() {
        db.seedVendorProject();

        List<ProjectViews.ProjectView> rows = service.list(null);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).groupId()).isEqualTo(GROUP);
        assertThat(rows.get(0).groupCode()).isEqualTo("PG-SUPPLY");
        assertThat(rows.get(0).groupName()).isEqualTo("供应链平台组");
        assertThat(rows.get(0).line()).isEqualTo("VENDOR");
        assertThat(rows.get(0).vendorName()).isEqualTo("甲方科技");
    }

    // ------------------------------------------------------------------ fake

    /**
     * 只实现项目这条读路径的四条 SQL：组存在性、厂商存在性、读项目、建/改项目。
     *
     * <p>刻意让 {@code row()} 认识列清单（{@code FROM project p}）而不是返回固定行——这样
     * 「create 之后回读」与「update 之后再回读」走的是同一个 {@code toView}，下标错位会在这里
     * 直接变成字段错值，而不是等到页面上才发现。</p>
     */
    private static final class FakeDb extends SysDb {

        private Long existingGroup;
        private Long existingVendor;
        private long nextId = PROJECT;
        private String lastInsertSql;
        private Object[] lastInsertArgs;
        private String lastUpdateSql;
        private Object[] lastUpdateArgs;
        private final Map<String, Object> project = new LinkedHashMap<>();

        void seedProject() {
            project.clear();
            put("id", PROJECT);
            put("code", "PRJ-OLD");
            put("name", "旧项目");
            put("domainId", 3L);
            put("ownerUserId", 2L);
            put("status", "ACTIVE");
            put("groupId", null);
            put("line", "SELF");
            put("vendorId", null);
            put("startDate", null);
            put("endDate", null);
        }

        void seedVendorProject() {
            seedProject();
            put("groupId", GROUP);
            put("line", "VENDOR");
            put("vendorId", VENDOR);
        }

        private void put(String key, Object value) {
            project.put(key, value);
        }

        @Override
        public Optional<Object[]> row(String sql, Object... params) {
            if (sql.contains("FROM project_group")) {
                return existingGroup == null ? Optional.empty()
                        : Optional.of(new Object[]{params[0]});
            }
            if (sql.contains("FROM sys_vendor")) {
                return existingVendor == null ? Optional.empty()
                        : Optional.of(new Object[]{params[0]});
            }
            if (sql.contains("FROM project p")) {
                return Optional.of(viewRow());
            }
            return Optional.empty();
        }

        @Override
        public List<Object[]> rows(String sql, Object... params) {
            List<Object[]> result = new ArrayList<>();
            result.add(viewRow());
            return result;
        }

        @Override
        public long insert(String sql, Object... params) {
            lastInsertSql = sql;
            lastInsertArgs = params;
            project.clear();
            put("id", nextId);
            put("code", params[1]);
            put("name", params[2]);
            put("domainId", params[3]);
            put("ownerUserId", params[4]);
            put("status", "ACTIVE");
            put("groupId", params[5]);
            put("line", params[6]);
            put("vendorId", params[7]);
            put("startDate", params[8]);
            put("endDate", params[9]);
            return nextId;
        }

        @Override
        public int update(String sql, Object... params) {
            lastUpdateSql = sql;
            lastUpdateArgs = params;
            put("name", params[0]);
            put("ownerUserId", params[1]);
            put("status", params[2]);
            put("groupId", params[3]);
            put("line", params[4]);
            put("vendorId", params[5]);
            put("startDate", params[6]);
            put("endDate", params[7]);
            return 1;
        }

        private Object[] viewRow() {
            Object groupId = project.get("groupId");
            Object vendorId = project.get("vendorId");
            return new Object[]{
                    project.get("id"),
                    project.get("code"),
                    project.get("name"),
                    project.get("domainId"),
                    project.get("ownerUserId"),
                    project.get("status"),
                    LocalDateTime.of(2026, 1, 1, 0, 0),
                    groupId,
                    groupId == null ? null : "PG-SUPPLY",
                    groupId == null ? null : "供应链平台组",
                    project.get("line"),
                    vendorId,
                    vendorId == null ? null : "甲方科技",
                    project.get("startDate"),
                    project.get("endDate"),
            };
        }
    }
}
