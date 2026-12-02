package com.example.req.seed;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.example.platform.contract.ActionRegistry;
import com.example.platform.contract.MenuRegistry;
import com.example.platform.contract.PermissionMatrix;
import com.example.req.sys.SysDb;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Derives the three permission layers from the registries and writes them into the database.
 *
 * <p>V12 creates the tables but inserts no rows, because the {@code 1848} rows per tenant are a
 * function of the code, not constants: {@code FUNCTION} comes from {@link PermissionMatrix},
 * {@code MENU} and {@code ACTION} from the function codes {@link MenuRegistry} and
 * {@link ActionRegistry} bind to each page / action (empty binding means {@code ALLOW}, which is
 * how the four pages with no function code stay visible). Writing the rows as SQL would force a
 * migration edit — and a Flyway checksum change — every time a page is added; here a new page is
 * picked up by the next seed run. This is the only implementation of that derivation: the tests
 * and {@code s2} recompute expectations independently and compare, so a second copy of the formula
 * cannot drift away from this one.</p>
 *
 * <p>{@link #preset(String)} is the single source of truth for "what the built-in roles look like
 * out of the box". All three write paths use it: {@code RbacBootstrap} on startup, {@code
 * TenantProvisioner} when a tenant is created, and {@code DemoResetService} when the demo data is
 * reset. Being {@code static} and side-effect free is what lets a unit test assert the 168-row
 * shape without a database.</p>
 *
 * <p>Writes are {@code INSERT IGNORE}, never {@code REPLACE}: an existing row always wins, so a
 * restart does not silently reset a grid an administrator has edited back to the preset. The
 * unique key {@code uk_rp} makes that idempotent, and it is also why a {@code DENY} is stored as a
 * row rather than expressed by the absence of one — otherwise "explicitly denied" and "this
 * version has never heard of the code" would be indistinguishable, and a preset flip would
 * resurrect permissions nobody granted.</p>
 */
@Component
public class RbacSeeder {

    private static final Logger log = LoggerFactory.getLogger(RbacSeeder.class);

    /** Row count per statement. 1848 rows × 5 params stays far below MySQL's placeholder limit. */
    private static final int CHUNK = 200;

    static final String FUNCTION = "FUNCTION";
    static final String MENU = "MENU";
    static final String ACTION = "ACTION";

    /**
     * 角色 × 动作的显式 DENY 覆盖：唯一一处「动作不只是功能码的函数」。
     *
     * <p>为什么在这里而不在 {@link PermissionMatrix}：那个类的契约是「角色 × 60 功能码」，运行时不读
     * 它；动作覆盖是角色×动作的第二个维度，塞进矩阵会把网格契约与 s2 的 max 公式一起改掉。放在种子
     * 派生层，三条写入口（启动自愈 / 建租户 / 演示重置）自动一致，且只有这一份清单。</p>
     *
     * <p>r24 的 11 条全部属于 VENDOR_PM：它靠 4 个页面准入键（{@code release:plan} /
     * {@code task:manage} / {@code case:manage} / {@code plan:manage}）才能看见版本、迭代、用例与
     * 测试计划页，而 max 派生会顺带把这些页上的 4+6+1 个写动作一起点亮。厂商项目经理要跟踪交付，
     * 不审批版本、不新建/指派/关闭任务与迭代、不改用例——所以逐条显式 DENY。</p>
     *
     * <p>r40 再补 2 条（11→13）：两个变更动作的 functionCodes 是 any-of，
     * {@code req.action.change_apply} 的 {@code req:deliver} 厂商项目经理本来就有（它是交付跟踪
     * 角色），只在功能码层派生会把它放行；而「谁能应用变更」是需求内容的写权限，厂商不能自己
     * 批准自己的变更。这里必须在预置层显式 DENY，路由表的动作规则才有意义。</p>
     */
    /**
     * 角色 × 动作的显式 ALLOW 覆盖（r50 起）：与 DENY 覆盖对称，专门解决
     * 「动作挂的功能码在这个角色上是 DENY，但契约要求这个动作放行」的情况。
     *
     * <p>r50 的具体来由：{@code customfield.action.manage} 按契约挂 {@code org:manage}，
     * 而 {@code org:manage} 在矩阵里只由 PLATFORM_ADMIN（catch-all）持有；契约同时要求 PMO 也能
     * 维护自定义字段。两条路里选了这一条：
     * <ul>
     *   <li>把 {@code org:manage} 加给 PMO —— 会顺带点亮组织/用户/角色/厂商四张管理页和
     *       11 个写动作，等于让 PMO 变成平台管理员，明显超出「维护自定义字段」；</li>
     *   <li>矩阵不新增功能码（契约 §10 明确不做），只在动作层给 PMO 开口子 —— 影响面恰好是
     *       这一格。</li>
     * </ul>
     * 因此这里只放一条：PMO × {@code customfield.action.manage} → ALLOW。</p>
     */
    private static final Map<String, Set<String>> ACTION_ALLOW_OVERRIDES = Map.of(
            "PMO", Set.of("customfield.action.manage"),
            // r53：req.action.sprint_assign 挂 req:deliver，而 PRODUCT（PM）对 req:deliver 是 DENY；
            // 契约 §6 要求 PM 也能把需求挂入/移出迭代，所以只给这一格开口子，不动 req:deliver 本身
            // （否则会顺带点亮「开始开发/提交交付/合并/完成」四个动作）。
            // r54：req.action.pool_view_manage 挂 notification:read，而 PRODUCT 对它是 RESTRICTED
            // （「参与类」功能码在 PM 身上带收窄语义）。契约 §6 要求 11 个角色都是 ALLOW，
            // 因此给 PM 显式开口子——只影响这一格，notification:read 本身仍是 RESTRICTED。
            "PRODUCT", Set.of("req.action.sprint_assign", "req.action.pool_view_manage"));

