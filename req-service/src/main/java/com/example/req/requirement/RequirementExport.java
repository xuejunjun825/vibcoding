package com.example.req.requirement;

import com.example.req.customfield.CustomFieldViews;
import com.example.req.requirement.RequirementViews.View;
import org.springframework.stereotype.Component;

import java.io.PrintWriter;
import java.io.Writer;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 需求导出：首行水位线 + 表头 + 与列表同源的行。
 *
 * <p>行数必须等于同一筛选条件下的 {@code total}（AC-11）：调用方用 {@code page.total} 校验，
 * 本类不做任何二次过滤（权限过滤已发生在 ScopedJdbc 的 SQL 里）。</p>
 */
@Component
public class RequirementExport {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public String watermark(long tenantId, long total, PoolFilter filter) {
        return "# exporter=req-service tenant=" + tenantId + " total=" + total
                + " type=" + nvl(filter.type()) + " status=" + nvl(filter.status())
                + " exportedAt=" + LocalDateTime.now().format(TS);
    }

    /**
     * 表头：既有 15 列一个不动、顺序不变，r49 的 7 列追加在末尾（设计 §4「新字段追加在末尾」）。
     *
     * <p>导出是「四处同源」的第三处：项目/产品/模块的 id 与名字都取自 {@link View}，与列表/详情
     * 同一份批量查询，不在这里另写 JOIN。</p>
     */
    public void writeHeader(PrintWriter out) {
        writeHeader(out, List.of());
    }

    /**
     * 表头（r50/r53 版）：既有 22 列不动，r53 追加 sprintId/sprintName，自定义字段按
     * {@code sortNo} 升序追加在<b>末尾</b>。
     *
     * <p>列顺序的唯一来源是传入的生效集（{@code CustomFieldService.effective}），不是 Map 的迭代序：
     * {@code cf_} 值本身就是 {@code Map<String,Object>}，按 Map 顺序导出会随 JDK 实现漂移。</p>
     */
    public void writeHeader(PrintWriter out, List<CustomFieldViews.DefView> customFields) {
        StringBuilder line = new StringBuilder("code,type,status,priority,title,parentCode,domainId,"
                + "assigneeVendorId,ownerUserId,estimateDays,actualDays,mrUrl,expectedDeliveryDate,"
                + "planEndDate,updatedAt,projectId,projectCode,projectName,productId,productName,"
                + "moduleId,moduleName,sprintId,sprintName");
        for (CustomFieldViews.DefView def : customFields) {
            line.append(',').append(def.code());
        }
        out.println(line);
    }

    public void writeRows(Writer writer, List<View> rows) {
        writeRows(writer, rows, List.of());
    }

    /**
     * 行（r50 版）：每个自定义字段一格，值取自 {@link View#customFields()}——与列表/详情同源，
     * 不在这里再查一次库。
     *
     * <p>多选值导出为逗号连接的字符串（CSV 转义仍走 {@link #csv}，值里有逗号会被引号包住）；
     * 空值导出空串而不是 "null"。</p>
     */
    public void writeRows(Writer writer, List<View> rows, List<CustomFieldViews.DefView> customFields) {
        PrintWriter out = writer instanceof PrintWriter printWriter ? printWriter : new PrintWriter(writer);
        for (View row : rows) {
            StringBuilder line = new StringBuilder(String.join(",",
                    csv(row.code()), csv(row.type()), csv(row.status()), csv(row.priority()),
                    csv(row.title()), csv(row.parentCode()), csv(row.domainId()),
                    csv(row.assigneeVendorId()), csv(row.ownerUserId()),
                    csv(row.estimateDays()), csv(row.actualDays()), csv(row.mrUrl()),
                    csv(row.expectedDeliveryDate()), csv(row.planEndDate()), csv(row.updatedAt()),
                    csv(row.projectId()), csv(row.projectCode()), csv(row.projectName()),
                    csv(row.productId()), csv(row.productName()),
                    csv(row.moduleId()), csv(row.moduleName()),
                    csv(row.sprintId()), csv(row.sprintName())));
            Map<String, Object> values = row.customFields() == null ? Map.of() : row.customFields();
            for (CustomFieldViews.DefView def : customFields) {
                line.append(',').append(csv(flat(values.get(def.code()))));
            }
            out.println(line);
        }
        out.flush();
    }

    /** 多选在 CSV 里是一格：{@code ["ERP","WMS"]} → {@code ERP,WMS}。 */
    private static String flat(Object value) {
        if (value instanceof Collection<?> collection) {
            return String.join(",", collection.stream().map(String::valueOf).toList());
        }
        return value == null ? null : value.toString();
    }

    private static String csv(Object value) {
        if (value == null) {
            return "";
        }
        String text = value.toString();
        if (text.contains(",") || text.contains("\"") || text.contains("\n") || text.contains("\r")) {
            return "\"" + text.replace("\"", "\"\"") + "\"";
        }
        return text;
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }
}
