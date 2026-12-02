package com.example.req.retrospective;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * 复盘单的枚举与规则（DESIGN-RETROSPECTIVE §3 / §5 R1–R6）。
 *
 * <p>全部规则都是**纯函数**，不碰数据库：服务层负责取行、判可见性，规则层只回答「这个组合合不
 * 合法」。这样单测可以不起 Spring、不 mock SysDb，直接对着 R1–R6 的边界断言，qa-retro 的
 * 脚本也能引用同一份常量。</p>
 */
public final class RetroRules {

    public static final String TYPE_PHASE = "PHASE";
    public static final String TYPE_INCIDENT = "INCIDENT";

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_IN_PROGRESS = "IN_PROGRESS";
    public static final String STATUS_REVIEWING = "REVIEWING";
    public static final String STATUS_CLOSED = "CLOSED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    public static final String ACTION_OPEN = "OPEN";
    public static final String ACTION_DOING = "DOING";
    public static final String ACTION_DONE = "DONE";
    public static final String ACTION_VERIFIED = "VERIFIED";
    public static final String ACTION_CANCELLED = "CANCELLED";

    public static final String TRIGGER_BIG_RELEASE = "BIG_RELEASE";
    public static final String TRIGGER_ROLLBACK = "ROLLBACK";
    public static final String TRIGGER_P0_DEFECT = "P0_DEFECT";
    public static final String TRIGGER_P1_DEFECT = "P1_DEFECT";
    public static final String TRIGGER_MANUAL = "MANUAL";

    /** PHASE 的触发原因：大版本发布 / 手工发起。 */
    public static final List<String> PHASE_TRIGGERS =
            List.of(TRIGGER_BIG_RELEASE, TRIGGER_MANUAL);
    /** INCIDENT 的触发原因：回滚 / P0 / P1 / 手工发起。 */
    public static final List<String> INCIDENT_TRIGGERS =
            List.of(TRIGGER_ROLLBACK, TRIGGER_P0_DEFECT, TRIGGER_P1_DEFECT, TRIGGER_MANUAL);

    /** 事故复盘里「必须有关联缺陷/回滚证据」的触发原因（MANUAL 不需要）。 */
    public static final Set<String> INCIDENT_EVIDENCE_TRIGGERS =
            Set.of(TRIGGER_ROLLBACK, TRIGGER_P0_DEFECT, TRIGGER_P1_DEFECT);

    /** R6：这些触发原因下提交评审前必须有故障报告附件。 */
    public static final Set<String> INCIDENT_REPORT_TRIGGERS = INCIDENT_EVIDENCE_TRIGGERS;

    private static final List<String> TYPES = List.of(TYPE_PHASE, TYPE_INCIDENT);
    private static final List<String> STATUSES = List.of(STATUS_DRAFT, STATUS_IN_PROGRESS,
            STATUS_REVIEWING, STATUS_CLOSED, STATUS_CANCELLED);
    private static final List<String> ACTION_STATUSES = List.of(ACTION_OPEN, ACTION_DOING,
            ACTION_DONE, ACTION_VERIFIED, ACTION_CANCELLED);

    /** R2：关联需求上限。 */
    public static final int MAX_REQUIREMENTS = 50;
    /** R5：到期前多少天提醒。 */
    public static final int DUE_SOON_DAYS = 3;
    /** R4：措施收口后才能 close 的状态集合。 */
    public static final Set<String> TERMINAL_ACTION_STATUSES =
            Set.of(ACTION_DONE, ACTION_VERIFIED, ACTION_CANCELLED);

    /**
     * 逾期口径（Lead m00451 §6，唯一真相）：{@code due_date < 今天 且 status NOT IN (DONE, VERIFIED,
     * CANCELLED)}。列表 {@code overdue=true}、{@code actionStats.overdue}、到期提醒与升级三处
     * 必须都引用这一个 SQL 片段，避免「列表算逾期、KPI 不算」这类双口径。
     */
    public static final String SQL_NOT_OVERDUE_STATUSES = "('DONE', 'VERIFIED', 'CANCELLED')";

    /** 逾期判定（Java 侧，与 {@link #SQL_NOT_OVERDUE_STATUSES} 同义）。 */
    public static boolean isOverdue(String status, LocalDate dueDate, LocalDate today) {
        return dueDate != null && today != null && dueDate.isBefore(today)
                && !TERMINAL_ACTION_STATUSES.contains(status);
    }



    private RetroRules() {
    }

    public static List<String> types() {
        return TYPES;
    }

