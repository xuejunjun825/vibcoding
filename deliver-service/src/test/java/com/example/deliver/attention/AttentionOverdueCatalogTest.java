package com.example.deliver.attention;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 逾期判定口径的单测（DESIGN-ATTENTION-CENTER §4 / §8 S2）。
 *
 * <p>这些用例全部是<b>纯函数</b>：不连库、不起 Spring。判定口径集中在一个类里，所以「今天不算、
 * 昨天算、终态不算」可以用同一组 {@link LocalDate} 断言五次（五类对象各一次），而不是在五个地方
 * 各写一份 SQL 再靠集成测试去撞。SQL 只是同一份字段的渲染结果，它的形状单独在最后几条断言。</p>
 */
class AttentionOverdueCatalogTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 2);
    private static final LocalDate YESTERDAY = TODAY.minusDays(1);

    private static final AttentionOverdueCatalog.Type REQUIREMENT =
            AttentionOverdueCatalog.Type.REQUIREMENT;
    private static final AttentionOverdueCatalog.Type SPRINT = AttentionOverdueCatalog.Type.SPRINT;
    private static final AttentionOverdueCatalog.Type DEFECT = AttentionOverdueCatalog.Type.DEFECT;
    private static final AttentionOverdueCatalog.Type DEPLOY_ORDER =
            AttentionOverdueCatalog.Type.DEPLOY_ORDER;
    private static final AttentionOverdueCatalog.Type RETRO_ACTION =
            AttentionOverdueCatalog.Type.RETRO_ACTION;

    // ------------------------------------------------------------------ 边界

    @Test
    @DisplayName("今天到期不算逾期（边界是严格小于，不是小于等于）")
    void todayIsNotOverdue() {
        for (AttentionOverdueCatalog.Type type : AttentionOverdueCatalog.Type.values()) {
            assertThat(type.isOverdue(TODAY, "IN_DEV", TODAY))
                    .as("%s due today", type.code()).isFalse();
            assertThat(type.overdueDays(TODAY, TODAY)).as("%s days", type.code()).isZero();
        }
    }

    @Test
    @DisplayName("昨天到期算逾期 1 天")
    void yesterdayIsOverdueByOneDay() {
        for (AttentionOverdueCatalog.Type type : AttentionOverdueCatalog.Type.values()) {
            assertThat(type.isOverdue(YESTERDAY, "IN_DEV", TODAY))
                    .as("%s due yesterday", type.code()).isTrue();
            assertThat(type.overdueDays(YESTERDAY, TODAY)).as("%s days", type.code()).isEqualTo(1L);
        }
        assertThat(AttentionOverdueCatalog.overdueDays(TODAY.minusDays(10), TODAY)).isEqualTo(10L);
    }

    @Test
    @DisplayName("没有截止日就谈不上逾期")
    void nullDueDateIsNeverOverdue() {
        assertThat(REQUIREMENT.isOverdue(null, "IN_DEV", TODAY)).isFalse();
        assertThat(AttentionOverdueCatalog.overdueDays(null, TODAY)).isZero();
        assertThat(AttentionOverdueCatalog.overdueDays(YESTERDAY, null)).isZero();
    }

    // ------------------------------------------------------------------ 终态

    @Test
    @DisplayName("需求的三个终态不算逾期，CANCELLED 仍算（契约只列了三态）")
    void requirementTerminalStatusesAreNotOverdue() {
        assertThat(REQUIREMENT.terminalStatuses())
                .containsExactlyInAnyOrder("CLOSED", "ACCEPTED_CLOSED", "DONE");
        for (String status : REQUIREMENT.terminalStatuses()) {
            assertThat(REQUIREMENT.isOverdue(YESTERDAY, status, TODAY)).as(status).isFalse();
        }
        assertThat(REQUIREMENT.isOverdue(YESTERDAY, "IN_DEV", TODAY)).isTrue();
        // 契约 §4 的需求终态只有三态；CANCELLED 不在其中，所以它<b>仍然</b>算逾期。
        // 这条断言是「故意如此」的记录，不是遗漏：见交付报告的偏离清单。
        assertThat(REQUIREMENT.isOverdue(YESTERDAY, "CANCELLED", TODAY)).isTrue();
    }

    @Test
    @DisplayName("已关闭的迭代不算逾期，进行中的算")
    void closedSprintIsNotOverdue() {
        assertThat(SPRINT.terminalStatuses()).containsExactly("CLOSED");
        assertThat(SPRINT.isOverdue(YESTERDAY, "CLOSED", TODAY)).isFalse();
        assertThat(SPRINT.isOverdue(YESTERDAY, "ACTIVE", TODAY)).isTrue();
        assertThat(SPRINT.isOverdue(YESTERDAY, "PLANNING", TODAY)).isTrue();
    }

    @Test
    @DisplayName("已关闭的缺陷不算逾期")
    void closedDefectIsNotOverdue() {
        assertThat(DEFECT.terminalStatuses()).containsExactly("CLOSED");
        assertThat(DEFECT.isOverdue(YESTERDAY, "CLOSED", TODAY)).isFalse();
        assertThat(DEFECT.isOverdue(YESTERDAY, "IN_PROGRESS", TODAY)).isTrue();
    }

    @Test
    @DisplayName("已执行 / 已失败的发布单不算逾期（契约只列这两个终态）")
    void executedDeployOrderIsNotOverdue() {
        assertThat(DEPLOY_ORDER.terminalStatuses()).containsExactlyInAnyOrder("EXECUTED", "FAILED");
        for (String status : DEPLOY_ORDER.terminalStatuses()) {
            assertThat(DEPLOY_ORDER.isOverdue(YESTERDAY, status, TODAY)).as(status).isFalse();
        }
        assertThat(DEPLOY_ORDER.isOverdue(YESTERDAY, "EXECUTING", TODAY)).isTrue();
        // 与 r56 之前的 DeployOrderStates.isTerminal（含 SUCCESS / ROLLED_BACK）不同：
        // 契约只把 EXECUTED / FAILED 当终态，这里以契约为准（偏离已记录）。
        assertThat(DEPLOY_ORDER.isOverdue(YESTERDAY, "SUCCESS", TODAY)).isTrue();
    }

    @Test
    @DisplayName("复盘措施 DONE / VERIFIED / CANCELLED 不算逾期")
    void finishedRetroActionIsNotOverdue() {
        assertThat(RETRO_ACTION.terminalStatuses())
                .containsExactlyInAnyOrder("DONE", "VERIFIED", "CANCELLED");
        for (String status : RETRO_ACTION.terminalStatuses()) {
            assertThat(RETRO_ACTION.isOverdue(YESTERDAY, status, TODAY)).as(status).isFalse();
        }
        assertThat(RETRO_ACTION.isOverdue(YESTERDAY, "OPEN", TODAY)).isTrue();
    }

    // ------------------------------------------------------------------ 类型与 severity

    @Test
    @DisplayName("type 解析大小写不敏感，未知值返回 null（由服务层转 400）")
    void typeParseIsCaseInsensitive() {
        assertThat(AttentionOverdueCatalog.Type.parse("requirement")).isEqualTo(REQUIREMENT);
        assertThat(AttentionOverdueCatalog.Type.parse("  Retro_Action ")).isEqualTo(RETRO_ACTION);
        assertThat(AttentionOverdueCatalog.Type.parse("BUG")).isNull();
        assertThat(AttentionOverdueCatalog.Type.parse("")).isNull();
        assertThat(AttentionOverdueCatalog.Type.parse(null)).isNull();
    }

    @Test
    @DisplayName("五类类型的输出顺序稳定，byType 才能按固定列渲染")
    void typeCodesHaveStableOrder() {
        assertThat(AttentionOverdueCatalog.typeCodes()).containsExactly(
                "REQUIREMENT", "SPRINT", "DEFECT", "DEPLOY_ORDER", "RETRO_ACTION");
    }

    @Test
    @DisplayName("severity 权重 P0 < P1 < P2 < P3 < NONE，未知值按 NONE")
    void severityRankPutsP0First() {
        assertThat(AttentionOverdueCatalog.severityRank("P0")).isZero();
        assertThat(AttentionOverdueCatalog.severityRank("P3")).isEqualTo(3);
        assertThat(AttentionOverdueCatalog.severityRank("NONE")).isEqualTo(4);
        assertThat(AttentionOverdueCatalog.severityRank("p1")).isEqualTo(1);
        assertThat(AttentionOverdueCatalog.severityRank(null)).isEqualTo(4);
        assertThat(AttentionOverdueCatalog.severityRank("X9")).isEqualTo(4);
        assertThat(AttentionOverdueCatalog.SEVERITIES).containsExactly("P0", "P1", "P2", "P3", "NONE");
    }

    @Test
    @DisplayName("默认排序：逾期天数降序 → severity 升序 → id 升序（同天数时稳定）")
    void orderSortsByOverdueDaysThenSeverityThenId() {
        List<AttentionViews.Item> items = new ArrayList<>(List.of(
                item(1, "P0", 3), item(2, "NONE", 10), item(3, "P1", 5),
                item(4, "P2", 5), item(5, "P1", 5)));
        items.sort(AttentionOverdueCatalog.ORDER);
        assertThat(items.stream().map(AttentionViews.Item::id))
                // 10 天最久 → 5 天的三条按 severity 再按 id → 3 天的 P0 最后（severity 不是第一排序键）
                .containsExactly(2L, 3L, 5L, 4L, 1L);
        assertThat(Comparator.comparingLong(AttentionViews.Item::overdueDays))
                .isNotEqualTo(AttentionOverdueCatalog.ORDER);
    }

    @Test
    @DisplayName("link 指向五类对象的详情页，复盘措施指向复盘单而不是措施行")
    void linksPointAtTheDetailPages() {
        assertThat(REQUIREMENT.link(7L)).isEqualTo("/requirements/7");
        assertThat(SPRINT.link(7L)).isEqualTo("/iterations/7");
        assertThat(DEFECT.link(7L)).isEqualTo("/defects/7");
        assertThat(DEPLOY_ORDER.link(7L)).isEqualTo("/deploy-orders/7");
        assertThat(RETRO_ACTION.link(7L)).isEqualTo("/retrospectives/7");
        // severity 的来源：需求取 priority、缺陷取 severity、其余没有严重级
        assertThat(REQUIREMENT.severitySource())
                .isEqualTo(AttentionOverdueCatalog.Type.SeveritySource.PRIORITY);
        assertThat(DEFECT.severitySource())
                .isEqualTo(AttentionOverdueCatalog.Type.SeveritySource.SEVERITY);
        assertThat(SPRINT.severitySource())
                .isEqualTo(AttentionOverdueCatalog.Type.SeveritySource.NONE);
    }

    // ------------------------------------------------------------------ SQL 形状

    @Test
    @DisplayName("清单是一条 UNION ALL：五类对象各一段，各带一个 scope 标记")
    void itemsSqlIsOneUnionWithOneMarkerPerTable() {
        String sql = AttentionOverdueCatalog.itemsSql(null);
        // 五段并成一条：四个 UNION ALL 连接词，包在 SELECT t.* FROM ( … ) t 里
        assertThat(sql).startsWith("SELECT t.* FROM (");
        assertThat(sql.split("UNION ALL", -1)).hasSize(5);
        for (String marker : List.of("/*scope:r*/", "/*scope:s*/", "/*scope:df*/",
                "/*scope:o*/", "/*scope:rt*/")) {
            assertThat(sql).as(marker).contains(marker);
        }
        for (String type : AttentionOverdueCatalog.typeCodes()) {
            assertThat(sql).contains("'" + type + "'");
        }
        // 截止列只有一个出处：五类的列名都在这里，服务层拿不到「换一列」的机会
        assertThat(sql).contains("r.expected_delivery_date", "s.end_date", "df.expected_fix_date",
                "rel.planned_release_date", "a.due_date");
        // 逾期天数由 DATEDIFF 当场算，不落库
        assertThat(sql).contains("DATEDIFF(:today, r.expected_delivery_date)");
    }

    @Test
    @DisplayName("X-Project-Id 只在给了项目时才收窄（只收窄，不改变可见性）")
    void projectNarrowingIsConditional() {
        assertThat(AttentionOverdueCatalog.itemsSql(null)).doesNotContain(":projectId");
        assertThat(AttentionOverdueCatalog.itemsSql(7L)).contains("AND t.project_id = :projectId");
        assertThat(AttentionOverdueCatalog.tallySql(7L)).contains("AND t.project_id = :projectId");
        assertThat(AttentionOverdueCatalog.tallySql(null)).doesNotContain(":projectId");
        // summary 与 items 用同一份 union，所以 total 只能相等；分组子句单独给出，
        // 因为筛选项必须拼在它之前（拼在后面是 only_full_group_by 语法错误，不是排序问题）
        assertThat(AttentionOverdueCatalog.tallySql(null))
                .doesNotContain("GROUP BY")
                .endsWith("WHERE 1 = 1");
        assertThat(AttentionOverdueCatalog.TALLY_GROUP_BY).isEqualTo(" GROUP BY t.type, t.severity");
    }

    @Test
    @DisplayName("参数里带着五份终态集合，SQL 不允许内联字面量")
    void unionParamsCarryEveryTerminalSet() {
        Map<String, Object> params = AttentionOverdueCatalog.unionParams(TODAY, 7L);
        assertThat(params).containsKeys("today", "terminalRequirement", "terminalSprint",
                "terminalDefect", "terminalDeployOrder", "terminalRetroAction", "projectId");
        assertThat(params.get("today")).isEqualTo(TODAY);
        assertThat(params.get("terminalDeployOrder")).isEqualTo(List.of("EXECUTED", "FAILED"));
        Map<String, Object> withoutProject = AttentionOverdueCatalog.unionParams(TODAY, null);
        assertThat(withoutProject).doesNotContainKey("projectId");
    }

    private static AttentionViews.Item item(long id, String severity, long overdueDays) {
        return new AttentionViews.Item(id, "REQUIREMENT", "DEMO-R-0" + id, "标题", "IN_DEV",
                severity, 42L, "研发-赵", 1L, "订单域", TODAY.minusDays(overdueDays),
                overdueDays, "/requirements/" + id);
    }
}