    /**
     * 角色 × 菜单页的显式 ALLOW 覆盖（r50 起）：与 ACTION 的 ALLOW 覆盖配对使用，缺一不可。
     *
     * <p>{@code PermissionService} 的三层判定里 <b>MENU 在 ACTION 之前</b>，且页面级 DENY 会
     * 「既藏入口也拒调用」——只给 PMO 动作放行、页面仍 DENY 的话，那个 ALLOW 永远走不到，
     * 属于「配了但不生效」的死配置。所以 {@code admin.custom-fields} 这一页必须同时开口子。</p>
     *
     * <p>影响面：只有 PMO 看到这一个设置页；PMO 不会因此看到组织/用户/角色/厂商四张页（那四张
     * 仍按 {@code org:manage} 派生为 DENY）。</p>
     */
    private static final Map<String, Set<String>> MENU_ALLOW_OVERRIDES = Map.of(
            "PMO", Set.of("admin.custom-fields"));

    /**
     * 角色 × 动作的显式 RESTRICTED 覆盖（r53 起）：ALLOW 与 DENY 之间的第三档。
     *
     * <p>为什么需要它：{@code req.action.sprint_assign} 挂 {@code req:deliver}，DEV 对
     * {@code req:deliver} 是 ALLOW，若只靠派生会得到「研发能把任意需求挂进迭代」；契约 §6 要求
     * 「DEV RESTRICTED（只能操作自己负责的需求）」，而矩阵只有 4 档、没有「按行归属收窄」的表达力。
     * 这和 r48 用 DENY 覆盖表达「基线不是研发职责」是同一手法，只是档位不同。</p>
     *
     * <p>落库仍然是 ACTION 行、access='RESTRICTED'：PermissionService 的 min/max 传播会把
     * RESTRICTED 当成「通过但收窄」，路由表放行、服务层再用 {@code ownerUserId/reporterId}
     * 收口（见 {@code RequirementSprintService}）。</p>
     */
    private static final Map<String, Set<String>> ACTION_RESTRICT_OVERRIDES = Map.of(
            // r55 遗留缺陷处置：契约 §5 R8 要的是「DEV 能处置、但只能处置自己名下缺陷」。
            // 职能码 defect:handle 对 DEV 是 ALLOW（研发本来就要处理缺陷），若直接推导，
            // 一个研发就能改别人（甚至别的组）的处置单；RESTRICTED 表达「通过但收窄」，
            // 路由层照常放行，服务层再按 defect.handler_id 收口（同 req.action.sprint_assign 的手法）。
            "DEV", Set.of("req.action.sprint_assign", "defect.action.disposition"));