    public static List<String> statuses() {
        return STATUSES;
    }

    public static List<String> actionStatuses() {
        return ACTION_STATUSES;
    }

    public static boolean isType(String type) {
        return type != null && TYPES.contains(type);
    }

    public static boolean isActionStatus(String status) {
        return status != null && ACTION_STATUSES.contains(status);
    }

    public static boolean isTerminalAction(String status) {
        return TERMINAL_ACTION_STATUSES.contains(status);
    }

    public static boolean isClosed(String status) {
        return STATUS_CLOSED.equals(status) || STATUS_CANCELLED.equals(status);
    }

    /** R1：某类型的合法 triggerReason 列表（未知类型返回空表，由服务层先拒类型）。 */
    public static List<String> triggersOf(String type) {
        if (TYPE_PHASE.equals(type)) {
            return PHASE_TRIGGERS;
        }
        if (TYPE_INCIDENT.equals(type)) {
            return INCIDENT_TRIGGERS;
        }
        return List.of();
    }

    /** R1：type 与 triggerReason 的组合是否合法。 */
    public static boolean triggerAllowed(String type, String trigger) {
        return trigger != null && triggersOf(type).contains(trigger);
    }

    /** R1：事故复盘是否需要「P0/P1 缺陷或近期回滚」的证据。 */
    public static boolean needsIncidentEvidence(String type, String trigger) {
        return TYPE_INCIDENT.equals(type) && INCIDENT_EVIDENCE_TRIGGERS.contains(trigger);
    }

    /** R6：提交评审前是否必须有故障报告附件。 */
    public static boolean needsIncidentReport(String type, String trigger) {
        return TYPE_INCIDENT.equals(type) && INCIDENT_REPORT_TRIGGERS.contains(trigger);
    }

    /** PHASE 必须挂版本；INCIDENT 版本可选。 */
    public static boolean requiresRelease(String type) {
        return TYPE_PHASE.equals(type);
    }

    public static boolean requiresIncidentScope(String type) {
        return TYPE_INCIDENT.equals(type);
    }

    /**
     * R3 状态机：返回从 {@code status} 出发允许的 transition action 列表。
     *
     * <pre>
     *   DRAFT       --start--> IN_PROGRESS       --submit_review--> REVIEWING --close--> CLOSED
     *   DRAFT/IN_PROGRESS --cancel--> CANCELLED
     * </pre>
     */
    public static List<String> transitionsFrom(String status) {
        if (STATUS_DRAFT.equals(status)) {
            return List.of("start", "cancel");
        }
        if (STATUS_IN_PROGRESS.equals(status)) {
            return List.of("submit_review", "cancel");
        }
        if (STATUS_REVIEWING.equals(status)) {
            return List.of("close");
        }
        return List.of();
    }

    /** R3：单条迁移是否合法。 */
    public static boolean transitionAllowed(String status, String action) {
        return action != null && transitionsFrom(status).contains(action);
    }

    /** R3：迁移后的状态；非法迁移返回 {@code null}（调用方先判 {@link #transitionAllowed}）。 */
    public static String nextStatus(String status, String action) {
        if (!transitionAllowed(status, action)) {
            return null;
        }
        return switch (action) {
            case "start" -> STATUS_IN_PROGRESS;
            case "submit_review" -> STATUS_REVIEWING;
            case "close" -> STATUS_CLOSED;
            case "cancel" -> STATUS_CANCELLED;
            default -> null;
        };
    }

    /**
     * R4：措施的截止日不得早于「今天」；更新时不得早于措施自身的创建日。
     *
     * @param dueDate  待写入的截止日
     * @param earliest 允许的最早日期（创建=今天；更新=措施创建日）
     */
    public static boolean dueDateAllowed(LocalDate dueDate, LocalDate earliest) {
        return dueDate != null && !dueDate.isBefore(earliest);
    }

    /** R5：到期提醒窗口。 */
    public static LocalDate dueSoonThreshold(LocalDate today) {
        return today.plusDays(DUE_SOON_DAYS);
    }

    /** 措施的「打开中」口径：OPEN + DOING（actionStats.open）。 */
    public static boolean isOpen(String actionStatus) {
        return ACTION_OPEN.equals(actionStatus) || ACTION_DOING.equals(actionStatus);
    }

    /** 代码里出现的状态是否已登记（演示数据与迁移自检用）。 */
    public static boolean isStatus(String status) {
        return status != null && STATUSES.contains(status);
    }
}
