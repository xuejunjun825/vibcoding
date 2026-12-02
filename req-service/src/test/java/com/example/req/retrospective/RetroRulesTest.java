package com.example.req.retrospective;

import java.time.LocalDate;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R1–R6 的纯规则层：不发 Spring、不碰数据库，直接对着契约边界断言。
 *
 * <p>与 r49 {@code CustomFieldRulesTest} 同一分工——服务层测试验「读取顺序与错误码」，
 * 这里验「组合本身合不合法」，qa-retro 的脚本引用的是同一份常量。</p>
 */
class RetroRulesTest {

    @Test
    @DisplayName("R1 PHASE 只接受 BIG_RELEASE / MANUAL")
    void phaseTriggersAreBigReleaseAndManual() {
        assertThat(RetroRules.triggersOf(RetroRules.TYPE_PHASE))
                .containsExactly(RetroRules.TRIGGER_BIG_RELEASE, RetroRules.TRIGGER_MANUAL);
        assertThat(RetroRules.triggerAllowed(RetroRules.TYPE_PHASE, RetroRules.TRIGGER_ROLLBACK))
                .isFalse();
    }

    @Test
    @DisplayName("R1 INCIDENT 接受 ROLLBACK / P0 / P1 / MANUAL，但拒绝 BIG_RELEASE")
    void incidentTriggers() {
        assertThat(RetroRules.triggersOf(RetroRules.TYPE_INCIDENT)).containsExactly(
                RetroRules.TRIGGER_ROLLBACK, RetroRules.TRIGGER_P0_DEFECT,
                RetroRules.TRIGGER_P1_DEFECT, RetroRules.TRIGGER_MANUAL);
        assertThat(RetroRules.triggerAllowed(RetroRules.TYPE_INCIDENT,
                RetroRules.TRIGGER_BIG_RELEASE)).isFalse();
    }

    @Test
    @DisplayName("R1 PHASE 必须挂版本，INCIDENT 不要求")
    void releaseRequirement() {
        assertThat(RetroRules.requiresRelease(RetroRules.TYPE_PHASE)).isTrue();
        assertThat(RetroRules.requiresRelease(RetroRules.TYPE_INCIDENT)).isFalse();
    }

    @Test
    @DisplayName("R1 INCIDENT 必须写影响范围")
    void incidentScopeRequirement() {
        assertThat(RetroRules.requiresIncidentScope(RetroRules.TYPE_INCIDENT)).isTrue();
        assertThat(RetroRules.requiresIncidentScope(RetroRules.TYPE_PHASE)).isFalse();
    }

    @Test
    @DisplayName("R1 只有 P0/P1/回滚才要证据，MANUAL 不要")
    void incidentEvidenceTriggers() {
        assertThat(RetroRules.needsIncidentEvidence(RetroRules.TYPE_INCIDENT,
                RetroRules.TRIGGER_MANUAL)).isFalse();
        assertThat(RetroRules.needsIncidentEvidence(RetroRules.TYPE_INCIDENT,
                RetroRules.TRIGGER_P1_DEFECT)).isTrue();
        assertThat(RetroRules.needsIncidentEvidence(RetroRules.TYPE_PHASE,
                RetroRules.TRIGGER_MANUAL)).isFalse();
    }

    @Test
    @DisplayName("R6 证据集合与「必须有故障报告附件」集合一致")
    void incidentReportTriggersMatchEvidence() {
        assertThat(RetroRules.INCIDENT_REPORT_TRIGGERS)
                .isEqualTo(RetroRules.INCIDENT_EVIDENCE_TRIGGERS);
        assertThat(RetroRules.needsIncidentReport(RetroRules.TYPE_INCIDENT,
                RetroRules.TRIGGER_ROLLBACK)).isTrue();
        assertThat(RetroRules.needsIncidentReport(RetroRules.TYPE_INCIDENT,
                RetroRules.TRIGGER_MANUAL)).isFalse();
    }