    private static final Map<String, Set<String>> ACTION_DENY_OVERRIDES = Map.of(
            // r47 重复合并：req:review 的 ALLOW 集是 PLATFORM_ADMIN / PMO / PRODUCT /
            // SUB_BUSINESS_LEADER，而契约 §3.3 的准入只有前三个。域负责人持有 req:review 是为了
            // 评审，不该因此获得「把别人的需求合掉」的权限，所以逐动作显式 DENY（推导仍是唯一
            // 默认规则，覆盖只有这一格，测试里当作声明式白名单校验）。
            "SUB_BUSINESS_LEADER", Set.of("req.action.merge_duplicate"),
            // r48 基线：DEV 的 release:plan 是 RESTRICTED（看得见版本、按域收窄数据），而 RESTRICTED
            // 在动作层是「通过」。冻结基线不是研发角色的职责（契约 §6「拍/重拍要 release:plan」的
            // 反面：研发只读），因此显式 DENY，让 dev 重拍落到 403 而不是 200。
            // r49：project:manage 只给 PLATFORM_ADMIN + PMO。审批链外的人即使将来被授予某个
            // 「读主数据」的功能码，也不该顺带拿到写主数据的能力，所以研发/测试/厂商三条
            // 显式 DENY 固化在覆盖表里，而不是只依赖矩阵默认 DENY。
            "DEV", Set.of("release.action.baseline", "project.action.manage",
                    "customfield.action.manage"),
            "QA", Set.of("project.action.manage", "customfield.action.manage"),
            "VENDOR_PM", Set.of(
                    "release.action.create", "release.action.update",
                    "release.action.approve", "release.action.close",
                    "release.action.baseline",
                    "task.action.create", "task.action.assign",
                    "task.action.update", "task.action.close",
                    "sprint.action.create", "sprint.action.close",
                    "test.action.case_edit",
                    "req.action.change_request", "req.action.change_apply",
                    "project.action.manage", "customfield.action.manage",
                    // r55：厂商 PM 在缺陷上只有「报缺陷」的职责（defect:report），
                    // defect:handle 给它是为了看板。遗留缺陷处置单会写截止日与豁免结论，
                    // 属于发布方的内部决定，所以显式 DENY，而不是靠 RESTRICTED 收窄。
                    "defect.action.disposition"));

    private final SysDb db;

    public RbacSeeder(SysDb db) {
        this.db = db;
    }

    /**
     * Upserts the global registries ({@code sys_menu} 36 rows, {@code sys_action} 72 rows).
     *
     * <p>Upsert rather than insert-ignore: these tables mirror the code, so a renamed page or a
     * newly risky action must land on an existing row. They are global (no {@code tenant_id}) and
     * carry no administrator edits — the tenant-scoped grid in {@code sys_role_permission} is the
     * one that must never be overwritten.</p>
     */
    @Transactional
    public void seedRegistries() {
        List<MenuRegistry.MenuPage> pages = MenuRegistry.pages();
        for (int from = 0; from < pages.size(); from += CHUNK) {
            List<MenuRegistry.MenuPage> chunk = pages.subList(from, Math.min(from + CHUNK, pages.size()));
            StringBuilder sql = new StringBuilder("""
                    INSERT INTO sys_menu (code, module, name, route_name, function_codes, sort_no)
                    VALUES """);
            List<Object> params = new ArrayList<>(chunk.size() * 6);
            for (int i = 0; i < chunk.size(); i++) {
                MenuRegistry.MenuPage page = chunk.get(i);
                sql.append(i == 0 ? "" : ", ").append("(?, ?, ?, ?, ?, ?)");
                params.add(page.code());
                params.add(page.module());
                params.add(page.name());
                params.add(page.routeName());
                params.add(String.join(",", page.functionCodes()));
                params.add(page.sort());
            }
            sql.append("""
                     AS incoming
                    ON DUPLICATE KEY UPDATE module = incoming.module, name = incoming.name,
                        route_name = incoming.route_name, function_codes = incoming.function_codes,
                        sort_no = incoming.sort_no""");
            db.update(sql.toString(), params.toArray());
        }

        List<ActionRegistry.ActionDef> actions = ActionRegistry.actions();
        for (int from = 0; from < actions.size(); from += CHUNK) {
            List<ActionRegistry.ActionDef> chunk =
                    actions.subList(from, Math.min(from + CHUNK, actions.size()));
            StringBuilder sql = new StringBuilder("""
                    INSERT INTO sys_action (code, menu_code, name, function_codes, high_risk, sort_no)
                    VALUES """);
            List<Object> params = new ArrayList<>(chunk.size() * 6);
            for (int i = 0; i < chunk.size(); i++) {
                ActionRegistry.ActionDef action = chunk.get(i);
                sql.append(i == 0 ? "" : ", ").append("(?, ?, ?, ?, ?, ?)");
                params.add(action.code());
                params.add(action.menuCode());
                params.add(action.name());
                params.add(String.join(",", action.functionCodes()));
                params.add(action.highRisk() ? 1 : 0);
                params.add(action.sort());
            }
            sql.append("""
                     AS incoming
                    ON DUPLICATE KEY UPDATE menu_code = incoming.menu_code, name = incoming.name,
                        function_codes = incoming.function_codes,
                        high_risk = incoming.high_risk, sort_no = incoming.sort_no""");
            db.update(sql.toString(), params.toArray());
        }
        // 注册表是唯一真相：改名/下线后旧码必须从库里消失，否则 sys_action 会持续变多、
        // s1「库 = ActionRegistry」和授权格逐格断言都会红（r50 把动作码从 custom_field.* 改为 customfield.* 时踩到）。
        int prunedActions = pruneMissing("ACTION", actions.stream().map(ActionRegistry.ActionDef::code).toList());
        int prunedMenus = pruneMissing("MENU", pages.stream().map(MenuRegistry.MenuPage::code).toList());
        log.info("rbac seed: registries upserted ({} pages, {} actions), pruned {} action(s) / {} menu(s)",
                pages.size(), actions.size(), prunedActions, prunedMenus);
    }

