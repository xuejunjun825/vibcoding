package com.example.req.seed;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import com.example.platform.common.error.ApiException;
import com.example.platform.common.scope.ScopeSql;
import com.example.platform.common.scope.SqlPredicate;
import com.example.platform.common.security.UserIdentity;
import com.example.platform.contract.DataScope;
import com.example.req.sys.SysDb;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 演示数据重置：把租户的业务实例数据清空，重建一条「12 需求小链路」。
 *
 * <p>为什么是一个内部端点而不是 SQL 脚本：数据集要复用种子已经建好的账号、域、厂商、测试模块，
 * 插入顺序（版本 → 需求 → 关联 → 用例 → 计划 → 计划-用例 → 缺陷 → 任务 → 通知）与删除顺序
 * （{@link DemoFixture#DELETE_ORDER}）必须一致地维护在一处；脚本方式会把同一套逻辑复制一份，
 * 外键拓扑一变必漏一处。</p>
 *
 * <p>四个设计约束（PRD AC-13 / AC-14）：</p>
 * <ol>
 *   <li><b>四段事务</b>：{@link #reset()} 只是编排入口，Tx1 {@link #resetBusiness()} 用 JDBC 重建业务
 *       实例数据，Tx2 {@link DemoEstimateFixture#seedDemo()} 走审批引擎（JPA）建 11 张已通过的工时
 *       评估单，Tx3 {@link DemoApprovalFixture#seed()} 走同一引擎补审批链与交付事实，Tx4 收口历史
 *       事件并种两条自动化规则（r39）。为什么不能同事务：引擎写入在同一事务里尚未 flush，Tx1 末尾的
 *       {@code counts()} 查 {@code wf_instance} 会看不到行，自检就把「刚建好的评估单」判成缺失。
 *       四段各自失败各自回滚，任何一步失败（含不变量违反）都不会留下半套演示数据。</li>
 *   <li><b>只删行</b>：绝不 {@code TRUNCATE}/{@code DROP}，逐表 {@code DELETE ... WHERE tenant_id = ?}；
 *       账号/角色/域/厂商/组织/指标定义/字典/集成配置一律保留；{@code test_module}/{@code wf_definition}/
 *       {@code test_env} 的<b>种子行</b>也保留，只清门禁按 RUN_TAG 命名的探针行
 *       （{@link DemoFixture#GATE_RUN_TAG_RESIDUE}）；{@code test_strategy} 是 release 的派生数据，
 *       无种子可按，随 release 一并清空。</li>
 *   <li><b>不变量自检用真实的数据范围引擎</b>：{@code po1=8 / vendor1=3 / vendor2=0} 不是写死的结论，
 *       而是用 {@link UserIdentity#scope()}（唯一的分档来源）+ {@link ScopeSql#forTable} 现算出来的——
 *       数据集改坏了，重置自己会红。</li>
 *   <li><b>幂等</b>：所有插入用固定 code（{@code DEMO-*}），先删后插，连跑两次计数完全一致。</li>
 * </ol>
 */
@Service
public class DemoResetService {

    private static final Logger log = LoggerFactory.getLogger(DemoResetService.class);

    /** 夹具痕迹前缀：历次验收脚本造的临时数据（s1/s5/s7 协作段、neg-sm 负向段）。 */
    private static final List<String> FIXTURE_PREFIXES = List.of("s1-", "s5-", "s7-", "neg-sm-");

    /**
     * 报表探针名片段：历次验收脚本在报表中心建的临时报表（T8 编辑器探针、r11 证据、r13 交叉表）。
     *
     * <p>为什么报表名要单独一组而不是复用 {@link #FIXTURE_PREFIXES}：报表名是人写的中文短句
     * （「T8 编辑器探针」），不像需求 code 有统一前缀；按 {@code s1-}/{@code s7-} 探报表名永远是 0，
     * 断言会变成恒真的假安全网。这组只在 {@code reports=0} 之后做诊断（证明 251 行探针确实清空）。</p>
     */
    private static final List<String> PROBE_REPORT_PATTERNS =
            List.of("%T8 编辑器探针%", "r11-ev%", "r13-%");

    /** AC-13：人天超过 30 的残留（s1-gantt 会把需求改成 45）等于没清干净。 */
    private static final double ACTUAL_DAYS_LIMIT = 30;

    /** 甘特图上算「已收口」的状态：这些行即使计划结束日已过，也不该记成逾期。 */
    private static final List<String> TERMINAL_STATUSES =
            List.of("DONE", "CLOSED", "ACCEPTED_CLOSED", "CANCELLED", "MERGED");

    private final SysDb db;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final RbacSeeder rbacSeeder;
    private final DemoEstimateFixture estimates;
    private final DemoApprovalFixture approvals;
    private final TransactionTemplate transactions;
    private final boolean enabled;
    private final String tenantCode;
    /** r41 演示附件要真的落盘，否则 UI 列表有行、点下载 404。 */
    private final java.nio.file.Path attachmentRoot;

    public DemoResetService(SysDb db,
                            NamedParameterJdbcTemplate namedJdbc,
                            RbacSeeder rbacSeeder,
                            DemoEstimateFixture estimates,
                            DemoApprovalFixture approvals,
                            PlatformTransactionManager transactionManager,
                            @Value("${platform.seed.enabled:false}") boolean enabled,
                            @Value("${platform.attachment.dir:./.run/attachments}")
                                    String attachmentDir,
                            @Value("${platform.tenant:" + DemoFixture.TENANT_CODE + "}") String tenantCode) {
        this.db = db;
        this.namedJdbc = namedJdbc;
        this.rbacSeeder = rbacSeeder;
        this.estimates = estimates;
        this.approvals = approvals;
        this.transactions = new TransactionTemplate(transactionManager);
        this.enabled = enabled;
        this.attachmentRoot = java.nio.file.Paths.get(attachmentDir).toAbsolutePath().normalize();
        this.tenantCode = tenantCode == null || tenantCode.isBlank()
                ? DemoFixture.TENANT_CODE : tenantCode.trim();
    }

    /** 与 {@code SeedController} 同一条开关：演示能力不暴露在业务面。 */
    public boolean isEnabled() {
        return enabled;
    }

    public String tenantCode() {
        return tenantCode;
    }

    public String resetAt() {
        return OffsetDateTime.now().toString();
    }

    /**
     * 清空并重建演示数据（四段事务编排），返回计数表（表名 → 行数 + 不变量实测值）。
     *
     * @throws ApiException 409 {@code DEMO_RESET_INVARIANT}——不变量不满足，当前段整体回滚
     * @throws ApiException 409 {@code DEMO_RESET_TENANT}——租户或种子数据缺失（先跑 platform-seed）
     */
    public Map<String, Long> reset() {
        // Tx1：业务实例数据（JDBC）。放在 TransactionTemplate 里而不是直接调 @Transactional 方法，
        // 是为了避免自调用绕过代理——那样 Tx1 根本没有事务，删除会逐条自动提交。
        Map<String, Long> counts = transactions.execute(status -> resetBusiness());
        Map<String, Long> merged = new LinkedHashMap<>(counts == null ? Map.of() : counts);

        // Tx2：工时评估单（JPA/审批引擎）。必须独立成段：引擎的写入在同一事务里尚未 flush，
        // 混进 Tx1 会让下面这次 counts() 读到 0 张单，自检直接误报。
        Integer seeded = transactions.execute(status -> estimates.seedDemo());
        merged.putAll(estimateCounts());

        // Tx3：审批链与交付事实（JPA/审批引擎）。同样必须独立成段：它要读 Tx1 的裸 JDBC 行
        // （需求 id）并让引擎按 assignee 校验逐单落章，与前面两段混在一个事务里就分不清
        // 「哪一段留下了半成品」。夹具自证失败会抛 409，本段整体回滚。
        transactions.execute(status -> {
            approvals.seed();
            return null;
        });
        merged.putAll(approvalCounts());

        // Tx4（r39）：先把重置期间留下的历史事件收口（再清表），最后种两条自动化演示规则。顺序不可交换：
        // 规则先落库的话，worker 会把 Tx3 的 deliver 事件按 R2 打上「大需求」标签，
        // requirement_tag 就不再是 0 行。三步同事务，worker 只见「重置之后」的新事件。
        transactions.execute(status -> {
            seedAutomationRules();
            return null;
        });

        List<String> violations = estimateViolations(merged);
        if (!violations.isEmpty()) {
            throw new ApiException(409, "DEMO_RESET_INVARIANT",
                    "工时评估夹具不变量不满足（业务数据已重建，评估单已回滚）："
                            + String.join("；", violations), Map.of());
        }
        log.info("demo-reset: tenant={} 重建完成，评估单 {} 张 counts={}", tenantCode, seeded, merged);
        return merged;
    }

    /**
     * Tx4（r39）：历史事件收口 + 两条自动化演示规则（TECHNICAL §11.1）。
     *
     * <p>规则名走 {@code uk_rule_name}：Tx1 已清空 {@code automation_rule}，所以这里用普通 INSERT
     * 而不是 upsert——连跑两次重置是先删后插，不会撞唯一键。{@code domain:ORD}/{@code admin}
     * 是 {@link #references(long)} 已强制要求存在的引用，缺失时同样给 409 而不是 500。</p>
     */
    private void seedAutomationRules() {
        long tenantId = tenantId();
        long domainId = db.row(
                "SELECT id FROM biz_domain WHERE tenant_id = ? AND code = 'ORD'", tenantId)
                .map(row -> SysDb.asLong(row[0]))
                .orElseThrow(() -> new ApiException(409, "DEMO_RESET_TENANT",
                        "种子数据缺失（domain:ORD）：先执行 make platform-seed 再重置演示数据",
                        Map.of()));
        long adminId = db.row(
                "SELECT id FROM sys_user WHERE tenant_id = ? AND username = 'admin'", tenantId)
                .map(row -> SysDb.asLong(row[0]))
                .orElseThrow(() -> new ApiException(409, "DEMO_RESET_TENANT",
                        "种子数据缺失（user:admin）：先执行 make platform-seed 再重置演示数据",
                        Map.of()));

        int drained = db.update(DemoFixture.AUTOMATION_EVENT_DRAIN, tenantId);
        // 收口之后清表：0 行是演示重置的承诺，而 DONE 只保护「已领取」的那几条。
        int purged = db.update(DemoFixture.AUTOMATION_EVENT_PURGE, tenantId);
        for (Object[] row : DemoFixture.automationRuleRows(tenantId, domainId, adminId)) {
            db.insert(DemoFixture.AUTOMATION_RULE_INSERT, row);
        }
        log.info("demo-reset: tenant={} 收口 {} 条、清理 {} 条历史事件，种 2 条自动化规则",
                tenantCode, drained, purged);
    }

    /**
     * Tx1：清空并重建业务实例数据（需求 → 关联 → 用例 → 计划 → 缺陷 → 任务 → 通知 → 报表）。
     *
     * <p>自带业务侧不变量自检；评估单的 3 条不变量由 {@link #reset()} 在 Tx2 之后核对。</p>
     */
    @Transactional
    public Map<String, Long> resetBusiness() {
        long tenantId = tenantId();
        Map<String, Long> refs = references(tenantId);

        long deleted = deleteBusinessData(tenantId);
        log.info("demo-reset: tenant={} 清理 {} 行业务实例数据", tenantCode, deleted);

        // keepFilter 保住的两行执行器只保住了「行」：last_report_at/report_count 被 s7 与手工上报
        // 改过之后会跨重置存活，NEVER/DISABLED 这两条种子事实就没了。重置要回到可演示夹具，
        // 字段也得回到种子基线（与 DELETE_ORDER 同属 DemoFixture 一处拥有）。
        db.update(DemoFixture.RESTORE_KEPT_EXECUTOR_BASELINE, tenantId);

        // 账号基线同理：门禁建的一次性账号若停在 ACTIVE，会污染按角色解析的审批人集合
        // （r30 的 PMO/ALL 会签节点），让演示链与门禁都不可重复。只改 status，行与审计仍保留。
        int disabledTempUsers = db.update(DemoFixture.DISABLE_GATE_TEMP_USERS, tenantId);
        if (disabledTempUsers > 0) {
            log.info("demo-reset: tenant={} 停用 {} 个门禁临时账号（回到可演示账号基线）",
                    tenantCode, disabledTempUsers);
        }

        restoreRoleGrants(tenantId);

        insertFixture(tenantId, refs);

        Map<String, Long> counts = counts();
        Map<String, Long> invariants = invariants(tenantId);
        counts.putAll(invariants);
        List<String> violations = violations(tenantId, counts);
        if (!violations.isEmpty()) {
            throw new ApiException(409, "DEMO_RESET_INVARIANT",
                    "演示数据不变量不满足（已整体回滚）：" + String.join("；", violations), Map.of());
        }
        log.info("demo-reset: tenant={} 业务数据重建完成 counts={}", tenantCode, counts);
        return counts;
    }

    /** r32：审批夹具的两项可见计数（同样只报「实测行数」，不掺派生量）。 */
    private Map<String, Long> approvalCounts() {
        long tenantId = tenantId();
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("demoApprovalApproved", db.count(
                "SELECT COUNT(*) FROM wf_instance i JOIN requirement r ON r.id = i.biz_id"
                        + " WHERE i.tenant_id = ? AND r.tenant_id = ? AND r.code = 'DEMO-R-01'"
                        + " AND i.biz_type IN ('REQ_SUBMIT','REQ_REVIEW') AND i.status = 'APPROVED'",
                tenantId, tenantId));
        counts.put("demoMrRequirements", db.count(
                "SELECT COUNT(*) FROM requirement WHERE tenant_id = ? AND mr_url = ?",
                tenantId, DemoFixture.MR_URL));
        return counts;
    }

    /** 评估单计数（键名与 {@link DemoEstimateFixture#counts()} 一致，Long 化供计数表合并）。 */
    private Map<String, Long> estimateCounts() {
        Map<String, Long> counts = new LinkedHashMap<>();
        estimates.counts().forEach((key, value) -> counts.put(key,
                value instanceof Number number ? number.longValue() : 0L));
        return counts;
    }

    /** r26：评估单三条不变量——11 张已通过 / 在途 0 / 覆盖 11 条需求（不重复建单）。 */
    private List<String> estimateViolations(Map<String, Long> counts) {
        List<String> violations = new ArrayList<>();
        expect(violations, "已通过工时评估单", counts.get("estimateApproved"),
                DemoFixture.ESTIMATE_APPROVED_COUNT);
        expect(violations, "在途工时评估单", counts.get("estimatePending"),
                DemoFixture.ESTIMATE_PENDING_COUNT);
        expect(violations, "有生效评估单的需求", counts.get("estimateRequirements"),
                DemoFixture.ESTIMATE_REQUIREMENT_COUNT);
        return violations;
    }

    /**
     * 授权面回到预设：自定义角色连同其授权一起清掉，11 个内置角色重写 1848 行预设。
     *
     * <p>为什么不是「只清自定义角色」：演示里最常见的破坏是有人在授权页把某个内置角色的档位
     * 调坏（例如把 {@code audit:view} 设成 DENY），下次演示就少了一整块功能，而它不会报错。
     * 重置的口径因此是<b>回到预设</b>：先按租户删掉全部授权行，再用
     * {@link RbacSeeder#preset} 这一处公式写回，于是「种子派生」只有一份实现。</p>
     *
     * <p>已是预设就<b>不写</b>：{@link RbacSeeder#driftCells} 逐格比对（同一公式），差异 0 且没有
     * 自定义角色时直接返回。重置的语义是「回到预设」，本来就已在预设，再删 1848 行、插 1848 行
     * 只是把主机写满——那两次整表重写正是 reset 偶发超时的写放大来源。跳过不影响计数与不变量，
     * 所以连续两次 reset 的 counts 仍逐键相等（s8、platform-demo-reset.sh 的幂等判据不变）。</p>
     */
    private void restoreRoleGrants(long tenantId) {
        long customRoles = db.count(
                "SELECT COUNT(*) FROM sys_role WHERE tenant_id = ? AND builtin = 0", tenantId);
        long drift = rbacSeeder.driftCells(tenantId);
        if (customRoles == 0 && drift == 0) {
            log.info("demo-reset: tenant={} 授权已是预设（差异 0 格、自定义角色 0 个），跳过重写",
                    tenantCode);
            return;
        }
        // 绑定先删：sys_user_role 的 role_id 指向即将消失的自定义角色，留着就是脏引用。
        db.update("DELETE ur FROM sys_user_role ur JOIN sys_role r ON r.id = ur.role_id"
                + " WHERE r.tenant_id = ? AND r.builtin = 0", tenantId);
        // 授权按租户整表清，而不是「按现存角色 join 清」：sys_role_permission 自己有 tenant_id，
        // 用 tenant_id 这一条谓词才等于「清空本租户授权」。join 版本会漏掉 role_id 已不存在的
        // 孤儿行——那种行不报错，只让重置后的行数停在 1683，直到有人数行数才发现演示态不对。
        long wiped = db.update("DELETE FROM sys_role_permission WHERE tenant_id = ?", tenantId);
        db.update("DELETE FROM sys_role WHERE tenant_id = ? AND builtin = 0", tenantId);
        int rewritten = rbacSeeder.seedTenant(tenantId);
        log.info("demo-reset: tenant={} 授权回到预设（自定义角色 {} 个、差异 {} 格、旧授权 {} 行 → 重写 {} 行）",
                tenantCode, customRoles, drift, wiped, rewritten);
    }

    /**
     * 当前计数（不重置）：脚本渲染计数表、后续阶段核对演示态都用它。
     *
     * <p>r15 的 6 个新键（{@code reports/portalCards/portalPins/executors/apiClients/probeReports}）
     * 都是<b>纯行数</b>，不掺派生指标——{@link #reset()} 末尾会把 {@link #invariants} 混进同一个 map，
     * 那是历史形状，不要在这里再加派生量。{@code probeReports} 是 {@code reports} 的子集，只作为
     * 「探针确实清空」的诊断信号，不得据此推导别的期望。</p>
     */
    public Map<String, Long> counts() {
        long tenantId = tenantId();
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("requirements", db.count(
                "SELECT COUNT(*) FROM requirement WHERE tenant_id = ?", tenantId));
        counts.put("releases", db.count(
                "SELECT COUNT(*) FROM `release` WHERE tenant_id = ?", tenantId));
        counts.put("milestones", db.count(
                "SELECT COUNT(*) FROM milestone WHERE tenant_id = ?", tenantId));
        counts.put("sprints", db.count("SELECT COUNT(*) FROM sprint WHERE tenant_id = ?", tenantId));
        // r53：挂进迭代 1 的需求数（契约 §7 的 6 条）——脚本新断言可以直接读这个键。
        counts.put("sprintRequirements", db.count(
                "SELECT COUNT(*) FROM requirement WHERE tenant_id = ? AND sprint_id IS NOT NULL", tenantId));
        counts.put("tasks", db.count("SELECT COUNT(*) FROM task WHERE tenant_id = ?", tenantId));
        // r41：评审夹具纳入计数（漏删就会留下指向已删需求的孤儿单）。
        counts.put("pdrReviews", db.count(
                "SELECT COUNT(*) FROM pdr_review WHERE tenant_id = ?", tenantId));
        counts.put("retrospectives", db.count(
                "SELECT COUNT(*) FROM retrospective WHERE tenant_id = ?", tenantId));
        counts.put("retroActions", db.count(
                "SELECT COUNT(*) FROM retro_action WHERE tenant_id = ?", tenantId));
        counts.put("retroRequirements", db.count(
                "SELECT COUNT(*) FROM retro_requirement WHERE tenant_id = ?", tenantId));
        counts.put("retroAttachments", db.count(
                "SELECT COUNT(*) FROM attachment WHERE tenant_id = ? AND biz_type = 'RETROSPECTIVE'",
                tenantId));
        counts.put("retroCustomFields", db.count(
                "SELECT COUNT(*) FROM custom_field_def WHERE tenant_id = ? AND biz_type = 'RETROSPECTIVE'",
                tenantId));
        counts.put("pdrOpinions", db.count(
                "SELECT COUNT(*) FROM pdr_review_opinion WHERE tenant_id = ?", tenantId));
        counts.put("projectMembers", db.count(
                "SELECT COUNT(*) FROM project_member WHERE tenant_id = ?", tenantId));
        // r49：四级项目模型的主数据行数（项目组/产品/模块/项目/项目×产品）。
        counts.put("projectGroups", db.count(
                "SELECT COUNT(*) FROM project_group WHERE tenant_id = ?", tenantId));
        counts.put("products", db.count(
                "SELECT COUNT(*) FROM product WHERE tenant_id = ?", tenantId));
        counts.put("modules", db.count(
                "SELECT COUNT(*) FROM module WHERE tenant_id = ?", tenantId));
        counts.put("projects", db.count(
                "SELECT COUNT(*) FROM project WHERE tenant_id = ?", tenantId));
        counts.put("projectProducts", db.count(
                "SELECT COUNT(*) FROM project_product WHERE tenant_id = ?", tenantId));
        counts.put("testCases", db.count(
                "SELECT COUNT(*) FROM test_case WHERE tenant_id = ? AND deleted_at IS NULL", tenantId));
        counts.put("testPlans", db.count("SELECT COUNT(*) FROM test_plan WHERE tenant_id = ?", tenantId));
        counts.put("planCases", db.count(
                "SELECT COUNT(*) FROM test_plan_case WHERE tenant_id = ?", tenantId));
        counts.put("defects", db.count("SELECT COUNT(*) FROM defect WHERE tenant_id = ?", tenantId));
        // r55：处置单（半升级库要能跑：表不存在时按 0 计，而不是让整个重置失败）。
        counts.put("dispositions", db.count(
                "SELECT COUNT(*) FROM defect_disposition WHERE tenant_id = ?", tenantId));
        // r50：自定义字段定义与值。缺键 = 没接进重置，门禁按同名键断言会直接红。
        counts.put("customFieldDefs", db.count(
                "SELECT COUNT(*) FROM custom_field_def WHERE tenant_id = ?", tenantId));
        counts.put("customFieldValues", db.count(
                "SELECT COUNT(*) FROM custom_field_value WHERE tenant_id = ?", tenantId));
        counts.put("notifications", db.count(
                "SELECT COUNT(*) FROM notification WHERE tenant_id = ?", tenantId));
        counts.put("follows", db.count(
                "SELECT COUNT(*) FROM requirement_follow WHERE tenant_id = ?", tenantId));
        // r54：保存视图（§7 的 2 条）。缺键 = 没接进重置，门禁按同名键断言会直接红。
        counts.put("poolViews", db.count(
                "SELECT COUNT(*) FROM pool_view WHERE tenant_id = ?", tenantId));
        // r15：漏删的四张表纳入计数（定义数据残留曾让 /reports、/portal、/admin 带着上次门禁的痕迹）。
        counts.put("reports", db.count(
                "SELECT COUNT(*) FROM report_definition WHERE tenant_id = ?", tenantId));
        counts.put("portalCards", db.count(
                "SELECT COUNT(*) FROM portal_card_config WHERE tenant_id = ?", tenantId));
        counts.put("portalPins", db.count(
                "SELECT COUNT(*) FROM portal_card_config WHERE tenant_id = ? AND user_id <> 0", tenantId));
        counts.put("executors", db.count(
                "SELECT COUNT(*) FROM test_executor WHERE tenant_id = ?", tenantId));
        counts.put("apiClients", db.count(
                "SELECT COUNT(*) FROM api_client WHERE tenant_id = ?", tenantId));
        counts.put("probeReports", probeReports(tenantId));
        // r15-fix（QA D-01/D-02）：上一轮门禁的「运行时行」残留。前两个是纯行数，
        // gateResidue 是跨表合计（按 DemoFixture.GATE_RUN_TAG_RESIDUE 一处谓词统计）。
        counts.put("testStrategies", db.count(
                "SELECT COUNT(*) FROM test_strategy WHERE tenant_id = ?", tenantId));
        counts.put("testEnvs", db.count(
                "SELECT COUNT(*) FROM test_env WHERE tenant_id = ?", tenantId));
        counts.put("gateResidue", gateResidue(tenantId));
        // r19：授权面两个键。rolePermission 是租户内授权行数（11 内置角色 × 168 = 1848），
        // customRoles 是自定义角色数（重置后必须为 0）——平台脚本按同名键断言，缺键即视为没接进。
        counts.put("rolePermission", db.count(
                "SELECT COUNT(*) FROM sys_role_permission WHERE tenant_id = ?", tenantId));
        counts.put("customRoles", db.count(
                "SELECT COUNT(*) FROM sys_role WHERE tenant_id = ? AND builtin = 0", tenantId));
        return counts;
    }

    /**
     * 门禁 RUN_TAG 残留行数（三张种子表合计）：谓词来自 {@link DemoFixture#GATE_RUN_TAG_RESIDUE}，
     * 与 {@link DemoFixture#DELETE_ORDER} 里 {@code purgeRunTagResidue} 用的是同一份，删除范围与
     * 断言口径因此不可能各说一套。纯计数，0 是唯一合法值。
     */
    private long gateResidue(long tenantId) {
        long residue = 0;
        for (String table : DemoFixture.RUN_TAG_RESIDUE_TABLES) {
            residue += db.count("SELECT COUNT(*) FROM " + table + " WHERE tenant_id = ? AND ("
                    + DemoFixture.GATE_RUN_TAG_RESIDUE + ")", tenantId);
        }
        return residue;
    }

    /** 报表探针残留：按 {@link #PROBE_REPORT_PATTERNS} 逐片段探测，只做「确实清空」的诊断。 */
    private long probeReports(long tenantId) {
        long probe = 0;
        for (String pattern : PROBE_REPORT_PATTERNS) {
            probe += db.count("SELECT COUNT(*) FROM report_definition"
                    + " WHERE tenant_id = ? AND name LIKE ?", tenantId, pattern);
        }
        return probe;
    }

    /**
     * 当前租户的报表名称（未排序）：名称集合断言的数据来源。
     *
     * <p>刻意<b>不</b>走 {@code ORDER BY name}——中文排序不可依赖 MySQL collation（utf8mb4 随版本/
     * 字符集变化），排序在 Java 侧用 {@link TreeSet} 做；两侧都比较「已排序集合」，因此与脚本侧
     * {@code jq sort} 的规范化顺序互不影响。</p>
     */
    private List<String> reportNames(long tenantId) {
        List<String> names = new ArrayList<>();
        for (Object[] row : db.rows(
                "SELECT name FROM report_definition WHERE tenant_id = ?", tenantId)) {
            names.add(SysDb.asString(row[0]));
        }
        return names;
    }

    // ------------------------------------------------------------------ 租户与引用

    private long tenantId() {
        return db.row("SELECT id FROM sys_tenant WHERE code = ?", tenantCode)
                .map(row -> SysDb.asLong(row[0]))
                .orElseThrow(() -> new ApiException(409, "DEMO_RESET_TENANT",
                        "租户 " + tenantCode + " 不存在：先执行 make platform-seed", Map.of()));
    }

    /**
     * 把数据集需要的引用解析成 id：账号、域、厂商、组织、测试模块。
     *
     * <p>缺任何一个都说明种子没跑过（或跑了一半），此时直接 409 比插入一堆 NULL 好——
     * {@code requirement.origin_org_id} 这类列是 NOT NULL，猜一个默认值只会把问题推到页面。</p>
     */
    private Map<String, Long> references(long tenantId) {
        Map<String, Long> refs = new LinkedHashMap<>();
        for (Object[] row : db.rows(
                "SELECT id, username FROM sys_user WHERE tenant_id = ?", tenantId)) {
            refs.put("user:" + SysDb.asString(row[1]), SysDb.asLong(row[0]));
        }
        for (Object[] row : db.rows(
                "SELECT id, code FROM biz_domain WHERE tenant_id = ?", tenantId)) {
            refs.put("domain:" + SysDb.asString(row[1]), SysDb.asLong(row[0]));
        }
        for (Object[] row : db.rows(
                "SELECT id, code FROM sys_vendor WHERE tenant_id = ?", tenantId)) {
            refs.put("vendor:" + SysDb.asString(row[1]), SysDb.asLong(row[0]));
        }
        for (Object[] row : db.rows(
                "SELECT id, code FROM sys_org WHERE tenant_id = ? AND code IN ('SUPPLY', 'IT')", tenantId)) {
            String code = SysDb.asString(row[1]);
            refs.put("SUPPLY".equals(code) ? "supplyOrg" : "itOrg", SysDb.asLong(row[0]));
        }
        db.row("SELECT id FROM test_module WHERE tenant_id = ? ORDER BY id LIMIT 1", tenantId)
                .map(row -> SysDb.asLong(row[0]))
                .ifPresent(id -> refs.put("module", id));
        // user:admin 是 r16 两张演示报表的属主（PRIVATE）：缺它时 {@link DemoFixture#reportRows}
        // 会抛 IllegalStateException 变成 500，宁可在这里给同一个 409。
        for (String required : List.of("user:po1", "user:pm", "user:admin", "domain:ORD", "vendor:VEN-A",
                "supplyOrg", "itOrg", "module")) {
            if (!refs.containsKey(required)) {
                throw new ApiException(409, "DEMO_RESET_TENANT",
                        "种子数据缺失（" + required + "）：先执行 make platform-seed 再重置演示数据",
                        Map.of());
            }
        }
        return refs;
    }

    // ------------------------------------------------------------------ 删除

    /**
     * 按 {@link DemoFixture#DELETE_ORDER} 逐表删除本租户的业务实例数据。
     *
     * <p>表名与保留谓词都来自代码常量（不是请求参数），参数只有 {@code tenant_id}，所以拼接安全。
     * {@code keepFilter} 存在时按 {@code AND NOT (<keepFilter>)} 保留命中行（例如 V9 迁移种下的
     * 两个执行器）——「删什么/留什么」仍只有 {@code DemoFixture} 一处拥有，脚本不再做第二套判断。
     * 这些表在迁移里没有 FOREIGN KEY 约束，删除顺序必须自身完备——顺序写错的后果不是报错，
     * 而是静默留下孤儿行，因此顺序收敛在 {@code DemoFixture} 一处。</p>
     */
    private long deleteBusinessData(long tenantId) {
        long deleted = 0;
        for (DemoFixture.TableReset reset : DemoFixture.DELETE_ORDER) {
            String sql = "DELETE FROM " + reset.table() + " WHERE " + reset.tenantPredicate();
            if (reset.keepFilter() != null && !reset.keepFilter().isBlank()) {
                sql += " AND NOT (" + reset.keepFilter() + ")";
            }
            deleted += db.update(sql, tenantId);
        }
        return deleted;
    }

    // ------------------------------------------------------------------ 插入

    /**
     * 演示自定义字段（r50 契约 §7）。
     *
     * <p>直接用 SQL 插而不走 {@code CustomFieldService}：本类在 seed 包里、以 {@link SysDb} 为
     * 唯一数据通道，且重置必须能一条条数出行数；走服务层会引入 TenantContext 依赖（重置时
     * 未必有请求上下文）并把校验逻辑再跑一遍。</p>
     */
    private void insertCustomFields(long tenantId, Map<String, Long> requirementIds) {
        long costCenter = db.insert("INSERT INTO custom_field_def (tenant_id, biz_type, code, name,"
                        + " value_type, required, default_value, options_json, scope_project_id,"
                        + " enabled, sort_no, created_by, updated_by)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, "REQUIREMENT", "cost_center", "成本中心", "TEXT", 0, "CC-DEFAULT",
                null, null, 1, 10, 0L, 0L);
        long impactSystems = db.insert("INSERT INTO custom_field_def (tenant_id, biz_type, code, name,"
                        + " value_type, required, default_value, options_json, scope_project_id,"
                        + " enabled, sort_no, created_by, updated_by)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, "REQUIREMENT", "impact_systems", "影响系统", "MULTI_SELECT", 0, null,
                "[{\"value\":\"ERP\",\"label\":\"ERP\"},"
                        + "{\"value\":\"WMS\",\"label\":\"WMS\"},"
                        + "{\"value\":\"CRM\",\"label\":\"CRM\"}]",
                null, 1, 20, 0L, 0L);
        long goLiveWindow = db.insert("INSERT INTO custom_field_def (tenant_id, biz_type, code, name,"
                        + " value_type, required, default_value, options_json, scope_project_id,"
                        + " enabled, sort_no, created_by, updated_by)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, "REQUIREMENT", "go_live_window", "上线窗口", "DATE", 0, null,
                null, null, 1, 30, 0L, 0L);
        db.insert("INSERT INTO custom_field_def (tenant_id, biz_type, code, name,"
                        + " value_type, required, default_value, options_json, scope_project_id,"
                        + " enabled, sort_no, created_by, updated_by)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, "DEFECT", "root_cause_type", "根因分类", "SELECT", 0, null,
                "[{\"value\":\"CODE\",\"label\":\"代码\"},"
                        + "{\"value\":\"CONFIG\",\"label\":\"配置\"},"
                        + "{\"value\":\"DATA\",\"label\":\"数据\"},"
                        + "{\"value\":\"ENV\",\"label\":\"环境\"}]",
                null, 1, 10, 0L, 0L);

        // r52：发布单据化的演示字段。两条都<b>非必填</b>——演示库里没有 USER_TEST/PROD_RELEASE 单据，
        // 设成必填会让既有发布单的提交在演示环境里突然 400 FIELD_REQUIRED（RL-8 的要求是"不动演示计数"）。
        // 挂 deploy_order 的 bizId=order.id，但定义本身不绑定具体单据，前端在详情页按类型渲染。
        db.insert("INSERT INTO custom_field_def (tenant_id, biz_type, code, name,"
                        + " value_type, required, default_value, options_json, scope_project_id,"
                        + " enabled, sort_no, created_by, updated_by)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, "DEPLOY_USER_TEST", "test_scope", "测试范围", "TEXT", 0, null,
                null, null, 1, 10, 0L, 0L);
        db.insert("INSERT INTO custom_field_def (tenant_id, biz_type, code, name,"
                        + " value_type, required, default_value, options_json, scope_project_id,"
                        + " enabled, sort_no, created_by, updated_by)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, "DEPLOY_PROD_RELEASE", "rollback_contact", "回滚联系人", "TEXT", 0, null,
                null, null, 1, 10, 0L, 0L);

        int index = 0;
        for (Map.Entry<String, Long> entry : requirementIds.entrySet()) {
            // 每条需求一个成本中心：值不同才能验证 cf_cost_center=v 的等值筛选不是恒真。
            db.update("INSERT INTO custom_field_value (tenant_id, field_id, biz_type, biz_id,"
                            + " value_text, updated_at) VALUES (?,?,?,?,?, NOW(3))",
                    tenantId, costCenter, "REQUIREMENT", entry.getValue(),
                    "CC-" + (1001 + index));
            index++;
        }
        Long reviewRequirementId = requirementIds.get("DEMO-R-02");
        if (reviewRequirementId != null) {
            db.update("INSERT INTO custom_field_value (tenant_id, field_id, biz_type, biz_id,"
                            + " value_json, updated_at) VALUES (?,?,?,?,?, NOW(3))",
                    tenantId, impactSystems, "REQUIREMENT", reviewRequirementId,
                    "[\"ERP\",\"WMS\"]");
            db.update("INSERT INTO custom_field_value (tenant_id, field_id, biz_type, biz_id,"
                            + " value_date, updated_at) VALUES (?,?,?,?,?, NOW(3))",
                    tenantId, goLiveWindow, "REQUIREMENT", reviewRequirementId,
                    java.sql.Date.valueOf(java.time.LocalDate.now().plusDays(30)));
        }
        log.info("demo-reset: 插入自定义字段定义 6 条、值 {} 条", index
                + (reviewRequirementId == null ? 0 : 2));
    }

    private void insertFixture(long tenantId, Map<String, Long> refs) {
        LocalDate today = LocalDate.now();
        long pm = refs.get("user:pm");

        // 0) r49 四级项目模型主数据（契约 §7）：项目组 → 产品 → 模块 → 项目 → 项目×产品 → 名册。
        //    必须先于需求插入——需求行的 project_id/product_id/module_id 在下面直接取值，而不是
        //    事后 UPDATE 回填（回填会多一次遍历，且历史行与演示行就分不清了）。
        for (Object[] row : DemoFixture.groupRows()) {
            long groupId = db.insert("INSERT INTO project_group (tenant_id, code, name,"
                            + " owner_user_id, status, note, created_by, updated_by)"
                            + " VALUES (?,?,?,?,?,?,?,?)",
                    tenantId, row[0], row[1], pm, "ACTIVE", row[2], pm, pm);
            refs.put("group:" + row[0], groupId);
        }
        for (Object[] row : DemoFixture.productRows()) {
            long productId = db.insert("INSERT INTO product (tenant_id, code, name, owner_user_id,"
                            + " status, note, created_by, updated_by) VALUES (?,?,?,?,?,?,?,?)",
                    tenantId, row[0], row[1], pm, "ACTIVE", row[2], pm, pm);
            refs.put("product:" + row[0], productId);
        }
        for (Object[] row : DemoFixture.moduleRows()) {
            Long productId = refs.get("product:" + row[0]);
            long moduleId = db.insert("INSERT INTO module (tenant_id, product_id, code, name,"
                            + " sort_no, status, created_by, updated_by) VALUES (?,?,?,?,?,?,?,?)",
                    tenantId, productId, row[1], row[2], row[3], "ACTIVE", pm, pm);
            refs.put("module:" + row[1], moduleId);
        }
        for (Object[] row : DemoFixture.projectRows()) {
            String vendorCode = (String) row[4];
            Long vendorId = vendorCode == null || vendorCode.isEmpty()
                    ? null : refs.get("vendor:" + vendorCode);
            // 组内项目全部落在 ORD 域之外时，域过滤会用 domain_id 再收一次；ORD/INV 各归自己的域，
            // 厂商门户项目用 ORD（门户是采购链的对外面）。
            String domainCode = "PRJ-INV".equals(row[0]) ? "INV" : "ORD";
            long projectId = db.insert("INSERT INTO project (tenant_id, code, name, domain_id,"
                            + " owner_user_id, status, group_id, vendor_id, `line`, start_date,"
                            + " end_date, created_by, updated_by)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    tenantId, row[0], row[1], refs.get("domain:" + domainCode), pm, "ACTIVE",
                    refs.get("group:" + row[2]), vendorId, row[3],
                    Date.valueOf(today.plusDays((Integer) row[5])),
                    Date.valueOf(today.plusDays((Integer) row[6])), pm, pm);
            refs.put("project:" + row[0], projectId);
        }
        for (Object[] row : DemoFixture.projectProductRows()) {
            db.update("INSERT INTO project_product (tenant_id, project_id, product_id, active,"
                            + " created_by) VALUES (?,?,?,?,?)",
                    tenantId, refs.get("project:" + row[0]), refs.get("product:" + row[1]), 1, pm);
        }
        int memberIndex = 0;
        for (Object[] row : DemoFixture.projectMemberRows()) {
            Long userId = refs.get("user:" + row[1]);
            if (userId == null) {
                continue;
            }
            // upsert 而不是裸 insert：同一事务里重跑（失败重试）不因 uk_project_member 报错。
            db.update("INSERT INTO project_member (tenant_id, project_id, user_id, role_in_project,"
                            + " active, joined_at) VALUES (?,?,?,?,?,?)"
                            + " ON DUPLICATE KEY UPDATE role_in_project = VALUES(role_in_project),"
                            + " active = 1",
                    tenantId, refs.get("project:" + row[0]), userId, row[2], 1,
                    Timestamp.valueOf(LocalDateTime.now().minusDays(20)));
            memberIndex++;
        }
        log.info("demo-reset: 插入项目主数据 组 {} / 产品 {} / 模块 {} / 项目 {} / 产品关系 {} / 成员 {}",
                DemoFixture.GROUP_COUNT, DemoFixture.PRODUCT_COUNT, DemoFixture.MODULE_COUNT,
                DemoFixture.PROJECT_COUNT, DemoFixture.PROJECT_PRODUCT_COUNT, memberIndex);

        // 1) 版本 + 里程碑
        long releaseId = db.insert("INSERT INTO `release` (tenant_id, code, name, domain_id, status,"
                        + " start_date, end_date, planned_release_date, gate_mode, created_by, updated_by)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, DemoFixture.RELEASE_CODE, "演示版本 2026-11", refs.get("domain:ORD"), "PLAN",
                Date.valueOf(today.minusDays(12)), Date.valueOf(today.plusDays(14)),
                Date.valueOf(today.plusDays(14)), "STRICT", pm, pm);
        // 1b) r55 已发布的历史版本：遗留缺陷的唯一合法载体（契约 §5 R1 只允许 PUBLISHED 版本）。
        //     released_at 取「昨天」——演示里那条 WAIVE 处置的 due_date 也是昨天，于是它天然是逾期样本。
        long publishedReleaseId = db.insert("INSERT INTO `release` (tenant_id, code, name, domain_id,"
                        + " status, start_date, end_date, planned_release_date, released_at, gate_mode,"
                        + " created_by, updated_by) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, DemoFixture.RELEASE2_CODE, DemoFixture.RELEASE2_NAME,
                refs.get("domain:ORD"), "PUBLISHED",
                Date.valueOf(today.minusDays(45)), Date.valueOf(today.minusDays(1)),
                Date.valueOf(today.minusDays(1)), Timestamp.valueOf(LocalDateTime.now().minusDays(1)),
                "NORMAL", pm, pm);
        db.insert("INSERT INTO milestone (tenant_id, release_id, name, planned_date, status,"
                        + " created_by, updated_by) VALUES (?,?,?,?,?,?,?)",
                tenantId, releaseId, "演示提测里程碑", Date.valueOf(today.plusDays(10)), "PLANNED",
                pm, pm);

        // 2) 迭代（r53 / 契约 §7）：两个固定日历的迭代——1 ACTIVE（6 需求 + 8 任务，含 2 条资源冲突），
        //    2 PLANNING 且空（燃尽图返回 [] + reason 的演示样本）。
        long sprintId = db.insert("INSERT INTO sprint (tenant_id, release_id, name, goal, start_date,"
                        + " end_date, capacity_days, status, created_by, updated_by)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?)",
                tenantId, releaseId, DemoFixture.SPRINT_NAME,
                "演示迭代 1：打通需求→用例→缺陷的可见性",
                Date.valueOf(DemoFixture.SPRINT1_START), Date.valueOf(DemoFixture.SPRINT1_END),
                DemoFixture.SPRINT1_CAPACITY, "ACTIVE", pm, pm);
        long planningSprintId = db.insert("INSERT INTO sprint (tenant_id, release_id, name, goal,"
                        + " start_date, end_date, capacity_days, status, created_by, updated_by)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?)",
                tenantId, releaseId, DemoFixture.SPRINT2_NAME,
                "演示迭代 2：下一轮规划（空迭代）",
                Date.valueOf(DemoFixture.SPRINT2_START), Date.valueOf(DemoFixture.SPRINT2_END),
                DemoFixture.SPRINT2_CAPACITY, "PLANNING", pm, pm);

        // 3) 需求（父需求用 code 表达，父行总在子行之前）
        List<Object[]> requirementRows = DemoFixture.requirementRows(tenantId, refs);
        Map<String, Long> requirementIds = new LinkedHashMap<>();
        Map<String, Long> requirementDomains = new LinkedHashMap<>();
        // r25：厂商归属从同一次需求遍历里带出来（与 TestCaseService.applyOwnership 同源：
        // 用例的 vendor_id 就是所属需求的 vendor_id）。不新增用例行、不事后 UPDATE 补字段。
        Map<String, Long> requirementVendors = new LinkedHashMap<>();
        int requirementIndex = 0;
        for (Object[] row : requirementRows) {
            String code = (String) row[DemoFixture.R_CODE];
            String parentCode = (String) row[DemoFixture.R_PARENT_CODE];
            Long parentId = parentCode == null || parentCode.isEmpty()
                    ? null : requirementIds.get(parentCode);
            Long domainId = (Long) row[DemoFixture.R_DOMAIN_ID];
            Long reporterId = (Long) row[DemoFixture.R_REPORTER_ID];
            String status = (String) row[DemoFixture.R_STATUS];
            double estimate = ((Integer) row[DemoFixture.R_ESTIMATE]).doubleValue();
            boolean inRelease = Boolean.TRUE.equals(row[DemoFixture.R_IN_RELEASE]);
            // 厂商写两列：owner_vendor_id（甲方视角的「所属厂商」，隔离谓词 ScopeSql:54 用它）
            // 与 assignee_vendor_id（「承接厂商」，分析域 vendor 维读的是这一列，
            // AnalyticsSql.java:172）。r16 之前只写了 owner，演示需求的承接厂商因此全是 NULL，
            // 厂商交付概览会退化成一行「未设置」（AC-3 要求 VEN-A / VEN-C 两行）；两列取同一个
            // 演示厂商即语义自洽，隔离口径不变（vendor1 仍是 owner∨assignee 命中同样的 3 行）。
            long id = db.insert("INSERT INTO requirement (tenant_id, code, type, parent_id, domain_id,"
                            + " origin_org_id, reporter_id, owner_user_id, owner_vendor_id,"
                            + " assignee_vendor_id, title, priority, status, estimate_days, actual_days,"
                            + " release_id, plan_start_date, plan_end_date, created_by, updated_by,"
                            + " project_id, product_id, module_id, sprint_id,"
                            + " expected_delivery_date)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    tenantId, code, row[DemoFixture.R_TYPE], parentId, domainId,
                    row[DemoFixture.R_ORG_ID], reporterId, row[DemoFixture.R_OWNER_ID],
                    row[DemoFixture.R_VENDOR_ID], row[DemoFixture.R_VENDOR_ID],
                    row[DemoFixture.R_TITLE], row[DemoFixture.R_PRIORITY],
                    status, estimate, "DONE".equals(status) ? estimate : null,
                    inRelease ? releaseId : null,
                    Date.valueOf((LocalDate) row[DemoFixture.R_PLAN_START]),
                    Date.valueOf((LocalDate) row[DemoFixture.R_PLAN_END]), reporterId, reporterId,
                    row[DemoFixture.R_PROJECT_ID], row[DemoFixture.R_PRODUCT_ID],
                    row[DemoFixture.R_MODULE_ID],
                    DemoFixture.SPRINT1_REQUIREMENT_CODES.contains(code) ? sprintId : null,
                    // r56：期望交付日（只有 DEMO-R-06 = 昨天；其余为 NULL）
                    nullOrDate((LocalDate) row[DemoFixture.R_EXPECTED_DELIVERY]));
            requirementIds.put(code, id);
            requirementDomains.put(code, domainId);
            requirementVendors.put(code, (Long) row[DemoFixture.R_VENDOR_ID]);
            db.update("INSERT INTO requirement_domain_rel (tenant_id, requirement_id, domain_id)"
                    + " VALUES (?,?,?)", tenantId, id, domainId);
            if (inRelease) {
                db.update("INSERT INTO release_requirement (tenant_id, release_id, requirement_id,"
                        + " added_by) VALUES (?,?,?,?)", tenantId, releaseId, id, pm);
            }
            requirementIndex++;
        }
        log.info("demo-reset: 插入需求 {} 条", requirementIndex);

        // 3b) 跟单（r47）：需求 id 落库之后才有得挂；INSERT IGNORE 让同一事务里重跑不重复。
        int followIndex = 0;
        for (Object[] row : DemoFixture.followRows(tenantId, requirementIds, refs)) {
            db.update("INSERT IGNORE INTO requirement_follow"
                    + " (tenant_id, requirement_id, user_id, org_id, note, created_at)"
                    + " VALUES (?,?,?,?,?, NOW(3))", row);
            followIndex++;
        }
        log.info("demo-reset: 插入跟单 {} 条", followIndex);

        // 3c) 自定义字段（r50，契约 §7）：3 个需求字段 + 1 个缺陷字段，13 条需求全部有
        // cost_center；DEMO-R-02 额外带 impact_systems 与 go_live_window。项目级字段不预置——
        // 验收要现建一个 scopeProjectId=PRJ-VEN-A 的字段来验「项目覆盖租户级」。
        insertCustomFields(tenantId, requirementIds);

        // 4) 任务（甘特「任务」视图的数据来源，全部挂演示迭代）
        List<Long> taskIds = new ArrayList<>();
        int taskIndex = 0;
        for (Object[] row : DemoFixture.taskRows(refs)) {
            String requirementCode = (String) row[0];
            Long requirementId = requirementIds.get(requirementCode);
            LocalDateTime doneAt = row[7] == null ? LocalDateTime.now()
                    : (LocalDateTime) row[7];
            taskIds.add(db.insert("INSERT INTO task (tenant_id, requirement_id, sprint_id, title,"
                            + " assignee_id, estimate_hours, start_date, due_date, status, sort_no,"
                            + " domain_id, created_by, updated_by, updated_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    tenantId, requirementId, sprintId, row[1], row[2], row[3],
                    Date.valueOf((LocalDate) row[4]), Date.valueOf((LocalDate) row[5]), row[6],
                    taskIndex++, requirementDomains.get(requirementCode), pm, pm,
                    Timestamp.valueOf(doneAt)));
        }

        // 5) 用例（挂既有测试模块；模块属定义数据，重置不删）
        List<Long> caseIds = new ArrayList<>();
        List<Long> caseRequirements = new ArrayList<>();
        for (Object[] row : DemoFixture.caseRows(refs)) {
            String requirementCode = (String) row[1];
            Long requirementId = requirementIds.get(requirementCode);
            Long vendorId = requirementVendors.get(requirementCode);
            long caseId = db.insert("INSERT INTO test_case (tenant_id, code, module_id, title, type,"
                            + " priority, automated, status, current_version, requirement_id,"
                            + " domain_id, vendor_id, created_by, updated_by)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    tenantId, row[0], row[6], row[2], row[3], row[4], 0, "ACTIVE", 1,
                    requirementId, row[5], vendorId, pm, pm);
            caseIds.add(caseId);
            caseRequirements.add(requirementId);
        }

        // 6) 测试计划 + 计划-用例（≥10 条，质量门禁/轮次才有可执行用例）
        long planId = db.insert("INSERT INTO test_plan (tenant_id, release_id, name, window_start,"
                        + " window_end, owner_id, status, gate_mode, domain_id, created_by, updated_by)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, releaseId, DemoFixture.PLAN_NAME,
                Timestamp.valueOf(LocalDateTime.now().minusDays(12).withHour(9).withMinute(0)),
                Timestamp.valueOf(LocalDateTime.now().plusDays(14).withHour(18).withMinute(0)),
                refs.get("user:qa1"), "DRAFT", "STRICT", refs.get("domain:ORD"), pm, pm);
        int planCaseIndex = 0;
        for (int i = 0; i < caseIds.size(); i++) {
            if (planCaseIndex++ >= DemoFixture.PLAN_CASE_COUNT) {
                break;
            }
            db.update("INSERT INTO test_plan_case (tenant_id, plan_id, case_id, case_version,"
                            + " requirement_id, executor_id, result) VALUES (?,?,?,?,?,?,?)",
                    tenantId, planId, caseIds.get(i), 1, caseRequirements.get(i),
                    refs.get("user:qa1"), "NOT_RUN");
        }

        // 7) 缺陷（承接厂商 VEN-A：vendor1 登录能看到这 3 条）
        for (Object[] row : DemoFixture.defectRows(refs)) {
            Long requirementId = requirementIds.get((String) row[1]);
            String status = (String) row[5];
            db.insert("INSERT INTO defect (tenant_id, code, requirement_id, release_id, title,"
                            + " severity, priority, status, reporter_id, handler_id, domain_id,"
                            + " vendor_id, closed_at, created_by, updated_by, expected_fix_date)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    tenantId, row[0], requirementId, releaseId, row[2], row[3], row[4], status,
                    pm, row[7], row[6], refs.get("vendor:VEN-A"),
                    "CLOSED".equals(status) ? Timestamp.valueOf(LocalDateTime.now()) : null,
                    pm, pm, nullOrDate((LocalDate) row[8]));
        }

        // 7b) r55 遗留缺陷：挂在已发布版本上，且都是 IN_PROGRESS（遗留缺陷列表的基线集）。
        Map<String, Long> legacyDefectIds = new LinkedHashMap<>();
        for (Object[] row : DemoFixture.legacyDefectRows(refs)) {
            Long requirementId = requirementIds.get((String) row[1]);
            long inserted = db.insert("INSERT INTO defect (tenant_id, code, requirement_id, release_id,"
                            + " title, severity, priority, status, reporter_id, handler_id, domain_id,"
                            + " vendor_id, closed_at, created_by, updated_by, expected_fix_date)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    tenantId, row[0], requirementId, publishedReleaseId, row[2], row[3], row[4],
                    row[5], pm, row[7], row[6], refs.get("vendor:VEN-A"), null, pm, pm,
                    // r56：DEMO-D-04 逾期 3 天、DEMO-D-06 逾期 1 天、DEMO-D-05 无截止日
                    nullOrDate((LocalDate) row[8]));
            legacyDefectIds.put((String) row[0], inserted);
        }

        // 7c) r55 演示处置：1 条逾期 WAIVE（due=昨天）+ 1 条 DEFER 到 DEMO-REL-1；第 3 条缺陷故意不登记，
        //     这样 summary 的 pending 才有值。targetReleaseId 用 version code 解析成 id，不写死数字。
        Map<String, Long> releaseIds = new LinkedHashMap<>();
        releaseIds.put(DemoFixture.RELEASE_CODE, releaseId);
        releaseIds.put(DemoFixture.RELEASE2_CODE, publishedReleaseId);
        for (Object[] row : DemoFixture.dispositionRows(today, releaseIds)) {
            db.insert("INSERT INTO defect_disposition (tenant_id, defect_id, release_id, measure,"
                            + " target_release_id, reason, closing_condition, due_date, status,"
                            + " created_by) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    tenantId, legacyDefectIds.get((String) row[0]), publishedReleaseId, row[1], row[5],
                    row[2], row[3], Date.valueOf((java.time.LocalDate) row[4]), "ACTIVE", pm);
        }
        log.info("demo-reset: 插入遗留缺陷 {} / 处置 {}", DemoFixture.LEGACY_DEFECT_COUNT,
                DemoFixture.DISPOSITION_COUNT);

        // 8) 通知（恰好 4 条 = DemoFixture.NOTIFICATION_COUNT；修复前是 99+）
        for (Object[] row : DemoFixture.notificationRows(refs)) {
            db.insert("INSERT INTO notification (tenant_id, user_id, type, title, content, biz_type)"
                    + " VALUES (?,?,?,?,?,?)",
                    tenantId, row[0], row[1], row[2], row[3], row[4]);
        }

        // 9) 演示报表（r16）：紧跟 report_definition 的整表 purge 之后回填 2 行，PRIVATE + 属主 admin。
        // 「先清后插」而不是 upsert：唯一键含 owner_id+name+active_flag，upsert 表达不了「上一轮多出来的
        // 那张必须消失」。行形状（列顺序、scope、owner_role）由 DemoFixture.reportRows 一处拥有；
        // 插入与删除同事务，插一半失败会连 12 条需求一起回滚，不会留下「有报表没数据」的演示态。
        for (Object[] row : DemoFixture.reportRows(tenantId, refs)) {
            db.insert("INSERT INTO report_definition (tenant_id, name, dataset, definition_json,"
                    + " chart_type, owner_id, owner_role, scope, scope_ref, status,"
                    + " created_by, updated_by, version)"
                    + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)", row);
        }
        log.info("demo-reset: 插入演示报表 {} 张", DemoFixture.REPORT_COUNT);

        // 9b) 需求池保存视图（r54 / DESIGN-POOL-QUERY §7）：1 条 PRIVATE（属主 po1、默认视图）+
        //     1 条 SHARED（属主 admin）。与报表同样「先清后插」：pool_view 已在 DELETE_ORDER 里整表清，
        //     上一轮用户手建的视图必须一起消失，否则演示态不可重复。
        //
        //     依赖顺序：两条视图都只引用 sys_user（第 0 步已插入），不引用需求——所以放在需求之后、
        //     任何位置都安全；放在这里是因为它属于「池子的演示态」，与 9) 的报表同批插入便于阅读。
        for (Object[] row : DemoFixture.poolViewRows(tenantId, refs)) {
            db.insert("INSERT INTO pool_view (tenant_id, owner_id, name, scope, definition, is_default)"
                    + " VALUES (?,?,?,?,?,?)", row);
        }
        log.info("demo-reset: 插入需求池视图 {} 个", DemoFixture.POOL_VIEW_COUNT);

        // 10) PDR 评审演示夹具（r41 / 设计 §9）：项目组 + 1 张在评单 + 6 条分类意见（含 1 条已转
        //     任务）+ 2 个附件。挂 DEMO-R-02（PDR，ORD 域），与 DEMO-PROJ-1 同域，评审人选项目组。
        // r49：项目与名册已在上面的第 0 步按契约 §7 整体插入；这里只取主项目引用，
        // 不再单独建一个「PDR 项目」——同一批业务数据只能有一个项目归属。
        Long projectId = refs.get("project:" + DemoFixture.PROJECT_CODE);
        String reviewCode = "DEMO-R-02";
        Long reviewRequirementId = requirementIds.get(reviewCode);
        List<Long> reviewerIds = new ArrayList<>();
        for (String username : List.of("po1", "dev1", "dev2", "qa1")) {
            Long userId = refs.get("user:" + username);
            if (userId != null) {
                reviewerIds.add(userId);
            }
        }
        long reviewId = db.insert("INSERT INTO pdr_review (tenant_id, requirement_id, project_id,"
                        + " mode, status, initiator_id, reviewer_ids, reviewer_source, note, due_at,"
                        + " created_by, updated_by) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, reviewRequirementId, projectId, "MODE_ALL", "IN_REVIEW", pm,
                jsonIds(reviewerIds), "PROJECT",
                "演示：意见按 9 类归集，任一条可直接转成研发任务",
                Timestamp.valueOf(LocalDateTime.now().plusDays(3)), pm, pm);

        // 一条 TASKED 的意见指向真实任务（先有任务才有意见），其余 OPEN。
        Long taskedTaskId = taskIds.isEmpty() ? null : taskIds.get(0);
        String[][] opinions = {
                {"po1", "1", "PASS", "RANGE", "评审范围只写了采购单，未覆盖到货签收"},
                {"po1", "2", "PASS", "RANGE", "与既有订单状态机的衔接需要一张流程图"},
                {"po1", "3", "PASS", "ACCEPTANCE", "验收标准缺少「审批超时」的判定口径"},
                {"dev1", "1", "PASS", "TECH", "移动端需要新增一个审批聚合接口"},
                {"dev1", "2", "PASS", "DATA", "历史订单的审批留痕需要兼容旧表结构"},
                {"dev2", "1", "NEED_CHANGE", "TECH", "第三方推送通道未定，建议先做站内消息"}};
        int opinionIndex = 0;
        for (String[] opinion : opinions) {
            Long reviewerId = refs.get("user:" + opinion[0]);
            if (reviewerId == null) {
                continue;
            }
            boolean tasked = opinionIndex == 0 && taskedTaskId != null;
            db.insert("INSERT INTO pdr_review_opinion (tenant_id, review_id, reviewer_id, seq,"
                            + " decision, category, comment, status, task_id, created_by, updated_by)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                    tenantId, reviewId, reviewerId, Integer.parseInt(opinion[1]), opinion[2],
                    opinion[3], opinion[4], tasked ? "TASKED" : "OPEN",
                    tasked ? taskedTaskId : null, reviewerId, reviewerId);
            opinionIndex++;
        }

        // 2 个附件：真的落盘（否则列表有行、下载 404）。
        Object[][] files = {
                {"规格说明.pdf", "application/pdf", "%PDF-1.4\n% 演示评审附件：规格说明\n"},
                {"差异样例.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                        "demo-xlsx-placeholder"}};
        for (Object[] file : files) {
            String fileName = (String) file[0];
            String content = (String) file[2];
            String stored = java.util.UUID.randomUUID() + "-" + fileName;
            writeDemoAttachment(stored, content);
            db.insert("INSERT INTO attachment (tenant_id, biz_type, biz_id, file_name, path, size,"
                            + " content_type, sha256, uploader_id, domain_id, vendor_id,"
                            + " created_by, updated_by) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    tenantId, "PDR_REVIEW", reviewId, fileName, stored,
                    (long) content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
                    file[1], sha256(content), pm, refs.get("domain:ORD"), null, pm, pm);
        }
        log.info("demo-reset: 插入 PDR 评审 {} 张 / 意见 {} 条 / 附件 {} 个",
                DemoFixture.PDR_REVIEW_COUNT, DemoFixture.PDR_OPINION_COUNT,
                DemoFixture.PDR_ATTACHMENT_COUNT);

        // 11) 项目复盘演示夹具（r51 / 契约 §7）：PHASE + INCIDENT 各一张，措施 4 + 3 条，
        //     一张故障报告附件，一个 RETROSPECTIVE 自定义字段。code 固定成 RTO-DEMO-*，
        //     让生产编号 RTO-<n> 的自增不被演示数据污染。
        long phaseRetroId = db.insert("INSERT INTO retrospective (tenant_id, code, type, title,"
                        + " project_id, release_id, trigger_reason, status, owner_user_id, objective,"
                        + " actual, highlights, problems, risks, incident_scope, domain_id, vendor_id,"
                        + " created_by, updated_by) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, "RTO-DEMO-1", "PHASE", "演示：2026-11 大版本复盘",
                projectId, releaseId, "BIG_RELEASE", "IN_PROGRESS", pm,
                "大版本上线后一周内收口过程问题，沉淀可复用的改进措施",
                "版本按期发布，审批链路改造按期交付，遗留 3 条技术债",
                "需求评审前移后，返工率从 18% 降到 9%",
                "移动端审批接口在联调期才暴露聚合缺口",
                "第三方推送通道尚未选定，可能影响下个版本排期",
                null, refs.get("domain:ORD"), null, pm, pm);
        for (String requirementCode : List.of("DEMO-R-01", "DEMO-R-02", "DEMO-R-03")) {
            Long requirementId = requirementIds.get(requirementCode);
            if (requirementId != null) {
                db.update("INSERT INTO retro_requirement (tenant_id, retro_id, requirement_id)"
                        + " VALUES (?,?,?)", tenantId, phaseRetroId, requirementId);
            }
        }
        insertRetroAction(tenantId, phaseRetroId, 1, "补齐审批状态机的超时分支与回滚路径",
                refs.get("user:dev1"), today.plusDays(5), "单测覆盖 + 状态机评审", "OPEN", null, pm);
        insertRetroAction(tenantId, phaseRetroId, 2, "补充移动端审批聚合接口的设计文档",
                refs.get("user:dev2"), today.minusDays(2), "设计评审通过", "OPEN", null, pm);
        insertRetroAction(tenantId, phaseRetroId, 3, "历史订单审批留痕兼容旧表结构",
                refs.get("user:po1"), today.minusDays(1), "回归用例全绿", "DONE",
                Timestamp.valueOf(LocalDateTime.now().minusDays(1)), pm);
        insertRetroAction(tenantId, phaseRetroId, 4, "评估第三方推送通道并给出选型结论",
                refs.get("user:pm"), today.plusDays(10), "选型评审纪要", "OPEN", null, pm);

        long incidentRetroId = db.insert("INSERT INTO retrospective (tenant_id, code, type, title,"
                        + " project_id, release_id, trigger_reason, status, owner_user_id, objective,"
                        + " actual, highlights, problems, risks, incident_scope, domain_id, vendor_id,"
                        + " created_by, updated_by) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, "RTO-DEMO-2", "INCIDENT", "演示：审批通过后状态未流转 P1 故障复盘",
                projectId, null, "P1_DEFECT", "REVIEWING", pm,
                "定位审批状态未流转的根因，形成可验证的修复与回归措施",
                "故障持续 42 分钟，影响 3 个租户的审批单 118 张，已全部人工补推",
                "监控在 8 分钟内告警，止损时间早于上一轮同类故障",
                "状态机回调缺少幂等保护，重试时被静默丢弃",
                "同类回调还有两处，未做统一收口",
                "影响审批单 118 张，涉及订单金额约 240 万元", refs.get("domain:ORD"), null, pm, pm);
        for (String requirementCode : List.of("DEMO-R-03", "DEMO-R-04")) {
            Long requirementId = requirementIds.get(requirementCode);
            if (requirementId != null) {
                db.update("INSERT INTO retro_requirement (tenant_id, retro_id, requirement_id)"
                        + " VALUES (?,?,?)", tenantId, incidentRetroId, requirementId);
            }
        }
        insertRetroAction(tenantId, incidentRetroId, 1, "状态机回调增加幂等键与重试补偿",
                refs.get("user:dev1"), today.plusDays(3), "故障注入演练通过", "DOING", null, pm);
        insertRetroAction(tenantId, incidentRetroId, 2, "补充状态流转的回归用例并纳入门禁",
                refs.get("user:qa1"), today.plusDays(7), "门禁用例集全绿", "OPEN", null, pm);
        insertRetroAction(tenantId, incidentRetroId, 3, "统一收口其余两处状态回调",
                refs.get("user:dev2"), today.minusDays(3), "代码评审 + 单测覆盖", "DONE",
                Timestamp.valueOf(LocalDateTime.now().minusDays(2)), pm);

        // 1 条故障报告附件：真的落盘（列表有行，下载不能 404）。
        String reportName = "故障报告-审批状态未流转.md";
        String reportBody = "# 故障报告：审批通过后状态未流转\n\n- 影响：118 张审批单\n- 根因：回调缺少幂等保护\n";
        String reportStored = java.util.UUID.randomUUID() + "-" + reportName;
        writeDemoAttachment(reportStored, reportBody);
        db.insert("INSERT INTO attachment (tenant_id, biz_type, biz_id, file_name, path, size,"
                        + " content_type, sha256, uploader_id, domain_id, vendor_id,"
                        + " created_by, updated_by) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, "RETROSPECTIVE", incidentRetroId, reportName, reportStored,
                (long) reportBody.getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
                "text/markdown", sha256(reportBody), pm, refs.get("domain:ORD"), null, pm, pm);

        // 1 个 RETROSPECTIVE 自定义字段（契约 §7）：影响等级，三档下拉。
        long impactLevel = db.insert("INSERT INTO custom_field_def (tenant_id, biz_type, code, name,"
                        + " value_type, required, default_value, options_json, scope_project_id,"
                        + " enabled, sort_no, created_by, updated_by)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, "RETROSPECTIVE", "retro_impact_level", "影响等级", "SELECT", 0, null,
                "[{\"value\":\"HIGH\",\"label\":\"高\"},"
                        + "{\"value\":\"MEDIUM\",\"label\":\"中\"},"
                        + "{\"value\":\"LOW\",\"label\":\"低\"}]",
                null, 1, 10, 0L, 0L);
        db.update("INSERT INTO custom_field_value (tenant_id, field_id, biz_type, biz_id,"
                        + " value_text, updated_at) VALUES (?,?,?,?,?, NOW(3))",
                tenantId, impactLevel, "RETROSPECTIVE", phaseRetroId, "MEDIUM");
        db.update("INSERT INTO custom_field_value (tenant_id, field_id, biz_type, biz_id,"
                        + " value_text, updated_at) VALUES (?,?,?,?,?, NOW(3))",
                tenantId, impactLevel, "RETROSPECTIVE", incidentRetroId, "HIGH");
        log.info("demo-reset: 插入复盘单 {} 张 / 措施 {} 条",
                DemoFixture.RETRO_COUNT, DemoFixture.RETRO_ACTION_COUNT);
    }

    /** 复盘措施的单行插入；seq 在同一张复盘单内从 1 递增（uk_retro_action_seq）。 */
    private void insertRetroAction(long tenantId, long retroId, int seq, String content,
                                   Long ownerId, LocalDate dueDate, String verifyMethod,
                                   String status, Timestamp completedAt, long actor) {
        db.update("INSERT INTO retro_action (tenant_id, retro_id, seq, content, owner_user_id,"
                        + " due_date, verify_method, status, completed_at, created_by, updated_by)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                tenantId, retroId, seq, content, ownerId, Date.valueOf(dueDate), verifyMethod,
                status, completedAt, actor, actor);
    }

    /** 演示附件落盘（与 AttachmentService 同一个根目录：{@code platform.attachment.dir}）。 */
    private void writeDemoAttachment(String stored, String content) {
        try {
            java.nio.file.Files.createDirectories(attachmentRoot);
            java.nio.file.Files.writeString(attachmentRoot.resolve(stored), content,
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("演示附件写入失败：" + stored, ex);
        }
    }

    private static String sha256(String text) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    /** 可空日期：{@code NULL} 表示「没有约定截止日」，不是「今天」。 */
    private static Date nullOrDate(LocalDate date) {
        return date == null ? null : Date.valueOf(date);
    }

    /** reviewer_ids 是手写 JSON 数字数组；不为此拉 ObjectMapper。 */
    private static String jsonIds(List<Long> ids) {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(ids.get(i));
        }
        return builder.append(']').toString();
    }

    // ------------------------------------------------------------------ 不变量

    /** 4 条口径不变量（AC-13）+ 夹具痕迹清零。数字来自 {@link DemoFixture}，不是随手写死。 */
    private Map<String, Long> invariants(long tenantId) {
        Map<String, Long> invariants = new LinkedHashMap<>();
        invariants.put("po1Visible", visibleRequirements(tenantId, "po1"));
        invariants.put("vendorAVisible", visibleRequirements(tenantId, "vendor1"));
        invariants.put("vendorBVisible", visibleRequirements(tenantId, "vendor2"));
        invariants.put("fixtureTraces", fixtureTraces(tenantId));
        invariants.put("actualDaysOver30", db.count(
                "SELECT COUNT(*) FROM requirement WHERE tenant_id = ? AND actual_days > ?",
                tenantId, ACTUAL_DAYS_LIMIT));
        invariants.put("overdueGanttRows", overdueGanttRows(tenantId));
        return invariants;
    }

    private List<String> violations(long tenantId, Map<String, Long> counts) {
        List<String> violations = new ArrayList<>();
        expect(violations, "需求总数", counts.get("requirements"), DemoFixture.REQUIREMENT_COUNT);
        expect(violations, "跟单数", counts.get("follows"), DemoFixture.FOLLOW_COUNT);
        expect(violations, "版本数", counts.get("releases"), DemoFixture.RELEASE_COUNT);
        expect(violations, "迭代数", counts.get("sprints"), DemoFixture.SPRINT_COUNT);
        expect(violations, "任务数", counts.get("tasks"), DemoFixture.TASK_COUNT);
        expect(violations, "迭代需求数", counts.get("sprintRequirements"),
                DemoFixture.SPRINT1_REQUIREMENT_COUNT);
        expect(violations, "PDR 评审单数", counts.get("pdrReviews"), DemoFixture.PDR_REVIEW_COUNT);
        expect(violations, "PDR 评审意见数", counts.get("pdrOpinions"),
                DemoFixture.PDR_OPINION_COUNT);
        expect(violations, "复盘单数", counts.get("retrospectives"), DemoFixture.RETRO_COUNT);
        expect(violations, "复盘措施数", counts.get("retroActions"), DemoFixture.RETRO_ACTION_COUNT);
        expect(violations, "复盘关联需求数", counts.get("retroRequirements"),
                DemoFixture.RETRO_REQUIREMENT_COUNT);
        expect(violations, "复盘附件数", counts.get("retroAttachments"),
                DemoFixture.RETRO_ATTACHMENT_COUNT);
        expect(violations, "复盘自定义字段数", counts.get("retroCustomFields"),
                DemoFixture.RETRO_CUSTOM_FIELD_COUNT);
        expect(violations, "项目组成员数", counts.get("projectMembers"),
                DemoFixture.PROJECT_MEMBER_COUNT);
        // r49：2 组 / 3 产品 / 8 模块 / 3 项目 / 4 条项目×产品（契约 §8 S8-1 的夹具前置）。
        expect(violations, "项目组数", counts.get("projectGroups"), DemoFixture.GROUP_COUNT);
        expect(violations, "产品数", counts.get("products"), DemoFixture.PRODUCT_COUNT);
        expect(violations, "模块数", counts.get("modules"), DemoFixture.MODULE_COUNT);
        expect(violations, "项目数", counts.get("projects"), DemoFixture.PROJECT_COUNT);
        expect(violations, "项目×产品数", counts.get("projectProducts"),
                DemoFixture.PROJECT_PRODUCT_COUNT);
        expect(violations, "用例数", counts.get("testCases"), DemoFixture.CASE_COUNT);
        expect(violations, "测试计划数", counts.get("testPlans"), DemoFixture.PLAN_COUNT);
        expect(violations, "计划用例数", counts.get("planCases"), DemoFixture.PLAN_CASE_COUNT);
        expect(violations, "缺陷数", counts.get("defects"), DemoFixture.DEFECT_COUNT);
        expect(violations, "处置数", counts.get("dispositions"), DemoFixture.DISPOSITION_COUNT);
        expect(violations, "po1 可见需求", counts.get("po1Visible"), DemoFixture.PO1_VISIBLE);
        expect(violations, "vendor1（VEN-A）可见需求", counts.get("vendorAVisible"),
                DemoFixture.VENDOR_A_VISIBLE);
        expect(violations, "vendor2（VEN-B）可见需求", counts.get("vendorBVisible"),
                DemoFixture.VENDOR_B_VISIBLE);
        expect(violations, "夹具痕迹（s1-/s5-/s7-/neg-sm-）", counts.get("fixtureTraces"), 0);
        expect(violations, "人天 > 30 的残留", counts.get("actualDaysOver30"), 0);
        expect(violations, "甘特逾期行", counts.get("overdueGanttRows"), 0);
        expect(violations, "通知", counts.get("notifications"), DemoFixture.NOTIFICATION_COUNT);
        // r15：四张原先漏删的表必须真的清空（执行器保留 V9 种子的 2 行）。
        // r16：报表定义不再是 0——重置要预置 2 张演示报表；名称集合另行断言（只比行数会让
        // 「2 张但都是探针名」通过）。probeReports 仍是 0：它是 reports=2 子集上的过滤结果。
        expect(violations, "报表定义", counts.get("reports"), DemoFixture.REPORT_COUNT);
        List<String> names = reportNames(tenantId);
        if (!new TreeSet<>(names).equals(new TreeSet<>(DemoFixture.REPORT_NAMES))) {
            List<String> sorted = new ArrayList<>(names);
            sorted.sort(Comparator.naturalOrder());
            violations.add("报表名称集合应为 " + DemoFixture.REPORT_NAMES + "，实际 " + sorted);
        }
        expect(violations, "门户卡片配置", counts.get("portalCards"), 0);
        expect(violations, "门户个人 pin", counts.get("portalPins"), 0);
        expect(violations, "测试执行器", counts.get("executors"), 2);
        expect(violations, "开放客户端", counts.get("apiClients"), 0);
        expect(violations, "报表探针残留", counts.get("probeReports"), 0);
        // r15-fix（QA D-01/D-02）：派生实例与门禁残留都必须归零，否则演示页会带着上一轮的痕迹。
        // testEnvs 不进断言：种子环境行是唯一合法基线，但人工建的环境不该让整次重置 409，
        // 它作为纯计数交给脚本按「残留 0 + 种子行在」核对。
        expect(violations, "测试策略（派生自 release）", counts.get("testStrategies"),
                DemoFixture.TEST_STRATEGY_COUNT);
        expect(violations, "门禁 RUN_TAG 残留（wf_definition/test_module/test_env）",
                counts.get("gateResidue"), DemoFixture.GATE_RESIDUE_COUNT);
        return violations;
    }

    private static void expect(List<String> violations, String label, Long actual, long expected) {
        if (actual == null || actual != expected) {
            violations.add(label + "应为 " + expected + "，实际 " + actual);
        }
    }

    private long fixtureTraces(long tenantId) {
        long traces = 0;
        for (String prefix : FIXTURE_PREFIXES) {
            String like = prefix + "%";
            traces += db.count("SELECT COUNT(*) FROM requirement WHERE tenant_id = ?"
                    + " AND (code LIKE ? OR title LIKE ?)", tenantId, like, like);
        }
        return traces;
    }

    /**
     * 甘特「逾期」的口径与 {@code GanttWarnings} 对齐：计划结束日早于今天且未收口。
     * 终态集合取各类型的收口状态，避免把「已完成的 8 条里的第 8 条」误判成逾期。
     */
    private long overdueGanttRows(long tenantId) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM requirement WHERE tenant_id = ?"
                + " AND plan_end_date IS NOT NULL AND plan_end_date < ? AND status NOT IN (");
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        params.add(Date.valueOf(LocalDate.now()));
        for (int i = 0; i < TERMINAL_STATUSES.size(); i++) {
            sql.append(i == 0 ? "?" : ", ?");
            params.add(TERMINAL_STATUSES.get(i));
        }
        sql.append(')');
        return db.count(sql.toString(), params.toArray());
    }

    // ------------------------------------------------------------------ 可见性（真实范围引擎）

    /**
     * 用生产同一条链路算「这个账号能看到几条需求」：{@link UserIdentity#scope()} 决定分档，
     * {@link ScopeSql#forTable} 生成谓词。
     *
     * <p>不写死 8/3/0 的原因：写死只能证明插入语句跑过了，不能证明隔离口径正确；而隔离口径
     * 正是这次演示要给人看的东西。角色/域/组织子树从库里现读，与登录时的解析方式一致。</p>
     */
    private long visibleRequirements(long tenantId, String username) {
        DataScope scope = scopeOf(tenantId, username);
        SqlPredicate predicate = ScopeSql.forTable("requirement", "r", scope);
        Long value = namedJdbc.queryForObject(
                "SELECT COUNT(*) FROM requirement r WHERE " + predicate.sql(),
                predicate.params(), Long.class);
        return value == null ? 0L : value;
    }

    private DataScope scopeOf(long tenantId, String username) {
        Object[] user = db.row("SELECT id, name, vendor_id, org_id FROM sys_user"
                        + " WHERE tenant_id = ? AND username = ?", tenantId, username)
                .orElseThrow(() -> new ApiException(409, "DEMO_RESET_TENANT",
                        "账号 " + username + " 不存在：先执行 make platform-seed", Map.of()));
        long userId = SysDb.asLong(user[0]);
        Long vendorId = SysDb.asNullableLong(user[2]);
        List<String> roles = db.scalars("SELECT r.code FROM sys_user_role ur"
                        + " JOIN sys_role r ON r.id = ur.role_id"
                        + " WHERE ur.tenant_id = ? AND ur.user_id = ? ORDER BY r.code", tenantId, userId)
                .stream().map(SysDb::asString).toList();
        Set<Long> domainIds = new LinkedHashSet<>();
        for (Object value : db.scalars("SELECT domain_id FROM sys_user_domain"
                + " WHERE tenant_id = ? AND user_id = ? ORDER BY domain_id", tenantId, userId)) {
            domainIds.add(SysDb.asLong(value));
        }
        Set<Long> orgSubtree = orgSubtree(tenantId, SysDb.asNullableLong(user[3]));
        return new UserIdentity(userId, tenantId, username, SysDb.asString(user[1]), tenantCode, "演示租户",
                roles, domainIds, vendorId, orgSubtree).scope();
    }

    /** 组织子树：与 {@code AuthService} 同一条 LIKE 前缀查询（{@code path} 是祖先 id 链）。 */
    private Set<Long> orgSubtree(long tenantId, Long orgId) {
        Set<Long> ids = new LinkedHashSet<>();
        if (orgId == null) {
            return ids;
        }
        String path = db.row("SELECT path FROM sys_org WHERE tenant_id = ? AND id = ?", tenantId, orgId)
                .map(row -> SysDb.asString(row[0])).orElse(null);
        if (path == null) {
            return ids;
        }
        for (Object value : db.scalars("SELECT id FROM sys_org WHERE tenant_id = ? AND path LIKE ?",
                tenantId, path + "%")) {
            ids.add(SysDb.asLong(value));
        }
        return ids;
    }
}
