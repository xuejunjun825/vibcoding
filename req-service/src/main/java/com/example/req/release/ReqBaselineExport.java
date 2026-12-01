package com.example.req.release;

import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 基线导出 XLSX（S7）。
 *
 * <p>与 deliver-service 的 {@code WatermarkSheet} 同一套水印版式：首行合并的水印抬头、
 * 末行合并的水印页脚（含基线 code 与生成时间）、冻结表头、固定列宽——这样「需求基线导出」
 * 与「质量报表导出」在同一份交付物里看不出两套规范。</p>
 *
 * <p>为什么不直接复用 {@code WatermarkSheet}：它在 deliver-service 里，而依赖方向是
 * gateway → deliver / req，req 不能反向依赖 deliver；把它搬到 platform-common 会改动
 * deliver 的既有文件，超出本需求边界。所以这里是同一版式的第二个渲染器，字段与列口径
 * 直接对齐 {@link ReqBaselineViews.Detail}。</p>
 */
@Component
public class ReqBaselineExport {

    /** 与 deliver-service {@code WatermarkSheet.WATERMARK} 同一文案。 */
    public static final String WATERMARK = "内部资料（水印）";

    /** 导出列 = 详情页列（需求编号/标题/类型/状态/优先级/负责人/承接厂商/预估/实际）。 */
    public static final java.util.List<String> HEADERS = java.util.List.of(
            "需求编号", "标题", "类型", "状态", "优先级", "负责人", "承接厂商", "预估人天", "实际人天");

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public byte[] xlsx(ReqBaselineViews.Detail detail) {
        String generatedAt = LocalDateTime.now().format(TS);
        try (SXSSFWorkbook workbook = new SXSSFWorkbook(200);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            workbook.setCompressTempFiles(true);
            Sheet sheet = workbook.createSheet("基线 " + detail.code());
            sheet.createFreezePane(0, 2);

            CellStyle watermarkStyle = watermarkStyle(workbook);
            CellStyle headerStyle = headerStyle(workbook);
            CellStyle bodyStyle = bodyStyle(workbook);

            int width = HEADERS.size();
            Row banner = sheet.createRow(0);
            banner.setHeightInPoints(20);
            Cell bannerCell = banner.createCell(0);
            bannerCell.setCellValue(watermarkLine(detail, generatedAt));
            bannerCell.setCellStyle(watermarkStyle);
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, width - 1));

            Row header = sheet.createRow(1);
            for (int i = 0; i < width; i++) {
                Cell cell = header.createCell(i);
                cell.setCellValue(HEADERS.get(i));
                cell.setCellStyle(headerStyle);
            }

            int rowIndex = 2;
            for (ReqBaselineViews.Item item : detail.items()) {
                Row row = sheet.createRow(rowIndex++);
                write(row, 0, item.code(), bodyStyle);
                write(row, 1, item.title(), bodyStyle);
                write(row, 2, item.type(), bodyStyle);
                write(row, 3, item.status(), bodyStyle);
                write(row, 4, item.priority(), bodyStyle);
                write(row, 5, item.ownerUserId(), bodyStyle);
                write(row, 6, item.assigneeVendorId(), bodyStyle);
                write(row, 7, item.estimateDays(), bodyStyle);
                write(row, 8, item.actualDays(), bodyStyle);
            }

            Row footer = sheet.createRow(rowIndex);
            Cell footerCell = footer.createCell(0);
            footerCell.setCellValue(footerLine(detail, generatedAt));
            footerCell.setCellStyle(watermarkStyle);
            sheet.addMergedRegion(new CellRangeAddress(rowIndex, rowIndex, 0, width - 1));

            int[] widths = {16, 40, 10, 20, 8, 12, 12, 10, 10};
            for (int i = 0; i < widths.length; i++) {
                sheet.setColumnWidth(i, widths[i] * 256);
            }

            workbook.write(out);
            workbook.dispose();
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("基线导出失败：" + detail.code(), e);
        }
    }

    /** 水印抬头：水印 + 基线 code + 版本 + 成员数，一行内自证这是哪份快照。 */
    static String watermarkLine(ReqBaselineViews.Detail detail, String generatedAt) {
        return "需求基线：" + detail.code()
                + " · 版本：" + detail.releaseId()
                + " · 冻结时间：" + detail.frozenAt().format(TS)
                + " · 成员：" + detail.memberCount()
                + " 条 · " + WATERMARK;
    }

    /** 页脚：水印 + 基线 code + 生成时间（S7-2 逐字符串可查）。 */
    static String footerLine(ReqBaselineViews.Detail detail, String generatedAt) {
        return "水印：" + WATERMARK + " · 基线：" + detail.code()
                + " · 生成时间：" + generatedAt + " · 请勿外传";
    }

    private static void write(Row row, int column, Object value, CellStyle style) {
        Cell cell = row.createCell(column);
        if (value == null) {
            cell.setBlank();
        } else if (value instanceof BigDecimal decimal) {
            cell.setCellValue(decimal.doubleValue());
        } else if (value instanceof Number number) {
            cell.setCellValue(number.doubleValue());
        } else {
            cell.setCellValue(String.valueOf(value));
        }
        cell.setCellStyle(style);
    }

    private static CellStyle watermarkStyle(SXSSFWorkbook workbook) {
        CellStyle style = workbook.createCellStyle();
        Font font = workbook.createFont();
        font.setItalic(true);
        font.setColor(IndexedColors.GREY_50_PERCENT.getIndex());
        style.setFont(font);
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.CENTER);
        return style;
    }

    private static CellStyle headerStyle(SXSSFWorkbook workbook) {
        CellStyle style = workbook.createCellStyle();
        Font font = workbook.createFont();
        font.setBold(true);
        style.setFont(font);
        style.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setBorderBottom(BorderStyle.THIN);
        return style;
    }

    private static CellStyle bodyStyle(SXSSFWorkbook workbook) {
        CellStyle style = workbook.createCellStyle();
        style.setVerticalAlignment(VerticalAlignment.CENTER);
        style.setBorderBottom(BorderStyle.HAIR);
        return style;
    }
}