    /**
     * 删除注册表里已不存在的码（连同授权行），返回删除行数。
     *
     * <p>只删「代码里没有的」，不碰现役码；授权行随之清掉，避免 {@code sys_role_permission} 留下指向不存在码的孤儿。</p>
     */
    private int pruneMissing(String subjectType, List<String> codes) {
        int removed = 0;
        for (int from = 0; from < codes.size(); from += CHUNK) {
            int to = Math.min(from + CHUNK, codes.size());
            String placeholders = String.join(", ", java.util.Collections.nCopies(to - from, "?"));
            List<Object> params = new ArrayList<>(to - from);
            params.add(subjectType);
            params.addAll(codes.subList(from, to));
            removed += db.update(
                    "DELETE FROM sys_role_permission WHERE subject_type = ? AND subject_code NOT IN ("
                            + placeholders + ")", params.toArray());
        }
        String table = "ACTION".equals(subjectType) ? "sys_action" : "sys_menu";
        for (int from = 0; from < codes.size(); from += CHUNK) {
            int to = Math.min(from + CHUNK, codes.size());
            String placeholders = String.join(", ", java.util.Collections.nCopies(to - from, "?"));
            db.update("DELETE FROM " + table + " WHERE code NOT IN (" + placeholders + ")",
                    codes.subList(from, to).toArray());
        }
        return removed;
    }

    /**
     * Writes the preset grid of every built-in role the tenant owns.
     *
     * <p>Roles are looked up by code inside the tenant, not assumed to be 10 contiguous ids: a
     * tenant can be created by this version (11 roles), upgraded from a version with fewer, or
     * carry extra custom roles — the seed only touches codes {@link PermissionMatrix#roles()} knows,
     * and only rows that already exist, so a preset never invents a role. Runs inside the caller's
     * transaction on purpose: provisioning a tenant and seeding its grid must commit together.</p>
     *
     * @return number of grant rows actually inserted (0 when the tenant was already complete)
     */
    @Transactional
    public int seedTenant(long tenantId) {
        Map<String, Long> roleIds = new LinkedHashMap<>();
        for (Object[] row : db.rows("SELECT code, id FROM sys_role WHERE tenant_id = ? ORDER BY id",
                tenantId)) {
            roleIds.put(SysDb.asString(row[0]), SysDb.asLong(row[1]));
        }
        if (roleIds.isEmpty()) {
            log.warn("rbac seed: tenant {} has no roles; skipped", tenantId);
            return 0;
        }
        int inserted = 0;
        for (String roleCode : PermissionMatrix.roles()) {
            Long roleId = roleIds.get(roleCode);
            if (roleId == null) {
                log.warn("rbac seed: tenant {} is missing built-in role {}; skipped", tenantId,
                        roleCode);
                continue;
            }
            inserted += insertGrants(tenantId, roleId, preset(roleCode));
        }
        log.info("rbac seed: tenant {} topped up with {} preset grant rows", tenantId, inserted);
        return inserted;
    }