    @Test
    @DisplayName("R3 状态机的每个状态只有一条主链 + 取消旁路")
    void transitions() {
        assertThat(RetroRules.transitionsFrom(RetroRules.STATUS_DRAFT))
                .containsExactly("start", "cancel");
        assertThat(RetroRules.transitionsFrom(RetroRules.STATUS_IN_PROGRESS))
                .containsExactly("submit_review", "cancel");
        assertThat(RetroRules.transitionsFrom(RetroRules.STATUS_REVIEWING))
                .containsExactly("close");
        assertThat(RetroRules.transitionsFrom(RetroRules.STATUS_CLOSED)).isEmpty();
        assertThat(RetroRules.transitionsFrom(RetroRules.STATUS_CANCELLED)).isEmpty();
    }

    @Test
    @DisplayName("R3 nextStatus 覆盖四条边，非法边返回 null")
    void nextStatus() {
        assertThat(RetroRules.nextStatus(RetroRules.STATUS_DRAFT, "start"))
                .isEqualTo(RetroRules.STATUS_IN_PROGRESS);
        assertThat(RetroRules.nextStatus(RetroRules.STATUS_IN_PROGRESS, "submit_review"))
                .isEqualTo(RetroRules.STATUS_REVIEWING);
        assertThat(RetroRules.nextStatus(RetroRules.STATUS_REVIEWING, "close"))
                .isEqualTo(RetroRules.STATUS_CLOSED);
        assertThat(RetroRules.nextStatus(RetroRules.STATUS_IN_PROGRESS, "cancel"))
                .isEqualTo(RetroRules.STATUS_CANCELLED);
        assertThat(RetroRules.nextStatus(RetroRules.STATUS_CLOSED, "start")).isNull();
    }

    @Test
    @DisplayName("R4 到期提醒窗口 = 今天 + 3 天")
    void dueSoonWindow() {
        LocalDate today = LocalDate.of(2026, 12, 2);
        assertThat(RetroRules.dueSoonThreshold(today)).isEqualTo(LocalDate.of(2026, 12, 5));
    }

    @Test
    @DisplayName("R4 截止日不得早于最早允许日")
    void dueDateAllowed() {
        LocalDate today = LocalDate.of(2026, 12, 2);
        assertThat(RetroRules.dueDateAllowed(today, today)).isTrue();
        assertThat(RetroRules.dueDateAllowed(today.minusDays(1), today)).isFalse();
        assertThat(RetroRules.dueDateAllowed(null, today)).isFalse();
    }

    @Test
    @DisplayName("逾期口径：过期且未收口（DONE/VERIFIED/CANCELLED 不算）")
    void overdueOnlyForNonTerminal() {
        LocalDate today = LocalDate.of(2026, 12, 2);
        LocalDate yesterday = today.minusDays(1);
        assertThat(RetroRules.isOverdue(RetroRules.ACTION_OPEN, yesterday, today)).isTrue();
        assertThat(RetroRules.isOverdue(RetroRules.ACTION_DOING, yesterday, today)).isTrue();
        assertThat(RetroRules.isOverdue(RetroRules.ACTION_DONE, yesterday, today)).isFalse();
        assertThat(RetroRules.isOverdue(RetroRules.ACTION_VERIFIED, yesterday, today)).isFalse();
        assertThat(RetroRules.isOverdue(RetroRules.ACTION_CANCELLED, yesterday, today)).isFalse();
        assertThat(RetroRules.isOverdue(RetroRules.ACTION_OPEN, today, today)).isFalse();
    }

    @Test
    @DisplayName("R2 关联需求上限 50，收口状态集合固定")
    void limits() {
        assertThat(RetroRules.MAX_REQUIREMENTS).isEqualTo(50);
        assertThat(RetroRules.TERMINAL_ACTION_STATUSES).isEqualTo(
                Set.of(RetroRules.ACTION_DONE, RetroRules.ACTION_VERIFIED,
                        RetroRules.ACTION_CANCELLED));
    }

    @Test
    @DisplayName("枚举白名单拒绝未知值（避免大小写/拼写穿透）")
    void enumsRejectUnknown() {
        assertThat(RetroRules.isType("phase")).isFalse();
        assertThat(RetroRules.isActionStatus("done ")).isFalse();
        assertThat(RetroRules.statuses()).containsExactly("DRAFT", "IN_PROGRESS", "REVIEWING",
                "CLOSED", "CANCELLED");
        assertThat(RetroRules.actionStatuses()).hasSize(5);
    }
}
