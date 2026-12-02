package com.example.deliver.attention;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.notify.NotificationWriter;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 逾期中心与工作量视图的业务层（DESIGN-ATTENTION-CENTER §4 / §5）。
 *
 * <p>职责边界：参数校验、数据档的租户上下文、提醒扫描的角色门槛与审计都在这层；
 * 「哪一列算截止日」在 {@link AttentionOverdueCatalog}，「怎么把它查出来」在
 * {@link AttentionQuery}。三个类各自只有一个理由被改。</p>
 */
@Service
public class AttentionService {

    private static final Logger log = LoggerFactory.getLogger(AttentionService.class);

    /** 页面码（读接口的准入由 {@code PermissionRouteTable} 挂在这个页面上）。 */
    public static final String MENU = "attention.center";
    /** 通知类型：每人每天一条汇总（契约 §4 R4）。 */
    public static final String NOTIFY_TYPE = "ATTENTION_OVERDUE";
    /** 通知的 biz_type；biz_id 用接收人 userId，作为「每人每天一条」的稳定键。 */
    public static final String BIZ_TYPE = "ATTENTION";
    /** 审计动作：一次扫描一条（契约 §4 R6）。 */
    public static final String AUDIT_ACTION = "ATTENTION_REMINDER_SCAN";

    /** workload 的分组维度（契约 §4：非法 400 + detail.allowed）。 */
    public static final List<String> GROUP_BY = List.of("USER", "DOMAIN");
    /** 清单分页上限（契约 §4 R7：size 上限 100）。 */
    public static final int MAX_SIZE = 100;
    public static final int DEFAULT_SIZE = 20;
    private static final int DEFAULT_PAGE = 1;
    /** 扫描一次性拉取的上限：超过这个量级应当分批，而不是把 LIMIT 去掉。 */
    private static final int SCAN_LIMIT = 5000;
    /** 提醒正文里列出的「最紧急项」条数（契约 §4 R4：含总数与前三项）。 */
    private static final int TOP_ITEMS = 3;

    private final AttentionQuery query;
    private final AuditService audit;
    private final NotificationWriter notifications;
    /**
     * 仅用于两件 ScopedJdbc 覆盖不到的事：{@code notification} 的当日判重与 {@code sys_tenant}
     * 的租户枚举（这两张表不在 {@code ScopeSql} 的登记表里，走 ScopedJdbc 会直接抛
     * {@code unknown scoped table}）。两条 SQL 都<b>显式带 tenant_id</b>，所以没有绕开隔离。
     */
    private final NamedParameterJdbcTemplate jdbc;