    /**
     * The preset grid of one built-in role: 60 {@code FUNCTION} + 36 {@code MENU} + 72
     * {@code ACTION} rows, {@code DENY} included.
     *
     * <p>Pure and static: the tests, {@code s2} and the demo reset all need the same 168 rows and
     * none of them should have to start a database to get them.</p>
     */
    public static List<Row> preset(String roleCode) {
        List<Row> rows = new ArrayList<>(PermissionMatrix.functions().size()
                + MenuRegistry.pages().size() + ActionRegistry.actions().size());
        for (String function : PermissionMatrix.functions()) {
            rows.add(new Row(FUNCTION, function,
                    PermissionMatrix.accessFor(roleCode, function).name()));
        }
        for (MenuRegistry.MenuPage page : MenuRegistry.pages()) {
            rows.add(new Row(MENU, page.code(), menuAccessFor(roleCode, page).name()));
        }
        for (ActionRegistry.ActionDef action : ActionRegistry.actions()) {
            rows.add(new Row(ACTION, action.code(), actionAccessFor(roleCode, action).name()));
        }
        return rows;
    }

    /**
     * 角色 × 动作的最终档位：先看显式覆盖，再回落到 {@code functionCodes} 的 max 派生。
     *
     * <p>这是 {@link #preset(String)} 里 ACTION 行的唯一判据，也是测试与 {@code s2} 重算期望值的
     * 唯一入口：两侧都调它，才不会出现「seeder 认为该 DENY、门禁按 max 认为该 ALLOW」的分歧。</p>
     */
    public static PermissionMatrix.Access actionAccessFor(
            String roleCode, ActionRegistry.ActionDef action) {
        if (ACTION_ALLOW_OVERRIDES.getOrDefault(roleCode, Set.of()).contains(action.code())) {
            return PermissionMatrix.Access.ALLOW;
        }
        if (ACTION_RESTRICT_OVERRIDES.getOrDefault(roleCode, Set.of()).contains(action.code())) {
            return PermissionMatrix.Access.RESTRICTED;
        }
        if (ACTION_DENY_OVERRIDES.getOrDefault(roleCode, Set.of()).contains(action.code())) {
            return PermissionMatrix.Access.DENY;
        }
        return PermissionMatrix.accessForAny(roleCode, action.functionCodes());
    }

    /**
     * 角色 × 菜单页的最终档位：先看显式 ALLOW 覆盖，再回落到 {@code functionCodes} 的 max 派生。
     *
     * <p>与 {@link #actionAccessFor} 同一套判据、同一个理由：{@link #preset(String)}、
     * 种子等价性测试与 {@code s2} 重算必须都走这一处，否则「seeder 认为该 ALLOW、
     * 门禁按 max 认为该 DENY」的分歧只能在重置后的行数上暴露。</p>
     */
    public static PermissionMatrix.Access menuAccessFor(
            String roleCode, MenuRegistry.MenuPage page) {
        if (MENU_ALLOW_OVERRIDES.getOrDefault(roleCode, Set.of()).contains(page.code())) {
            return PermissionMatrix.Access.ALLOW;
        }
        return PermissionMatrix.accessForAny(roleCode, page.functionCodes());
    }

    /** 某角色的显式 MENU ALLOW 覆盖集合（只读，供测试与 s2 对照）。 */
    public static Set<String> menuAllowOverrides(String roleCode) {
        return MENU_ALLOW_OVERRIDES.getOrDefault(roleCode, Set.of());
    }

    /** 某角色的显式 ACTION 覆盖集合（只读，供测试与 s2 对照，不要让调用方改它）。 */
    public static Set<String> actionDenyOverrides(String roleCode) {
        return ACTION_DENY_OVERRIDES.getOrDefault(roleCode, Set.of());
    }

