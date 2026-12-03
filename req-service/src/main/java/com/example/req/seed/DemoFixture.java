package com.example.req.seed;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 演示数据集的代码常量与行定义。
 *
 * <p>重置算法（{@link DemoResetService}）只从这里取「删什么、插什么」，数据与算法分离：
 * 改数据集不动回滚/不变量逻辑；改删除顺序只改 {@link #DELETE_ORDER} 一处——顺序散落在两处
 * 时，外键拓扑一变必漏一处，而 MySQL 的这些表没有 FK 约束，漏删只会静默留下孤儿行。</p>
 *
 * <p>规模由 PRD AC-13 钉死：需求 13 条（9 条 po1 组织 / 3 条 VEN-A / 1 条 VEN-C；r47 追加 1 条相似 PDR）、版本 1、
 * 迭代 1、用例 12、缺陷 3、测试计划 1（挂 10 条用例）、任务 8、通知 4。请求的隔离口径
 * （{@code po1=8}、{@code vendor1=3}、{@code vendor2=0}）由 {@link DemoResetService} 按真实的
 * 数据范围规则自检，不在数据里写死结论。</p>
 *
 * <p>日期是「相对今天」的：{@code -12} 表示 12 天前。演示数据集因此永远不过期（甘特图上
 * 没有逾期红条），而计数与幂等性不受影响——同一天连跑两次插入的行完全一致。</p>
 */
public final class DemoFixture {

    private DemoFixture() {
    }

    /** 演示租户：与 {@link SeedService} 同一套种子（15 账号 / 7 域 / 3 厂商）。 */
    public static final String TENANT_CODE = "t1";

    public static final String REQUIREMENT_CODE_PREFIX = "DEMO-R-";
    public static final String CASE_CODE_PREFIX = "DEMO-C-";
    public static final String DEFECT_CODE_PREFIX = "DEMO-D-";
    public static final String RELEASE_CODE = "DEMO-REL-1";
    /**
     * r55 第二个版本：<b>已发布</b>，用来承载「遗留缺陷」。
     *
     * <p>为什么要再加一个版本而不是把遗留缺陷挂到 {@code DEMO-REL-1}：契约 §5 R1 规定只有
     * {@code PUBLISHED} 版本上的缺陷才允许登记处置，而 {@code DEMO-REL-1} 在演示里必须保持
     * {@code PLAN}（它要走完 release-flow 才会发布）。所以「已发布的上一版」是演示必需的历史，
     * 不是随手加的数据——发布日取「昨天」，让演示里的逾期样本一眼能对上。</p>
     */
    public static final String RELEASE2_CODE = "DEMO-REL-2";
    public static final String RELEASE2_NAME = "演示版本 2026-11（已发布）";
    /**
     * r53 演示迭代（契约 §7）：名字就是身份，脚本与文档都按它找行。
     *
     * <p>r53 之前只有一个 PLANNING 迭代、起止日跟着「今天」浮动。契约 §7 把迭代钉成固定日历：
     * 迭代 1 ACTIVE 2026-11-20~2026-12-10、迭代 2 PLANNING 2026-12-11~2026-12-31。固定日期的代价是
     * 「今天」一旦越过后半段，甘特图会出现逾期红条（脚本里的 {@code overdueGanttRows=0} 会红），
     * 收益是燃尽图/资源日历的每一天都能手算复核——这正是 r53 验收 S3/S4 要的东西，所以按契约取固定日期。</p>
     */
    public static final String SPRINT_NAME = "DEMO-SPRINT-1";
    public static final String SPRINT2_NAME = "DEMO-SPRINT-2";
    public static final java.time.LocalDate SPRINT1_START = java.time.LocalDate.of(2026, 11, 20);
    public static final java.time.LocalDate SPRINT1_END = java.time.LocalDate.of(2026, 12, 10);
    public static final java.time.LocalDate SPRINT2_START = java.time.LocalDate.of(2026, 12, 11);
    public static final java.time.LocalDate SPRINT2_END = java.time.LocalDate.of(2026, 12, 31);
    public static final java.math.BigDecimal SPRINT1_CAPACITY = new java.math.BigDecimal("20.0");
    public static final java.math.BigDecimal SPRINT2_CAPACITY = new java.math.BigDecimal("15.0");
    /**
     * 挂进迭代 1 的 6 条需求（契约 §7「6 需求 + 8 任务」）。任务跨这 6 条需求：R-02/R-03 各有
     * 两条任务（一条开发、一条当日集中投入，用来制造资源冲突），其余各一条。
     */
    public static final java.util.List<String> SPRINT1_REQUIREMENT_CODES =
            java.util.List.of("DEMO-R-01", "DEMO-R-02", "DEMO-R-03", "DEMO-R-04", "DEMO-R-05", "DEMO-R-06");
    public static final long SPRINT1_REQUIREMENT_COUNT = 6;
    public static final String PLAN_NAME = "演示回归计划";
    /**
     * r49 四级项目模型的演示主项目：订单中台（契约 §7）。
     *
     * <p>{@code PROJECT_CODE}/{@code PROJECT_NAME} 是从 r41 PDR 夹具沿用的「主项目」名，
     * 值改成了 PRJ-ORD —— 演示里只留一套项目标识，避免「PDR 项目」和「业务项目」各存一份。</p>
     */
    public static final String PROJECT_CODE = "PRJ-ORD";
    public static final String PROJECT_NAME = "订单中台";
    public static final String PROJECT_ORD = "PRJ-ORD";
    public static final String PROJECT_INV = "PRJ-INV";
    public static final String PROJECT_VEN_A = "PRJ-VEN-A";
    public static final String GROUP_SUPPLY = "PG-SUPPLY";
    public static final String GROUP_DIGITAL = "PG-DIGITAL";
    public static final String PRODUCT_TRADE = "PRD-TRADE";
    public static final String PRODUCT_STOCK = "PRD-STOCK";
    public static final String PRODUCT_PORTAL = "PRD-PORTAL";

    /**
     * r32 演示交付：演示链要跑到 PUBLISHED，RD 的 MR 与实际人天是发布会话准入的第 4/5 项。
     *
     * <p>地址与工时只在这里收口一次——夹具、{@link DemoApprovalFixture} 与
     * {@code docs/teamflow/DEMO-RELEASE-FLOW.md} 引用同一份，避免「文档写 A、库里是 B」。</p>
     */
    public static final String MR_URL = "https://git.example.com/mr/r32-e2e";
    public static final BigDecimal ACTUAL_DAYS = new BigDecimal("2.0");

    /** 期望计数（AC-13）：服务自检与脚本渲染计数表共用同一组数字。 */
    public static final long REQUIREMENT_COUNT = 13;
    /** r55：DEMO-REL-1（PLAN）+ DEMO-REL-2（PUBLISHED）。 */
    public static final long RELEASE_COUNT = 2;
    public static final long SPRINT_COUNT = 2;
    public static final long TASK_COUNT = 8;
    public static final long MILESTONE_COUNT = 1;
    public static final long CASE_COUNT = 12;
    public static final long PLAN_COUNT = 1;
    public static final long PLAN_CASE_COUNT = 10;
    /** r55：3 条历史缺陷（DEMO-D-01..03）+ 3 条遗留缺陷（DEMO-D-04..06）。 */
    public static final long DEFECT_COUNT = 6;
    /** r55：遗留缺陷 3 条（已发布版本上）；其中 2 条有处置、1 条故意不登记。 */
    public static final long LEGACY_DEFECT_COUNT = 3;
    /** r55：演示里只有 2 条处置——1 条逾期 WAIVE、1 条 DEFER 到 DEMO-REL-1，第 3 条缺陷故意不登记。 */
    public static final long DISPOSITION_COUNT = 2;
    /**
     * 种子通知 4 条——不是"重置后全表通知数"。
     *
     * <p>重置事务（Tx1）写完这 4 条后，同一命令还会跑一遍演示审批链（Tx2/Tx3），再写 22 条
     * {@code APPROVAL}/{@code APPROVAL_RESULT} 通知；直接用 {@code SELECT COUNT(*)} 会看到 26
     * （r39 Q-5 的口径误会，不是回归）。要复核种子数，看自检 counts 而不是全表行数。</p>
     */
    public static final long NOTIFICATION_COUNT = 4;
    /** r15-fix：派生实例数据没有种子，重置后必须为 0（否则是 release 已删的孤儿）。 */
    public static final long TEST_STRATEGY_COUNT = 0;
    /** r15-fix：种子环境行（SeedService 种下、重置不重放）——门禁残留清掉后应恰好剩这一行。 */
    public static final long TEST_ENV_SEED_COUNT = 1;
    /** r15-fix：门禁 RUN_TAG 残留，三张种子表合计的唯一合法值。 */
    public static final long GATE_RESIDUE_COUNT = 0;
    /** r41 演示夹具：1 张在评单 + 6 条分类意见（其中 1 条 TASKED）+ 2 个附件。 */
    public static final long PDR_REVIEW_COUNT = 1;
    public static final long PDR_OPINION_COUNT = 6;
    public static final long PDR_ATTACHMENT_COUNT = 2;
    /** r51 演示夹具：2 张复盘单（PHASE IN_PROGRESS / INCIDENT REVIEWING）+ 7 条措施 + 5 条关联需求。 */
    public static final long RETRO_COUNT = 2;
    public static final long RETRO_ACTION_COUNT = 7;
    public static final long RETRO_REQUIREMENT_COUNT = 5;
    public static final long RETRO_ATTACHMENT_COUNT = 1;
    /** r51：1 个 RETROSPECTIVE 自定义字段（retro_impact_level）+ 2 条值。 */
    public static final long RETRO_CUSTOM_FIELD_COUNT = 1;
    /**
     * r49：项目名册 12 行 = ORD 7（po1/pm/dev1/dev2/qa1/biz1/vendor1）+ INV 2（pm/dev2）
     * + VEN-A 3（vpm1/dev1/vendor1）。{@code /projects/mine} 的期望值（dev1=2、vpm1=1、biz1=1）
     * 全部由这张名册派生，改动名册必须同步这里，否则 reset 的自检会先红。
     */
    public static final long PROJECT_MEMBER_COUNT = 12;
    /** r49：2 项目组 / 3 产品 / 8 模块 / 3 项目 / 4 条 project_product（契约 §7、§8 S8-1）。 */
    public static final long GROUP_COUNT = 2;
    public static final long PRODUCT_COUNT = 3;
    public static final long MODULE_COUNT = 8;
    public static final long PROJECT_COUNT = 3;
    public static final long PROJECT_PRODUCT_COUNT = 4;
    public static final long PO1_VISIBLE = 9;
    public static final long VENDOR_A_VISIBLE = 3;
    public static final long VENDOR_B_VISIBLE = 0;
    /**
     * r47 演示跟单：DEMO-R-02 上 6 个人「我也需要」（契约 §7）。
     *
     * <p>6 条里 2 条带备注、4 条不带——热度的 {@code followCount} 与「等的人说了什么」在演示里
     * 都要有样本；跟单人跨业务/二级企业/产品/厂商，刚好覆盖 {@code followers.orgs} 的分组展示。</p>
     */
    public static final long FOLLOW_COUNT = 6;
    /**
     * r26：演示夹具给 11 条非 BUS 需求（4 PDR + 7 RD）各建一张 APPROVED 工时评估单。
     *
     * <p>演示必须能「直接排期 / 直接开始开发」，所以评估门在演示数据里是已放行的；
     * 没有这 11 张单，概览卡片全是「未评估」、动作行全是禁用，演示反而卡死。</p>
     */
    public static final long ESTIMATE_APPROVED_COUNT = 12;
    /** 评估单必须全部收口：在途 0 张，否则演示里的门停在「待审核」。 */
    public static final long ESTIMATE_PENDING_COUNT = 0;
    /** 有生效评估单的需求数 = 12（与 {@link #ESTIMATE_APPROVED_COUNT} 一致，防重复建单）。 */
    public static final long ESTIMATE_REQUIREMENT_COUNT = 12;

    /**
     * 保留行的基线状态：{@code keepFilter} 只保证「行还在」，不保证「值还是种子值」。
     *
     * <p>V9 ⑤ 种下的两行执行器表达的是两条事实：{@code STUB-LOCAL} 启用但从未上报（→ NEVER）、
     * {@code LEGACY-OFF} 停用（→ DISABLED）。但 {@code last_report_at} / {@code report_count}
     * 是可写字段：s7 门禁会用 {@code UPDATE ... last_report_at = NOW() - INTERVAL 1/30/100 HOUR}
     * 验三档边界，最后再通过开放 API 上报一次（→ NOW）。行被 keepFilter 保住之后，这些改动
     * 会跨重置存活，演示台账就再也回不到 NEVER——下一次 {@code make test} 的 s7 会因为
     * 「种子里同时有 NEVER 与 DISABLED」而红。所以重置必须把保留行也还原到种子基线：
     * 删表和还原字段是同一个「回到可演示的固定夹具」判断，仍由本文件一处拥有。</p>
     */
    public static final String RESTORE_KEPT_EXECUTOR_BASELINE =
            "UPDATE test_executor SET last_report_at = NULL, report_count = 0,"
                    + " enabled = CASE code WHEN 'STUB-LOCAL' THEN 1 ELSE 0 END"
                    + " WHERE tenant_id = ? AND code IN ('STUB-LOCAL','LEGACY-OFF')";

    /**
     * 门禁按 RUN_TAG 命名的探针行：{@code platform-verify.sh} / {@code platform-test-negative.sh} / q7
     * 每跑一次，就用「前缀 + hhmmss」在种子表里留下一行（{@code verify-wf-090925}、{@code neg-L1-190647}、
     * {@code 验证模块L1-190239}、{@code QA环境-1109190528}）。
     *
     * <p>它们是<b>行</b>而不是表——所以「整表不进序列」挡不住它们：重置后流程定义页、用例模块树、
     * 环境台账仍然挂着上一轮门禁的痕迹（r15 实测 253 / 204 / 19 行）。这三张表的种子由 req-service
     * 的 {@code SeedService} 种下（V1/V5 迁移只有 CREATE、没有 INSERT），删了没人重放，因此只能删
     * 命中本谓词的行，不能整表清空。</p>
     *
     * <p>这四个前缀是门禁命名约定的唯一一份拷贝（门禁脚本是跨进程的另一份，无法共享常量）；门禁若
     * 换了命名，必须同步这里——{@code qa-r15-table-coverage.sh} 会直接对库断言残留为 0。</p>
     */
    public static final String GATE_RUN_TAG_RESIDUE =
            "name LIKE 'verify-%' OR name LIKE 'neg-%' OR name LIKE '验证模块%' OR name LIKE 'QA环境-%'";

    /** 需要清理 {@link #GATE_RUN_TAG_RESIDUE} 的种子表：删除序列与 {@code counts()} 共用这一份。 */
    public static final List<String> RUN_TAG_RESIDUE_TABLES =
            List.of("test_env", "wf_definition", "test_module");

    /**
     * 门禁建的一次性账号：{@code s3u…} / {@code s5u…} / {@code s6u…} / {@code s7a…} / {@code s8u…}
     * （rbac 的 sN 用例）与 {@code t6p…} / {@code probe…}（平台负向/探针）。它们建号后多数只 disable
     * 自己那一份，跑失败的轮次会留下 ACTIVE 行——tenant 1 一度积累 66 个，PMO 角色 61 人 ACTIVE。
     *
     * <p>为什么这会影响交付：r30 的分级链是<b>按角色</b>解析会签人（AC-1 明确 PMO/ALL），
     * 61 个 PMO 成员意味着 n2 一次生成 61 条待办，三级链在演示环境永远走不完，AC-18 的端到端
     * 演示与 {@code release-flow-verify} 的 S2/S3 都不可重复。重置必须把「可演示的账号基线」
     * 也还原：只改 status（行保留、历史审计的用户名仍可解析），不动种子 15 个账号。
     */
    public static final String DISABLE_GATE_TEMP_USERS =
            "UPDATE sys_user SET status = 'DISABLED' WHERE tenant_id = ? AND status = 'ACTIVE'"
                    + " AND username NOT IN ('admin','pm','tl1','po1','biz1','biz2','suite1','dev1',"
                    + "'dev2','qa1','qa2','vendor1','vendor2','mgr1','vpm1')"
                    + " AND username REGEXP '^(s[0-9]+[a-z]*u|t[0-9]+[a-z]*|probe)[0-9]*$'";

    /**
     * 一条删除指令：{@code table} 必填，{@code keepFilter} 为可选的保留谓词（{@code null} = 整表清空）。
     *
     * <p>为什么把「保留」做成数据而不是第二份白名单：删哪些表、留哪些行是同一个领域判断，
     * 分散到两处（序列一份 + bash 快照一份）必然给出互相矛盾的结论。谓词里不要再写
     * {@code tenant_id}——外层 {@code WHERE tenant_id = ?} 已经收口，重复写只会让人以为可以跨租户。</p>
     *
     * <p>表名与谓词都只来自本文件的字面量，没有任何请求参数参与拼接，因此
     * {@code DELETE FROM <table> WHERE tenant_id = ? AND NOT (<keepFilter>)} 不存在注入面。</p>
     *
     * <p>{@code tenantPredicate} 是「本租户行」的谓词，默认 {@code tenant_id = ?}（一个参数）。
     * 少数子表没有 {@code tenant_id}（例如 {@code req_change_item} 只有
     * {@code (change_id, field)}），它们的本租户范围只能经父表子查询表达；这类表由
     * {@link #purgeByParent} 生成，谓词仍是本文件字面量，参数个数不变。</p>
     */
    public record TableReset(String table, String keepFilter, String tenantPredicate) {

        private static final String TENANT_SCOPE = "tenant_id = ?";

        /** 兼容两参形态：绝大多数表直接按 {@code tenant_id} 收口。 */
        public TableReset(String table, String keepFilter) {
            this(table, keepFilter, TENANT_SCOPE);
        }

        /** 整表清空：本租户该表没有需要跨重置存活的行。 */
        public static TableReset purge(String table) {
            return new TableReset(table, null);
        }

        /** 清空但保留谓词命中的行（迁移种子等「删了没人重放」的数据）。 */
        public static TableReset purgeExcept(String table, String keepFilter) {
            return new TableReset(table, keepFilter);
        }

        /**
         * 无 {@code tenant_id} 的子表：经父表子查询限定到本租户。
         *
         * <p>{@code req_change_item}（V16）与 {@code req_baseline_item}（V24）是这类表：主键分别是
         * {@code (change_id, field)} / {@code (baseline_id, requirement_id)}，都没有 {@code tenant_id}；
         * 父表 {@code req_change} / {@code req_baseline} 有 {@code tenant_id}，删除顺序又保证子表先于
         * 父表，所以子查询能看到待删的父行。硬拼 {@code WHERE tenant_id = ?} 会报
         * {@code Unknown column 'tenant_id'} 并让整个 demo-reset 500。</p>
         */
        public static TableReset purgeByParent(String table, String foreignKey, String parentTable) {
            return new TableReset(table, null,
                    foreignKey + " IN (SELECT id FROM " + parentTable + " WHERE tenant_id = ?)");
        }

        /**
         * 只清门禁 RUN_TAG 探针行，种子行与人工建的行都保留（谓词见 {@link #GATE_RUN_TAG_RESIDUE}）。
         *
         * <p>{@code keepFilter} 的语义是「要保住的<b>保留</b>谓词」，所以传下去的是残留模式的
         * <b>取反</b>：{@code DELETE ... WHERE tenant_id = ? AND NOT (NOT (<残留模式>))}，
         * 即只删命中残留的行。删除范围因此仍由本文件一处决定，不在 bash 里再维护第二份前缀清单。</p>
         */
        public static TableReset purgeRunTagResidue(String table) {
            return new TableReset(table, "NOT (" + GATE_RUN_TAG_RESIDUE + ")");
        }
    }

    /**
     * 删除顺序：子表 → 父表，一次一条 {@code DELETE ... WHERE tenant_id = ?}。
     *
     * <p>删业务实例数据；账号/角色/域/厂商/组织/指标定义/字典/集成配置等定义数据，以及
     * {@code test_module}/{@code wf_definition}/{@code test_env} 的<b>种子行</b>保留（AC-13「保留」清单）。
     * {@code audit_log} 也不删：它是只追加的审计轨迹，
     * 删掉既毁证据链，也会和「按时间窗对比审计增量」的既有断言拧着来。列表按 V1–V10 的引用拓扑排：
     * 先清评审、报告、门禁、计划轮次，再清用例/缺陷/审批，最后才动需求与版本。</p>
     *
     * <p>末尾四张是 r15 补入的漏删表（V10 的报表/卡配置、V9 的执行器、V1 的开放客户端）。迁移里
     * 一张 FOREIGN KEY 都没有，所以顺序写错不会报错、只会静默留下孤儿行——顺序因此仍由这张清单
     * 单点拥有：{@code portal_card_config} 的卡片 key 以 {@code report:<id>} 引用报表，先于
     * {@code report_definition}；{@code test_executor.api_client_id} 引用 {@code api_client}，
     * 先于 {@code api_client}。</p>
     *
     * <p>保留改由 {@code keepFilter} 表达，不再靠「不进序列」：{@code test_executor} 的两行
     * （STUB-LOCAL / LEGACY-OFF）来自 V9 ⑤ 迁移种子，而重置不重放迁移，故带
     * {@code code IN (...)} 过滤保留，只清门禁留下的 {@code S7-*} 探针行；{@code api_client}
     * 恰恰相反——V1 建表但没有任何种子，现存行全来自 CI/手工，故无过滤全清。
     * {@code branch_policy}（V9 ⑤ 种子 1 行）仍不进序列：同样是迁移种子，删了没人重放，
     * 而 /code-policies 要靠它渲染。</p>
     *
     * <p>r15-fix（QA D-01/D-02）补入两类运行时残留：{@code test_strategy} 是<b>派生</b>实例数据——
     * V5 只按「当时已有的 release」回填一版，重置删光 release 后不会重跑，留一行就是一行孤儿
     * （实测 209 行 release_id 全指向已删版本），故整表清空且排在 {@code release} <b>之前</b>；
     * 末尾三张则用 {@link TableReset#purgeRunTagResidue} 只清门禁 RUN_TAG 探针行。它们必须留在
     * 序列里，否则 {@code counts()} 的残留计数与这里的删除范围会各说一套。</p>
     */
    public static final List<TableReset> DELETE_ORDER = List.of(
            // r50 自定义字段：值表在前（无 FK，靠这里的顺序保证语义上的级联），
            // 定义表在后。两表都只有 tenant_id，直接整表清。
            TableReset.purge("custom_field_value"),
            TableReset.purge("custom_field_def"),
            // r54 保存视图：叶子表（只引用 tenant/user），重置后回填 2 行演示视图。
            TableReset.purge("pool_view"),
            // r51 复盘：措施 → 关联 → 主表，必须排在 requirement / `release` 之前。
            // 三张表都有 tenant_id，直接整表清；漏掉会让 demo-reset 后旧复盘单仍指向已删需求。
            TableReset.purge("retro_action"),
            TableReset.purge("retro_requirement"),
            TableReset.purge("retrospective"),
            TableReset.purge("test_case_review"),
            TableReset.purge("report_signoff"),
            TableReset.purge("test_report_version"),
            TableReset.purge("test_report"),
            TableReset.purge("quality_gate_waiver"),
            TableReset.purge("quality_gate_snapshot"),
            TableReset.purge("quality_gate_rule"),
            TableReset.purge("quality_gate"),
            TableReset.purge("release_review"),
            TableReset.purge("plan_change_log"),
            TableReset.purge("plan_assignment"),
            TableReset.purge("test_plan_round"),
            TableReset.purge("test_execution"),
            TableReset.purge("test_plan_case"),
            TableReset.purge("test_plan"),
            TableReset.purge("mr_comment"),
            TableReset.purge("mr_sync"),
            TableReset.purge("build_record"),
            TableReset.purge("artifact_record"),
            TableReset.purge("integration_sync_log"),
            TableReset.purge("api_call_log"),
            TableReset.purge("branch_policy_check"),
            TableReset.purge("test_case_step"),
            TableReset.purge("test_case_version"),
            TableReset.purge("test_case"),
            // r55：处置是缺陷的子表（按 defect_id 关联，没有外键但语义上从属），必须比 defect_history
            // 更早清——道理同 defect_history：先删引用方再删被引用方，否则 V32 之后这里会留孤儿行，
            // 下一次重置的「处置数」自检就会多出上次的残留。
            TableReset.purge("defect_disposition"),
            TableReset.purge("defect_history"),
            TableReset.purge("defect"),
            TableReset.purgeByParent("req_change_item", "change_id", "req_change"),
            TableReset.purge("req_change"),
            // 基线（V24）：项表只有 (baseline_id, requirement_id)，本租户范围经父表子查询表达；
            // 不删则 demo-reset 后旧基线仍 ACTIVE，下次 lock 的 n 会从 2 起跳、验收 S1-1 直接红。
            TableReset.purgeByParent("req_baseline_item", "baseline_id", "req_baseline"),
            TableReset.purge("req_baseline"),
            TableReset.purge("wf_cc"),
            TableReset.purge("wf_history"),
            TableReset.purge("wf_task"),
            TableReset.purge("wf_instance"),
            TableReset.purge("deploy_order_requirement"),
            TableReset.purge("deploy_order"),
            TableReset.purge("release_requirement"),
            TableReset.purge("milestone"),
            // r41：评审单/意见/项目组都指向需求，必须排在 requirement 之前。
            TableReset.purge("pdr_review_opinion"),
            TableReset.purge("pdr_review"),
            TableReset.purge("project_member"),
            // r49：项目×产品关系随项目走；产品/模块/项目组是平台主数据，同样按本租户整表重放，
            // 顺序放在 project 之后（关系 → 项目 → 产品 → 模块 → 项目组），没有 FK 也不会留孤儿。
            TableReset.purge("project_product"),
            TableReset.purge("project"),
            TableReset.purge("module"),
            TableReset.purge("product"),
            TableReset.purge("project_group"),
            TableReset.purge("task"),
            TableReset.purge("sprint"),
            TableReset.purge("attachment"),
            // r39：四张自动化表都指向 demand/需求，必须排在 requirement 之前；automation_run
            // 还带 requirement_id，漏删就会留下指向已删需求的孤儿（trim 后行数也不再是 0）。
            TableReset.purge("automation_run"),
            TableReset.purge("automation_event"),
            TableReset.purge("automation_rule"),
            // r47：跟单行指向需求，必须排在 requirement 之前。
            TableReset.purge("requirement_follow"),
            TableReset.purge("requirement_tag"),
            TableReset.purge("requirement_domain_rel"),
            TableReset.purge("requirement"),
            TableReset.purge("test_strategy"),
            TableReset.purge("`release`"),
            TableReset.purge("notification"),
            TableReset.purge("portal_card_config"),
            TableReset.purge("report_definition"),
            TableReset.purgeExcept("test_executor", "code IN ('STUB-LOCAL','LEGACY-OFF')"),
            TableReset.purge("api_client"),
            TableReset.purgeRunTagResidue("test_env"),
            TableReset.purgeRunTagResidue("wf_definition"),
            TableReset.purgeRunTagResidue("test_module"));

    // ---------------------------------------------------------------- 报表（r16）

    /**
     * 一张演示报表的定义：{@code report_definition} 的一行去掉租户与属主后的部分。
     *
     * <p>定义放代码常量而不是 JSON 文件/配置：AC-8 不允许第二套目录，「删什么、留什么、回填什么」
     * 继续单点收敛在本文件——服务端与脚本都不复制这张表清单。</p>
     *
     * <p>{@link #definitionJson()} 用固定键序字符串拼接、不引 ObjectMapper：字段顺序与缩进不能成为
     * 「两次重置是否逐字节相等」的隐变量（AC-6 按字段规范化比较，字节稳定最省事）。形状必须能被
     * deliver 的 {@code ReportDefinitionCodec.read} 反序列化；字段名写错不会静默，会在 run 上以
     * 400（{@code REPORT_UNKNOWN_FIELD}）立刻暴露，脚本的 run 断言就是它的探针。</p>
     */
    public record ReportFixture(String name, String dataset, List<String> rows,
                                List<String> columns, List<String> measures, String chartType) {

        /** 固定键序 {@code datasetId, rows, columns, measures, filters}；{@code filters} 恒为 {@code []}。 */
        public String definitionJson() {
            return "{\"datasetId\":" + jsonString(dataset)
                    + ",\"rows\":" + jsonArray(rows)
                    + ",\"columns\":" + jsonArray(columns)
                    + ",\"measures\":" + jsonArray(measures)
                    + ",\"filters\":[]}";
        }
    }

    /**
     * 两张演示报表，顺序即 {@link #REPORT_NAMES} 与 {@link #reportRows} 的顺序。
     *
     * <p>A 二维交叉表（域 × 状态，需求数 + 平均交付周期）；B 单维三度量（厂商，需求数 + 预估人天 +
     * 人天偏差）。B 必须用 {@code requirement}——人天类度量只在 deliver 的 {@code AnalyticsDatasets}
     * 注册（{@code :177-187}），本侧不复刻那份白名单，漂移由 run 的 400 与脚本断言暴露。</p>
     *
     * <p>演示数据现成够出数：域 ≥ 1 行、需求合计 12 &gt; 0；厂商列有 {@code VEN-A}×3 与 {@code VEN-C}×1，
     * 预估人天合计 62 &gt; 0。</p>
     */
    public static final List<ReportFixture> REPORTS = List.of(
            new ReportFixture("需求状态分布", "requirement", List.of("domain"), List.of("status"),
                    List.of("req.total", "cycle.avg"), "TABLE"),
            new ReportFixture("厂商交付概览", "requirement", List.of("vendor"), List.of(),
                    List.of("req.total", "effort.estimate", "effort.deviation"), "TABLE"));

    /** 名称集合的唯一定义源：不变量按「已排序集合」比较（中文排序不可依赖 MySQL collation）。 */
    public static final List<String> REPORT_NAMES =
            REPORTS.stream().map(ReportFixture::name).toList();

    /** 重置后 {@code report_definition} 应有的行数：与 {@link #REPORTS} 同源，不写第二份数字。 */
    public static final int REPORT_COUNT = REPORTS.size();

    /**
     * {@code report_definition} 的插入行，列顺序：
     * {@code tenant_id, name, dataset, definition_json, chart_type, owner_id, owner_role, scope,
     * scope_ref, status, created_by, updated_by, version}。
     *
     * <p>两张表都固定 {@code PRIVATE} + 属主 admin、{@code scope_ref} 留空（不 pin 门户）：演示账号
     * 自己建的表就是这个形态，vendor 账号看不到也改不了。缺 {@code user:admin} 时由 {@link #ref}
     * 抛错，而不是插出一行空属主（{@code owner_id NOT NULL} 会炸成 500）。</p>
     */
    public static List<Object[]> reportRows(long tenantId, Map<String, Long> refs) {
        Long ownerId = ref(refs, "user:admin");
        List<Object[]> rows = new ArrayList<>(REPORTS.size());
        for (ReportFixture report : REPORTS) {
            rows.add(new Object[]{
                    tenantId,
                    report.name(),
                    report.dataset(),
                    report.definitionJson(),
                    report.chartType(),
                    ownerId,
                    "admin",
                    "PRIVATE",
                    null,
                    "ACTIVE",
                    ownerId,
                    ownerId,
                    1});
        }
        return rows;
    }

    // ------------------------------------------------------------------ r54 保存视图

    /**
     * 演示视图夹具（DESIGN-POOL-QUERY §7）。
     *
     * <p>两条覆盖两个方向：<b>PRIVATE</b>（只有属主看得见的个人口径，且是默认视图）与
     * <b>SHARED</b>（本租户共享口径，属主平台管理员）。刻意不新增需求/版本/账号——演示数据
     * 的既有行数断言一条都不用改，视图只是「同一批需求的不同看法」。</p>
     *
     * <p>定义用规范化 JSON 的<b>字符串</b>而不是 map：插入是裸 SQL，与 {@code PoolViewViews}
     * 的序列化必须逐字一致（键序 version → filters → sort → columns，filters 内按维度顺序），
     * 否则「重置后的视图」与「用户自己存的视图」在库里长得不一样。</p>
     */
    public record PoolViewFixture(String name, String scope, String definition, boolean isDefault,
                                  String ownerKey) {
    }

    public static final List<PoolViewFixture> POOL_VIEWS = List.of(
            new PoolViewFixture("我的待评审", "PRIVATE",
                    "{\"version\":1,\"filters\":{\"status\":[\"PENDING_REVIEW\"]},"
                            + "\"sort\":{\"by\":\"updatedAt\",\"desc\":true},"
                            + "\"columns\":[\"code\",\"title\",\"status\",\"priority\","
                            + "\"ownerName\",\"updatedAt\"]}",
                    true, "user:pm"),
            new PoolViewFixture("Q4 高风险需求", "SHARED",
                    "{\"version\":1,\"filters\":{\"priority\":[\"P0\",\"P1\"],"
                            + "\"status\":[\"POOLED\",\"SCHEDULED\",\"IN_DEV\"]},"
                            + "\"sort\":{\"by\":\"priority\",\"desc\":false},"
                            + "\"columns\":[\"code\",\"title\",\"status\",\"priority\","
                            + "\"ownerName\",\"planEndDate\"]}",
                    false, "user:admin"));

    /** 重置后 {@code pool_view} 应有的行数：与 {@link #POOL_VIEWS} 同源，不写第二份数字。 */
    public static final int POOL_VIEW_COUNT = POOL_VIEWS.size();

    /**
     * {@code pool_view} 的插入行，列顺序：
     * {@code tenant_id, owner_id, name, scope, definition, is_default}。
     *
     * <p>{@code created_at/updated_at/version} 交给表默认值——裸 SQL 插入没必要自己编时间戳，
     * 让「重置出来的行」与「用户自己建的行」在时间语义上一致（都是服务端时间）。</p>
     */
    public static List<Object[]> poolViewRows(long tenantId, Map<String, Long> refs) {
        List<Object[]> rows = new ArrayList<>(POOL_VIEWS.size());
        for (PoolViewFixture fixture : POOL_VIEWS) {
            rows.add(new Object[]{
                    tenantId,
                    ref(refs, fixture.ownerKey()),
                    fixture.name(),
                    fixture.scope(),
                    fixture.definition(),
                    fixture.isDefault()});
        }
        return rows;
    }

    private static String jsonArray(List<String> values) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(jsonString(values.get(i)));
        }
        return out.append(']').toString();
    }

    /** 值只来自本文件的字面量（列/度量 code），既无引号也无反斜杠，故不做转义。 */
    private static String jsonString(String value) {
        return '"' + value + '"';
    }

    // ---------------------------------------------------------------- 需求

    /**
     * {@link #requirementRows} 产出的一行：[tenantId, code, type, parentCode, domainId, orgId,
     * reporterId, ownerUserId, ownerVendorId, title, priority, status, estimateDays, planStart,
     * planEnd, inRelease]。
     */
    public static final int R_TENANT = 0;
    public static final int R_CODE = 1;
    public static final int R_TYPE = 2;
    public static final int R_PARENT_CODE = 3;
    public static final int R_DOMAIN_ID = 4;
    public static final int R_ORG_ID = 5;
    public static final int R_REPORTER_ID = 6;
    public static final int R_OWNER_ID = 7;
    public static final int R_VENDOR_ID = 8;
    public static final int R_TITLE = 9;
    public static final int R_PRIORITY = 10;
    public static final int R_STATUS = 11;
    public static final int R_ESTIMATE = 12;
    public static final int R_PLAN_START = 13;
    public static final int R_PLAN_END = 14;
    public static final int R_IN_RELEASE = 15;

    /** r49：需求行末尾追加的三列（项目/产品/模块），由 {@link #PLACEMENTS} 解析成 id。 */
    public static final int R_PROJECT_ID = 16;
    public static final int R_PRODUCT_ID = 17;
    public static final int R_MODULE_ID = 18;
    /** r56：期望交付日（{@link LocalDate}，NULL = 没有约定交付日）。 */
    public static final int R_EXPECTED_DELIVERY = 19;

    /**
     * code, type, parentCode, domain, org, reporter, owner, vendor, title, priority, status,
     * estimateDays, startOffset, endOffset, inRelease。
     *
     * <p>前 8 条 origin 在 po1 所在的 SUPPLY 部门 → po1/biz1/suite1（BIZ 档按 origin 子树过滤）
     * 恰好看到 8 条；后 4 条 origin 在 IT 部门（不在 po1 子树内），其中 3 条承接厂商为 VEN-A
     * → vendor1（VENDOR 档按 owner/assignee 厂商过滤）看到 3 条，VEN-C 那条对 vendor2 不可见。
     * 域都在种子那 7 个域内 → 域档账号（pm/dev/qa/tl）看到全部 12 条。</p>
     *
     * <p>r25：VEN-A 承接链（{@code DEMO-R-09} 及其研发子需求 {@code DEMO-R-10/11}）整链纳入
     * {@code DEMO-REL-1}，让厂商视角的版本计划/用例库不再是空页。写法仍是同源两处：
     * {@code requirement.release_id = releaseId}（本表的 inRelease 列）与
     * {@code release_requirement} 一行（{@link DemoResetService} 插入时按同一个布尔值派生），
     * 不用 UPDATE 补关系。总数仍是 12 条需求 / 12 条用例，变的只是「哪些进了版本」。</p>
     *
     * <p>r32：{@code DEMO-R-01} 的初始态改成 {@code SUBMITTED}，由 {@link DemoApprovalFixture}（Tx3）
     * 走真实动作链 submit → 会签 → review_start → 会签 把它推回 {@code POOLED}。种子里的审批流水
     * 因此是「真跑出来的」，而不是直插 {@code wf_*} 拼出来的假夹具；净状态与 r31 之前一致
     * （POOLED 的 BUS 仍是可拆解的父需求），下游门禁的前置条件不变。</p>
     *
     * <p>r33：{@code DEMO-R-02} 的人天由 8 改为 5，与两个子 RD（{@code DEMO-R-03}=3、
     * {@code DEMO-R-04}=2）之和一致。<b>种子里父 PDR 的人天必须等于子项之和</b>：Tx3 对
     * {@code DEMO-R-04} 调 {@code RequirementService.deliver} 会触发
     * {@code refreshParentRollup} 把父需求滚成 3+2=5，而 Tx2 的工时评估单是按建单那一刻的
     * 8 天批的 —— 5 与 8 相差 37.5%，超过 {@code WbsEstimateService.STALE_THRESHOLD}（20%），
     * 演示卡片的评估单因此变 {@code STALE}（access a7 R2 红）。改成 5 后 rollup 不变、偏差 0。</p>
     */
    private static final String[][] REQUIREMENTS = {
            {"DEMO-R-01", "BUS", "", "ORD", "supplyOrg", "po1", "", "", "采购订单协同（业务提报）",
                    "P1", "SUBMITTED", "20", "-12", "8", "1"},
            {"DEMO-R-02", "PDR", "DEMO-R-01", "ORD", "supplyOrg", "pm", "po1", "",
                    "采购订单移动审批", "P1", "SCHEDULED", "5", "-10", "4", "1"},
            {"DEMO-R-03", "RD", "DEMO-R-02", "ORD", "supplyOrg", "pm", "dev1", "",
                    "订单审批接口", "P1", "IN_DEV", "3", "-6", "3", "1"},
            {"DEMO-R-04", "RD", "DEMO-R-02", "ORD", "supplyOrg", "pm", "dev2", "",
                    "订单审批页面", "P2", "PENDING_TEST", "2", "-5", "2", "1"},
            {"DEMO-R-05", "PDR", "DEMO-R-01", "INV", "supplyOrg", "pm", "po1", "",
                    "库存预警规则配置", "P2", "IN_DEV", "5", "-8", "6", "1"},
            {"DEMO-R-06", "RD", "DEMO-R-05", "INV", "supplyOrg", "pm", "dev1", "",
                    "库存预警定时任务", "P2", "IN_DEV", "4", "-4", "7", "1"},
            {"DEMO-R-07", "PDR", "DEMO-R-01", "LOG", "supplyOrg", "pm", "po1", "",
                    "到货签收无纸化", "P2", "DELIVERED", "6", "-14", "5", "1"},
            {"DEMO-R-08", "RD", "DEMO-R-07", "LOG", "supplyOrg", "pm", "dev2", "",
                    "签收回执生成", "P3", "DONE", "2", "-10", "-2", "1"},
            {"DEMO-R-09", "PDR", "", "ORD", "itOrg", "pm", "", "VEN-A",
                    "外协订单对账（VEN-A 承接）", "P2", "IN_DEV", "5", "-6", "9", "1"},
            {"DEMO-R-10", "RD", "DEMO-R-09", "ORD", "itOrg", "pm", "", "VEN-A",
                    "对账单导出", "P2", "PENDING_TEST", "3", "-3", "10", "1"},
            {"DEMO-R-11", "RD", "DEMO-R-09", "SUP", "itOrg", "pm", "", "VEN-A",
                    "供应商对账提醒", "P3", "IN_DEV", "2", "-2", "12", "1"},
            {"DEMO-R-12", "RD", "DEMO-R-09", "MDM", "itOrg", "pm", "", "VEN-C",
                    "主数据清洗脚本（VEN-C 承接）", "P3", "TODO", "2", "1", "14", "0"},
            // r47：与 DEMO-R-02「采购订单移动审批」高度相似的 PDR，供相似检索演示/门禁使用
            // （同域 + 同类型 + 2-gram 标题几乎全命中，契约 §7 要求相似度 ≥0.6）。
            {"DEMO-R-13", "PDR", "DEMO-R-01", "ORD", "supplyOrg", "pm", "po1", "",
                    "采购订单移动审批（二期）", "P2", "PENDING_ANALYSIS", "4", "-1", "6", "1"},
    };

    /**
     * 需求行；父需求用 code 表达（父行总在子行之前），由 {@link DemoResetService} 在插入时
     * 换成真实 id —— 既不引入第二套 id 常量，也不需要先插父后回填的第二次遍历。
     */
    public static List<Object[]> requirementRows(long tenantId, Map<String, Long> refs) {
        LocalDate today = LocalDate.now();
        List<Object[]> rows = new ArrayList<>(REQUIREMENTS.length);
        for (String[] spec : REQUIREMENTS) {
            Long domainId = ref(refs, "domain:" + spec[3]);
            Long orgId = ref(refs, spec[4]);
            Long reporterId = ref(refs, "user:" + spec[5]);
            Long ownerId = spec[6].isEmpty() ? null : ref(refs, "user:" + spec[6]);
            Long vendorId = spec[7].isEmpty() ? null : ref(refs, "vendor:" + spec[7]);
            rows.add(new Object[]{
                    tenantId,
                    spec[0],
                    spec[1],
                    spec[2],
                    domainId,
                    orgId,
                    reporterId,
                    ownerId,
                    vendorId,
                    spec[8],
                    spec[9],
                    spec[10],
                    Integer.valueOf(spec[11]),
                    today.plusDays(Integer.parseInt(spec[12])),
                    today.plusDays(Integer.parseInt(spec[13])),
                    "1".equals(spec[14]),
                    // r49：需求落到「项目 / 产品 / 模块」三元组（契约 §7）。空串 = 不挂，
                    // 历史行（V25 之前的真实数据）就是这种形态；演示数据里 13 条全部有归属。
                    refOrNull(refs, "project:", placement(spec[0])[1]),
                    refOrNull(refs, "product:", placement(spec[0])[2]),
                    refOrNull(refs, "module:", placement(spec[0])[3]),
                    expectedDeliveryDate(spec[0], today)});
        }
        return rows;
    }

    /**
     * r56 逾期中心的演示样本（契约 §7）：<b>只有</b>它们的截止日不是 NULL，且都已经过去。
     *
     * <p>把「哪几条演示数据逾期」集中成两个常量/映射而不是散在 SQL 里：门禁要断言
     * 「REQUIREMENT 1 条 / DEFECT 2 条」时读的是同一份事实，改一处就同时改了夹具与断言。</p>
     */
    public static final String OVERDUE_REQUIREMENT_CODE = "DEMO-R-06";

    /** 缺陷 code → 期望修复日相对今天的天数（-3 = D-04 逾期 3 天，-1 = D-06 逾期 1 天）。 */
    private static final Map<String, Integer> DEFECT_OVERDUE_OFFSETS = Map.of(
            "DEMO-D-04", -3,
            "DEMO-D-06", -1);

    /** 期望交付日：{@code DEMO-R-06} = 昨天（overdueDays = 1），其余 NULL。 */
    public static LocalDate expectedDeliveryDate(String requirementCode, LocalDate today) {
        return OVERDUE_REQUIREMENT_CODE.equals(requirementCode) ? today.minusDays(1) : null;
    }

    /** 期望修复日：只有 {@link #DEFECT_OVERDUE_OFFSETS} 里的缺陷有，且都在过去。 */
    public static LocalDate expectedFixDate(String defectCode, LocalDate today) {
        Integer offset = DEFECT_OVERDUE_OFFSETS.get(defectCode);
        return offset == null ? null : today.plusDays(offset);
    }

    /**
     * r49 演示主数据：项目组 / 产品 / 模块 / 项目 / 项目×产品（契约 §7）。
     *
     * <p>行形状与需求表同样的约定：数组里只写 code，id 由 {@code DemoResetService} 插入时回填到
     * {@code refs}（{@code project:PRJ-ORD} 这类键）。这样夹具里没有第二个 id 来源，重置两次
     * 也不会因为自增 id 变了而对不上。</p>
     */
    private static final String[][] GROUPS = {
            {"PG-SUPPLY", "供应链平台组", "采购与库存两条自研线"},
            {"PG-DIGITAL", "数字化组", "对外门户与数字化产品"},
    };

    /** code, name, note。3 个产品，PRD-STOCK 同时挂在 ORD 与 INV（契约 §8 S2-1）。 */
    private static final String[][] PRODUCTS = {
            {"PRD-TRADE", "交易中心", "下单、结算、对账"},
            {"PRD-STOCK", "库存中心", "入库、出库、盘点"},
            {"PRD-PORTAL", "供应商门户", "供应商侧登录与订单查询"},
    };

    /** productCode, code, name, sortNo。8 个模块，产品必须存在（模块必挂产品）。 */
    private static final String[][] MODULES = {
            {"PRD-TRADE", "MOD-TRADE-ORDER", "下单", "1"},
            {"PRD-TRADE", "MOD-TRADE-SETTLE", "结算", "2"},
            {"PRD-TRADE", "MOD-TRADE-RECON", "对账", "3"},
            {"PRD-STOCK", "MOD-STOCK-IN", "入库", "1"},
            {"PRD-STOCK", "MOD-STOCK-OUT", "出库", "2"},
            {"PRD-STOCK", "MOD-STOCK-COUNT", "盘点", "3"},
            {"PRD-PORTAL", "MOD-PORTAL-LOGIN", "登录", "1"},
            {"PRD-PORTAL", "MOD-PORTAL-ORDER", "订单查询", "2"},
    };

    /** code, name, groupCode, line(SELF|VENDOR), vendorCode（空串 = 自研）, startOffset, endOffset。 */
    private static final String[][] PROJECTS = {
            {"PRJ-ORD", "订单中台", "PG-SUPPLY", "SELF", "", "-30", "60"},
            {"PRJ-INV", "库存优化", "PG-SUPPLY", "SELF", "", "-20", "45"},
            {"PRJ-VEN-A", "供应商门户", "PG-DIGITAL", "VENDOR", "VEN-A", "-10", "30"},
    };

    /** projectCode, productCode：ORD→TRADE+STOCK、INV→STOCK、VEN-A→PORTAL（4 条）。 */
    private static final String[][] PROJECT_PRODUCTS = {
            {"PRJ-ORD", "PRD-TRADE"},
            {"PRJ-ORD", "PRD-STOCK"},
            {"PRJ-INV", "PRD-STOCK"},
            {"PRJ-VEN-A", "PRD-PORTAL"},
    };

    /**
     * projectCode, username, roleInProject。
     *
     * <p>名册是「谁在项目里」的唯一事实，也是 {@code /projects/mine} 与项目级隔离的输入。
     * 三组人刻意错开：dev1 在 ORD+VEN-A、vpm1 只在 VEN-A、biz1 只在 ORD —— 契约 §8 S6-1
     * 断言的三条计数直接由这三行决定。</p>
     */
    private static final String[][] PROJECT_MEMBERS = {
            {"PRJ-ORD", "po1", "PO"}, {"PRJ-ORD", "pm", "PM"}, {"PRJ-ORD", "dev1", "DEV"},
            {"PRJ-ORD", "dev2", "DEV"}, {"PRJ-ORD", "qa1", "QA"}, {"PRJ-ORD", "biz1", "SME"},
            {"PRJ-ORD", "vendor1", "SME"},
            {"PRJ-INV", "pm", "PM"}, {"PRJ-INV", "dev2", "DEV"},
            {"PRJ-VEN-A", "vpm1", "PM"}, {"PRJ-VEN-A", "dev1", "DEV"},
            {"PRJ-VEN-A", "vendor1", "SME"},
    };

    /**
     * requirementCode, projectCode, productCode, moduleCode。
     *
     * <p>11 条归 PRJ-ORD、2 条（R-09/R-10）归 PRJ-VEN-A，合计 13 条且每条都有产品与模块
     * （契约 §7/§8 S8-1）。R-11 留在 ORD：它虽然是 VEN-A 承接的，但属于内部对账链路，
     * 归 ORD 后 vendor1 仍能在 ORD 里看到它（vendor1 是 ORD 成员），厂商可见数保持 3。</p>
     */
    private static final String[][] PLACEMENTS = {
            {"DEMO-R-01", "PRJ-ORD", "PRD-TRADE", "MOD-TRADE-ORDER"},
            {"DEMO-R-02", "PRJ-ORD", "PRD-TRADE", "MOD-TRADE-SETTLE"},
            {"DEMO-R-03", "PRJ-ORD", "PRD-TRADE", "MOD-TRADE-SETTLE"},
            {"DEMO-R-04", "PRJ-ORD", "PRD-TRADE", "MOD-TRADE-SETTLE"},
            {"DEMO-R-05", "PRJ-ORD", "PRD-STOCK", "MOD-STOCK-COUNT"},
            {"DEMO-R-06", "PRJ-ORD", "PRD-STOCK", "MOD-STOCK-COUNT"},
            {"DEMO-R-07", "PRJ-ORD", "PRD-STOCK", "MOD-STOCK-IN"},
            {"DEMO-R-08", "PRJ-ORD", "PRD-STOCK", "MOD-STOCK-IN"},
            {"DEMO-R-09", "PRJ-VEN-A", "PRD-PORTAL", "MOD-PORTAL-ORDER"},
            {"DEMO-R-10", "PRJ-VEN-A", "PRD-PORTAL", "MOD-PORTAL-ORDER"},
            {"DEMO-R-11", "PRJ-ORD", "PRD-STOCK", "MOD-STOCK-OUT"},
            {"DEMO-R-12", "PRJ-ORD", "PRD-STOCK", "MOD-STOCK-COUNT"},
            {"DEMO-R-13", "PRJ-ORD", "PRD-TRADE", "MOD-TRADE-RECON"},
    };

    public static List<Object[]> groupRows() {
        List<Object[]> rows = new ArrayList<>(GROUPS.length);
        for (String[] spec : GROUPS) {
            rows.add(new Object[]{spec[0], spec[1], spec[2]});
        }
        return rows;
    }

    public static List<Object[]> productRows() {
        List<Object[]> rows = new ArrayList<>(PRODUCTS.length);
        for (String[] spec : PRODUCTS) {
            rows.add(new Object[]{spec[0], spec[1], spec[2]});
        }
        return rows;
    }

    public static List<Object[]> moduleRows() {
        List<Object[]> rows = new ArrayList<>(MODULES.length);
        for (String[] spec : MODULES) {
            rows.add(new Object[]{spec[0], spec[1], spec[2], Integer.valueOf(spec[3])});
        }
        return rows;
    }

    public static List<Object[]> projectRows() {
        List<Object[]> rows = new ArrayList<>(PROJECTS.length);
        for (String[] spec : PROJECTS) {
            rows.add(new Object[]{spec[0], spec[1], spec[2], spec[3], spec[4],
                    Integer.valueOf(spec[5]), Integer.valueOf(spec[6])});
        }
        return rows;
    }

    public static List<Object[]> projectProductRows() {
        List<Object[]> rows = new ArrayList<>(PROJECT_PRODUCTS.length);
        for (String[] spec : PROJECT_PRODUCTS) {
            rows.add(new Object[]{spec[0], spec[1]});
        }
        return rows;
    }

    public static List<Object[]> projectMemberRows() {
        List<Object[]> rows = new ArrayList<>(PROJECT_MEMBERS.length);
        for (String[] spec : PROJECT_MEMBERS) {
            rows.add(new Object[]{spec[0], spec[1], spec[2]});
        }
        return rows;
    }

    /** 需求 → {requirementCode, projectCode, productCode, moduleCode}；未登记的需求返回全空。 */
    private static String[] placement(String requirementCode) {
        for (String[] spec : PLACEMENTS) {
            if (spec[0].equals(requirementCode)) {
                return spec;
            }
        }
        return new String[]{requirementCode, "", "", ""};
    }

    private static Long refOrNull(Map<String, Long> refs, String prefix, String code) {
        return code == null || code.isEmpty() ? null : refs.get(prefix + code);
    }

    /** 跟单夹具：需求 code, 账号, 备注（空串 = 不写备注）。 */
    private static final String[][] FOLLOWS = {
            {"DEMO-R-02", "biz1", "门店盘点也要在手机上批，拜托优先"},
            {"DEMO-R-02", "biz2", ""},
            {"DEMO-R-02", "suite1", "二级企业的审批人经常不在工位"},
            {"DEMO-R-02", "po1", ""},
            {"DEMO-R-02", "vendor1", ""},
            {"DEMO-R-02", "vpm1", ""},
    };

    /**
     * 跟单行：[tenantId, requirementId, userId, orgId, note]。
     *
     * <p>requirementId 由 {@link DemoResetService} 插入需求时收集的 code→id 表提供；orgId 取账号的
     * 组织（全部演示账号都在供应链部），这样 {@code followers.orgs} 能在演示里分组。</p>
     */
    public static List<Object[]> followRows(long tenantId, Map<String, Long> requirementIds,
                                            Map<String, Long> refs) {
        List<Object[]> rows = new ArrayList<>(FOLLOWS.length);
        for (String[] spec : FOLLOWS) {
            Long requirementId = requirementIds.get(spec[0]);
            Long userId = ref(refs, "user:" + spec[1]);
            if (requirementId == null || userId == null) {
                throw new IllegalStateException("跟单夹具引用了不存在的需求/账号："
                        + spec[0] + "/" + spec[1]);
            }
            rows.add(new Object[]{tenantId, requirementId, userId, ref(refs, "supplyOrg"),
                    spec[2].isEmpty() ? null : spec[2]});
        }
        return rows;
    }

    // ---------------------------------------------------------------- 用例 / 缺陷 / 任务 / 通知

    /** code, requirementCode, title, type, priority。 */
    private static final String[][] CASES = {
            {"DEMO-C-01", "DEMO-R-03", "订单审批接口-通过", "API", "P1"},
            {"DEMO-C-02", "DEMO-R-03", "订单审批接口-驳回", "API", "P1"},
            {"DEMO-C-03", "DEMO-R-04", "审批页面-待办渲染", "UI", "P2"},
            {"DEMO-C-04", "DEMO-R-04", "审批页面-移动端适配", "UI", "P2"},
            {"DEMO-C-05", "DEMO-R-06", "库存预警-阈值触发", "FUNC", "P2"},
            {"DEMO-C-06", "DEMO-R-06", "库存预警-重复告警抑制", "FUNC", "P2"},
            {"DEMO-C-07", "DEMO-R-08", "签收回执-生成 PDF", "FUNC", "P3"},
            {"DEMO-C-08", "DEMO-R-08", "签收回执-补签", "FUNC", "P3"},
            {"DEMO-C-09", "DEMO-R-10", "对账单导出-字段完整", "API", "P2"},
            {"DEMO-C-10", "DEMO-R-10", "对账单导出-大数据量分页", "API", "P2"},
            {"DEMO-C-11", "DEMO-R-11", "对账提醒-供应商可见性", "FUNC", "P3"},
            {"DEMO-C-12", "DEMO-R-12", "主数据清洗-幂等重跑", "FUNC", "P3"},
    };

    public static List<Object[]> caseRows(Map<String, Long> refs) {
        List<Object[]> rows = new ArrayList<>(CASES.length);
        for (String[] spec : CASES) {
            rows.add(new Object[]{
                    spec[0], spec[1], spec[2], spec[3], spec[4],
                    ref(refs, "domain:ORD"), ref(refs, "module")});
        }
        return rows;
    }

    /**
     * r55 遗留缺陷：挂在 {@link #RELEASE2_CODE}（已发布）上的 3 条 IN_PROGRESS 缺陷。
     *
     * <p>与 {@link #DEFECTS} 分开两张表，是因为它们绑定的版本不同：上面 3 条是「当前版本里正在
     * 处理的问题」，这 3 条是「上一版带走的问题」。合成一张再按行判断版本会让插入循环里多一个
     * 三元表达式，而版本归属是这两个集合唯一且本质的差别。</p>
     *
     * <p>三条各代表一种处置状态：04 = 已登记且逾期（WAIVE）、05 = 已登记顺延（DEFER）、
     * 06 = <b>未登记</b>（summary 的 {@code pending} 必须是 1，靠它）。</p>
     */
    private static final String[][] LEGACY_DEFECTS = {
            {"DEMO-D-04", "DEMO-R-03", "导出对账结果偶发超时", "P2", "P2", "IN_PROGRESS", "ORD", "dev1"},
            {"DEMO-D-05", "DEMO-R-04", "预警订阅重复推送", "P2", "P2", "IN_PROGRESS", "ORD", "dev2"},
            {"DEMO-D-06", "DEMO-R-13", "帮助文档截图过期", "P3", "P3", "IN_PROGRESS", "ORD", "po1"},
    };

    /**
     * r55 演示处置（2 条，绑在遗留缺陷上）：defectCode, measure, reason, closingCondition,
     * dueDateOffsetDays, targetReleaseCode。
     *
     * <p>{@code dueDateOffsetDays} 用「相对今天」而不是固定日期：逾期样本必须是「今天已经逾期」
     * 才有意义，写死 2026-11-30 会让演示在 12 月之后反而变成「没逾期」。</p>
     */
    private static final Object[][] DISPOSITIONS = {
            {"DEMO-D-04", "WAIVE", "对账导出超时只在百万行极端数据下出现，已评估不影响结算正确性",
                    "下一版接入异步导出后由 QA 用同一份百万行数据回归，通过即视为关闭", -1, ""},
            {"DEMO-D-05", "DEFER_TO_RELEASE", "重复推送根因在消息网关幂等，改造成本高，随本版一起交付",
                    "DEMO-REL-1 发布验收时由 QA 验证同一预警只收到一条通知", 7, "DEMO-REL-1"},
    };

    /** code, requirementCode, title, severity, priority, status, domain, handler。 */
    private static final String[][] DEFECTS = {
            {"DEMO-D-01", "DEMO-R-03", "审批通过后状态未流转", "P1", "P1", "IN_PROGRESS", "ORD", "dev1"},
            {"DEMO-D-02", "DEMO-R-10", "对账单金额精度丢失", "P2", "P2", "NEW", "ORD", ""},
            {"DEMO-D-03", "DEMO-R-06", "预警阈值边界漏判", "P2", "P2", "CLOSED", "INV", "dev2"},
    };

    public static List<Object[]> defectRows(Map<String, Long> refs) {
        LocalDate today = LocalDate.now();
        List<Object[]> rows = new ArrayList<>(DEFECTS.length);
        for (String[] spec : DEFECTS) {
            rows.add(new Object[]{
                    spec[0], spec[1], spec[2], spec[3], spec[4], spec[5],
                    ref(refs, "domain:" + spec[6]),
                    spec[7].isEmpty() ? null : ref(refs, "user:" + spec[7]),
                    expectedFixDate(spec[0], today)});
        }
        return rows;
    }

    /** 遗留缺陷行（结构同 {@link #defectRows}，由重置服务挂到 {@link #RELEASE2_CODE} 上）。 */
    public static List<Object[]> legacyDefectRows(Map<String, Long> refs) {
        LocalDate today = LocalDate.now();
        List<Object[]> rows = new ArrayList<>(LEGACY_DEFECTS.length);
        for (String[] spec : LEGACY_DEFECTS) {
            rows.add(new Object[]{
                    spec[0], spec[1], spec[2], spec[3], spec[4], spec[5],
                    ref(refs, "domain:" + spec[6]),
                    spec[7].isEmpty() ? null : ref(refs, "user:" + spec[7]),
                    expectedFixDate(spec[0], today)});
        }
        return rows;
    }

    /**
     * 演示处置行：defectCode, measure, reason, closingCondition, dueDate, targetReleaseId
     * （{@code dueDate} 已按「今天 ± offset」算成 {@link java.time.LocalDate}；{@code targetReleaseId}
     * 由调用方解析成 id，空串表示没有目标版本）。
     */
    public static List<Object[]> dispositionRows(java.time.LocalDate today,
                                                 Map<String, Long> releaseIds) {
        List<Object[]> rows = new ArrayList<>(DISPOSITIONS.length);
        for (Object[] spec : DISPOSITIONS) {
            String targetCode = (String) spec[5];
            rows.add(new Object[]{
                    spec[0], spec[1], spec[2], spec[3],
                    today.plusDays(((Number) spec[4]).longValue()),
                    targetCode.isEmpty() ? null : releaseIds.get(targetCode)});
        }
        return rows;
    }

    /**
     * requirementCode, title, assignee, estimateHours, start, due, status, doneAt（null = 未完成）。
     *
     * <p>日期固定到契约 §7 的迭代 1 窗口内，{@code doneAt} 是燃尽图的「完成时刻」：DONE 任务若让
     * {@code updated_at} 取插入时刻，燃尽曲线会在重置当天垂直掉到底，逐日断言就失去意义。两条
     * 单日任务（dev1 9.5h @12-03、dev2 10h @12-04）刻意放在别人都在空档的日子，资源日历因此
     * 恰好只有这两条 &gt;8h 冲突，而不是一片红。</p>
     */
    private static final String[][] TASKS = {
            {"DEMO-R-01", "订单协同拆分与排期", "pm", "8", "2026-11-20", "2026-11-24", "DONE", "2026-11-24T18:00:00"},
            {"DEMO-R-02", "审批流程节点配置", "po1", "6", "2026-11-30", "2026-12-06", "DOING", null},
            {"DEMO-R-03", "审批接口联调", "dev1", "16", "2026-11-25", "2026-12-02", "DOING", null},
            {"DEMO-R-04", "审批页面自测", "dev2", "12", "2026-11-25", "2026-11-27", "DONE", "2026-11-27T18:00:00"},
            {"DEMO-R-05", "预警规则建模", "po1", "8", "2026-12-02", "2026-12-08", "TODO", null},
            {"DEMO-R-06", "定时任务调度接入", "dev1", "16", "2026-11-28", "2026-12-01", "DONE", "2026-12-01T18:00:00"},
            // 资源冲突 1：dev1 当天 9.5h（> 8h 容量）
            {"DEMO-R-03", "审批接口联调（集中攻坚）", "dev1", "9.5", "2026-12-03", "2026-12-03", "TODO", null},
            // 资源冲突 2：dev2 当天 10h
            {"DEMO-R-02", "审批流程节点配置（联调支持）", "dev2", "10", "2026-12-04", "2026-12-04", "TODO", null},
    };

    public static List<Object[]> taskRows(Map<String, Long> refs) {
        List<Object[]> rows = new ArrayList<>(TASKS.length);
        for (String[] spec : TASKS) {
            rows.add(new Object[]{
                    spec[0], spec[1], ref(refs, "user:" + spec[2]),
                    new BigDecimal(spec[3]),
                    java.time.LocalDate.parse(spec[4]),
                    java.time.LocalDate.parse(spec[5]),
                    spec[6],
                    spec[7] == null ? null : java.time.LocalDateTime.parse(spec[7])});
        }
        return rows;
    }

    /** username, type, title, content, bizType。 */
    private static final String[][] NOTIFICATIONS = {
            {"pm", "SYSTEM", "演示数据已重建", "需求 12 条 / 版本 1 个 / 用例 12 条，可用于演示。", "DEMO"},
            {"po1", "REQUIREMENT", "本企业 8 条需求已就绪", "需求池只显示本企业提报的 8 条，厂商承接的 4 条不可见。", "REQUIREMENT"},
            {"qa1", "TEST_PLAN", "演示回归计划待执行", "计划已挂 10 条用例，可演示轮次与准出。", "TEST_PLAN"},
            {"dev1", "DEFECT", "2 个缺陷待处理", "DEMO-D-01 处理中、DEMO-D-02 待认领。", "DEFECT"},
    };

    public static List<Object[]> notificationRows(Map<String, Long> refs) {
        List<Object[]> rows = new ArrayList<>(NOTIFICATIONS.length);
        for (String[] spec : NOTIFICATIONS) {
            rows.add(new Object[]{ref(refs, "user:" + spec[0]), spec[1], spec[2], spec[3], spec[4]});
        }
        return rows;
    }

    // ---------------------------------------------------------------- 自动化演示规则（r39）

    /**
     * 两条演示规则的名字（{@code uk_rule_name} 的一半）。演示脚本、DEMO-BY-ROLE 与库内断言
     * 引用同一份，避免出现「文档写 A、库里是 B」的第二套真值。
     */
    public static final String AUTOMATION_RULE_P0_P1 = "P0/P1 新建通知域负责人";
    public static final String AUTOMATION_RULE_BIG_TAG = "大需求自动打标";
    public static final String AUTOMATION_TAG_BIG = "大需求";

    /**
     * 重置期间产生的历史事件不参与规则求值（TECHNICAL §11.1 第 2 步）。
     *
     * <p>顺序是语义的一部分：Tx2/Tx3 走审批引擎会发审计，于是留下 PENDING 事件。规则一旦先落库，
     * worker 会把 Tx3 的 {@code deliver} 事件按 R2 重新求值并打上「大需求」标签——
     * {@code requirement_tag} 就不再是 0 行，demo-reset 的干净基线断言当场红。先收口事件、再种规则，
     * 两步都在 Tx4 内提交，worker 之后就只会看到「重置之后」的新事件。</p>
     */
    public static final String AUTOMATION_EVENT_DRAIN =
            "UPDATE automation_event SET status = 'DONE', processed_at = NOW(3)"
                    + " WHERE tenant_id = ? AND status = 'PENDING'";

    /**
     * 收口之后再整表清掉：DONE 只挡住「已经领取、正在处理」的那几条（worker 只认 PENDING），
     * 而演示重置的承诺是「重置后 automation_event 0 行」——两步缺一不可。
     * 顺序不能反：先删再收口 = 已领取的行会被处理（Tx3 的 deliver 事件会被 R2 打上「大需求」标签）；
     * 只收口不删 = 表里留下 6 条 DONE 行，demo-reset 的 0 行断言立刻红。
     */
    public static final String AUTOMATION_EVENT_PURGE =
            "DELETE FROM automation_event WHERE tenant_id = ?";

    public static final String AUTOMATION_RULE_INSERT =
            "INSERT INTO automation_rule (tenant_id, name, enabled, trigger_type, condition_json,"
                    + " actions_json, scope_type, scope_id, priority, version, created_by, updated_by)"
                    + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)";

    /**
     * 两条演示规则的行（TECHNICAL §11.1）。规则 JSON 直接写成字符串：它们同时是
     * {@code AutomationSpecs} 封闭 schema 的活样例，写错会在重置的第一个事件上以 400 暴露。
     */
    public static List<Object[]> automationRuleRows(long tenantId, long domainId, long adminUserId) {
        return List.of(
                new Object[]{tenantId, AUTOMATION_RULE_P0_P1, Boolean.TRUE, "REQUIREMENT_CREATED",
                        "{\"priorityIn\":[\"P0\",\"P1\"]}",
                        "[{\"type\":\"NOTIFY\",\"recipients\":[{\"kind\":\"DOMAIN_OWNER\"}]}]",
                        "DOMAIN", domainId, Integer.valueOf(100), Integer.valueOf(1),
                        adminUserId, adminUserId},
                new Object[]{tenantId, AUTOMATION_RULE_BIG_TAG, Boolean.TRUE, "FIELD_CHANGE",
                        "{\"estimateDays\":{\"op\":\"gte\",\"value\":10},\"fields\":[\"estimate_days\"]}",
                        "[{\"type\":\"ADD_TAG\",\"tag\":\"" + AUTOMATION_TAG_BIG + "\"}]",
                        "DOMAIN", domainId, Integer.valueOf(110), Integer.valueOf(1),
                        adminUserId, adminUserId});
    }

    private static Long ref(Map<String, Long> refs, String key) {
        Long value = refs.get(key);
        if (value == null) {
            throw new IllegalStateException("演示数据集缺少引用：" + key + "（先执行 platform-seed）");
        }
        return value;
    }
}