    public AttentionService(AttentionQuery query, AuditService audit,
                            NotificationWriter notifications, NamedParameterJdbcTemplate jdbc) {
        this.query = query;
        this.audit = audit;
        this.notifications = notifications;
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ 读接口

    /** {@code GET /attention/summary}：与清单同一组筛选、同一条 union，因此 total 必然相等。 */
    public AttentionViews.Summary summary(String type, String ownerId, String domainId,
                                          String severity, String projectHeader) {
        AttentionQuery.Filter filter = filter(type, ownerId, domainId, severity, projectHeader);
        return query.summary(filter, LocalDate.now());
    }

    /** {@code GET /attention/items}：分页 + 五维筛选，排序由 SQL 完成。 */
    public AttentionViews.ItemsPage items(String type, String ownerId, String domainId,
                                          String severity, Integer page, Integer size,
                                          String projectHeader) {
        AttentionQuery.Filter filter = filter(type, ownerId, domainId, severity, projectHeader);
        int safePage = page == null || page < 1 ? DEFAULT_PAGE : page;
        int safeSize = size == null || size < 1 ? DEFAULT_SIZE : Math.min(size, MAX_SIZE);
        return query.items(filter, LocalDate.now(), safePage, safeSize);
    }

    /**
     * {@code GET /attention/workload}：缺省区间取<b>本周一 ~ 本周日</b>（契约 §4 R3）。
     *
     * <p>周日取的是本周末而不是「今天+7」：跨周比较时「同一个日历周」比「同样长的时间窗」
     * 更符合「本周工时」这句话。</p>
     */
    public AttentionViews.Workload workload(LocalDate from, LocalDate to, String groupBy,
                                            String projectHeader) {
        String dimension = groupBy == null || groupBy.isBlank()
                ? "USER"
                : groupBy.trim().toUpperCase(Locale.ROOT);
        if (!GROUP_BY.contains(dimension)) {
            throw AttentionErrors.groupByInvalid(groupBy, GROUP_BY);
        }
        LocalDate today = LocalDate.now();
        LocalDate start = from != null ? from : today.with(
                TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate end = to != null ? to : today.with(
                TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
        if (start.isAfter(end)) {
            throw AttentionErrors.rangeInverted(start, end);
        }
        Long projectId = projectId(projectHeader);
        return query.workload(start, end, dimension, projectId, today);
    }

    // ------------------------------------------------------------------ 提醒扫描

    /**
     * {@code POST /attention/reminder-scan}：手工触发（契约 §4 R5）。
     *
     * <p>与 {@link AttentionReminderJob} 共用 {@link #scan}，所以「定时扫一次」与「手工扫一次」
     * 的幂等语义、通知内容、审计形状完全相同——差别只有调用者。</p>
     */
    public AttentionViews.ReminderScanResult reminderScan() {
        TenantContext.require();
        requireScanner();
        long tenantId = TenantContext.require().tenantId();
        AttentionViews.ReminderScanResult result = scan(tenantId, LocalDate.now());
        audit(result);
        return result;
    }

    /**
     * 跨租户扫描（每日 09:30 的定时任务入口）：逐个租户切 {@link DataScope#system} 再复用
     * {@link #scan}，所以定时任务不会读到别的租户之外的东西，也不会漏掉任何一个租户。
     */
    public AttentionViews.ReminderScanResult scanAllTenants(LocalDate today) {
        DataScope previous = TenantContext.scopeOrNull();
        int scanned = 0;
        int reminded = 0;
        List<Long> tenants = jdbc.queryForList(
                "SELECT id FROM sys_tenant ORDER BY id", Map.of(), Long.class);
        for (Long tenantId : tenants) {
            if (tenantId == null) {
                continue;
            }
            try {
                TenantContext.set(DataScope.system(tenantId));
                AttentionViews.ReminderScanResult result = scan(tenantId, today);
                audit(result);
                scanned += result.scanned();
                reminded += result.reminded();
            } finally {
                if (previous != null) {
                    TenantContext.set(previous);
                } else {
                    TenantContext.clear();
                }
            }
        }
        return new AttentionViews.ReminderScanResult(scanned, reminded);
    }

    /**
     * 单租户扫描：取全量逾期清单，按负责人收拢，<b>每人每天最多一条</b>汇总通知。
     *
     * <p>去重键是 {@code (type=ATTENTION_OVERDUE, biz_id=接收人)} + 当天已发过：把人而不是
     * 「对象」当键，是因为契约 R4 要求「每人每天一条汇总」——按对象去重会退化成「每个逾期项
     * 每天一条」，正是 r55 之后被投诉的噪音。</p>
     */
    AttentionViews.ReminderScanResult scan(long tenantId, LocalDate today) {
        List<AttentionViews.Item> items = query.all(AttentionQuery.Filter.of(null, null, null,
                null, null), today, SCAN_LIMIT);
        Map<Long, List<AttentionViews.Item>> byOwner = new LinkedHashMap<>();
        for (AttentionViews.Item item : items) {
            if (item.ownerId() == null || item.ownerId() <= 0L) {
                continue;
            }
            byOwner.computeIfAbsent(item.ownerId(), key -> new ArrayList<>()).add(item);
        }
        int reminded = 0;
        LocalDateTime since = today.atStartOfDay();
        for (Map.Entry<Long, List<AttentionViews.Item>> entry : byOwner.entrySet()) {
            long ownerId = entry.getKey();
            List<AttentionViews.Item> owned = entry.getValue();
            if (alreadyReminded(tenantId, ownerId, since)) {
                continue;
            }
            notifications.send(ownerId, NOTIFY_TYPE, title(owned.size()), content(owned),
                    BIZ_TYPE, ownerId);
            reminded++;
        }
        return new AttentionViews.ReminderScanResult(items.size(), reminded);
    }

    /** 当天是否已给这个人发过（同租户 + 同类型 + 同接收人 + 今天 0 点之后）。 */
    boolean alreadyReminded(long tenantId, long userId, LocalDateTime since) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM notification
                WHERE tenant_id = :tenantId
                  AND type = :type
                  AND biz_id = :bizId
                  AND created_at >= :since
                """, Map.of("tenantId", tenantId, "type", NOTIFY_TYPE,
                "bizId", userId, "since", since), Long.class);
        return count != null && count > 0L;
    }

    private void audit(AttentionViews.ReminderScanResult result) {
        audit.record(AUDIT_ACTION, BIZ_TYPE, null,
                detail("scanned", result.scanned(), "reminded", result.reminded()));
    }

    private static String title(int total) {
        return "逾期提醒：" + total + " 项待处理";
    }

    /** 正文：总数 + 最紧急的三项（清单已按「逾期天数降序 → severity → id」排好，取前三条即前三项）。 */
    private static String content(List<AttentionViews.Item> items) {
        StringBuilder body = new StringBuilder();
        body.append("你有 ").append(items.size()).append(" 项逾期未处理。");
        int shown = 0;
        for (AttentionViews.Item item : items) {
            if (shown >= TOP_ITEMS) {
                break;
            }
            shown++;
            body.append(' ').append(shown).append(". ").append(item.type()).append(' ')
                    .append(item.code() == null ? "" : item.code()).append(' ')
                    .append(item.title() == null ? "" : item.title())
                    .append("（逾期 ").append(item.overdueDays()).append(" 天）");
        }
        return body.toString();
    }

    // ------------------------------------------------------------------ 校验

    /** 只有 ADMIN / PMO 可以触发扫描（契约 §4 R5）；其他一律 403 {@code SCAN_FORBIDDEN}。 */
    private void requireScanner() {
        Set<String> roles = TenantContext.principal() == null
                ? Set.of()
                : TenantContext.principal().roleSet();
        if (roles.stream().noneMatch(role -> "PLATFORM_ADMIN".equals(role) || "PMO".equals(role))) {
            throw AttentionErrors.scanForbidden();
        }
    }

    private AttentionQuery.Filter filter(String type, String ownerId, String domainId,
                                         String severity, String projectHeader) {
        return AttentionQuery.Filter.of(normalizeType(type), longOrNull(ownerId, "ownerId"),
                longOrNull(domainId, "domainId"), normalizeSeverity(severity),
                projectId(projectHeader));
    }

    /** 空串 = 不筛；非法值 400（detail.allowed 由 {@link AttentionErrors} 统一给）。 */
    private static String normalizeType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        AttentionOverdueCatalog.Type type = AttentionOverdueCatalog.Type.parse(raw);
        if (type == null) {
            throw AttentionErrors.typeInvalid(raw, AttentionOverdueCatalog.typeCodes());
        }
        return type.code();
    }

    private static String normalizeSeverity(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!AttentionOverdueCatalog.SEVERITIES.contains(normalized)) {
            throw AttentionErrors.severityInvalid(raw, AttentionOverdueCatalog.SEVERITIES);
        }
        return normalized;
    }

    /**
     * {@code ownerId} / {@code domainId} 用字符串接收再自己解析：HTTP 层直接把非数字绑成
     * {@code Long} 会抛 {@code MethodArgumentTypeMismatchException}（400 但 detail 里没有字段名），
     * 而这里能给出「哪个参数、什么值」的诊断。
     */
    private static Long longOrNull(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long value = Long.parseLong(raw.trim());
            if (value <= 0L) {
                throw AttentionErrors.idInvalid(field, raw);
            }
            return value;
        } catch (NumberFormatException ex) {
            throw AttentionErrors.idInvalid(field, raw);
        }
    }

    /** {@code X-Project-Id}：空 = 不收窄；非正整数 400（与 req-service 的 {@code ProjectScope} 同码）。 */
    private static Long projectId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long value = Long.parseLong(raw.trim());
            if (value <= 0L) {
                throw AttentionErrors.projectHeaderInvalid(raw);
            }
            return value;
        } catch (NumberFormatException ex) {
            throw AttentionErrors.projectHeaderInvalid(raw);
        }
    }

    private static Map<String, Object> detail(Object... keyValues) {
        Map<String, Object> detail = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            if (keyValues[i] != null) {
                detail.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
            }
        }
        return detail;
    }
}