    /** 某角色的显式 ACTION ALLOW 覆盖集合（只读，供测试与 s2 对照）。 */
    public static Set<String> actionAllowOverrides(String roleCode) {
        return ACTION_ALLOW_OVERRIDES.getOrDefault(roleCode, Set.of());
    }

    /** 某角色的显式 ACTION RESTRICTED 覆盖集合（只读，供测试与 s2 对照）。 */
    public static Set<String> actionRestrictOverrides(String roleCode) {
        return ACTION_RESTRICT_OVERRIDES.getOrDefault(roleCode, Set.of());
    }

    /**
     * 与预设逐格不同的格子数：缺行、多余行、档位不同都各计 1；恰好等于预设时为 0。
     *
     * <p>期望侧只来自 {@link #preset(String)}，不另写一段「SQL 版期望」：判差异与写回必须是同一个
     * 公式，否则「seeder 认为已是预设、别处认为不是」这类分歧只能在重置后的行数上暴露。逐格口径与
     * {@code s2-seed-equivalence.sh} 的 SQL 推导仍互为交叉验证——两边都由注册表派生，绑定关系一改，
     * 两边同时红。</p>
     *
     * <p>只统计租户里<b>存在</b>的内置角色：低于当前版本的老租户可能少几个内置角色，
     * {@link #seedTenant(long)} 也不会凭空补造它们，把缺失角色的 168 格算成差异只会让每次重置都退回
     * 整表重写（正是本方法要消掉的写放大）。反方向的多余行（自定义角色、{@code role_id} 已不存在的
     * 孤儿行）计入差异——它们同样不属于预设，且重置的整表口径正是要清掉它们。</p>
     */
    public long driftCells(long tenantId) {
        Map<String, Long> roleIds = new LinkedHashMap<>();
        for (Object[] row : db.rows("SELECT code, id FROM sys_role WHERE tenant_id = ? ORDER BY id",
                tenantId)) {
            roleIds.put(SysDb.asString(row[0]), SysDb.asLong(row[1]));
        }
        Map<String, String> expected = new LinkedHashMap<>();
        for (String roleCode : PermissionMatrix.roles()) {
            Long roleId = roleIds.get(roleCode);
            if (roleId == null) {
                continue;
            }
            for (Row row : preset(roleCode)) {
                expected.put(cell(roleId, row.subjectType(), row.code()), row.access());
            }
        }
        long drift = 0;
        Set<String> stored = new HashSet<>();
        for (Object[] row : db.rows("SELECT role_id, subject_type, subject_code, access"
                + " FROM sys_role_permission WHERE tenant_id = ?", tenantId)) {
            String key = cell(SysDb.asLong(row[0]), SysDb.asString(row[1]), SysDb.asString(row[2]));
            stored.add(key);
            String want = expected.get(key);
            if (want == null || !want.equals(SysDb.asString(row[3]))) {
                drift++;
            }
        }
        for (String key : expected.keySet()) {
            if (!stored.contains(key)) {
                drift++;
            }
        }
        return drift;
    }

    /** 一格授权：角色 + 层 + 主体码唯一确定一行（与 {@code uk_rp} 同粒度）。 */
    private static String cell(long roleId, String subjectType, String code) {
        return roleId + "|" + subjectType + "|" + code;
    }

    private int insertGrants(long tenantId, long roleId, List<Row> rows) {
        int inserted = 0;
        for (int from = 0; from < rows.size(); from += CHUNK) {
            List<Row> chunk = rows.subList(from, Math.min(from + CHUNK, rows.size()));
            StringBuilder sql = new StringBuilder(
                    "INSERT IGNORE INTO sys_role_permission"
                            + " (tenant_id, role_id, subject_type, subject_code, access) VALUES ");
            List<Object> params = new ArrayList<>(chunk.size() * 5);
            for (int i = 0; i < chunk.size(); i++) {
                Row row = chunk.get(i);
                sql.append(i == 0 ? "" : ", ").append("(?, ?, ?, ?, ?)");
                params.add(tenantId);
                params.add(roleId);
                params.add(row.subjectType());
                params.add(row.code());
                params.add(row.access());
            }
            inserted += db.update(sql.toString(), params.toArray());
        }
        return inserted;
    }

    /** One grant row: subject type, subject code and the level the preset gives it. */
    public record Row(String subjectType, String code, String access) {
    }
}
