package com.example.req.release;

import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 契约 S7：导出必须是真 xlsx（POI 能打开）、列与页面一致、抬头/页脚各带水印且能反查到基线。
 */
class ReqBaselineExportTest {

    private static ReqBaselineViews.Item item(long id, String code, String title, BigDecimal estimate) {
        return new ReqBaselineViews.Item(id, code, "RD", "DRAFT", null, "P1", 10L, 5L, 3L,
                estimate, null, title);
    }

    private static ReqBaselineViews.Detail detail(List<ReqBaselineViews.Item> items) {
        return new ReqBaselineViews.Detail(11L, 5L, "BASE-DEMO-REL-1-1", "ACTIVE",
                LocalDateTime.of(2026, 12, 1, 10, 0), items.size(), new BigDecimal("3.50"),
                "f".repeat(64), "首次冻结", 7L, LocalDateTime.of(2026, 12, 1, 10, 0), items);
    }

    @Test
    void workbookKeepsTheWatermarkLayoutAndThePageColumns() throws Exception {
        byte[] bytes = new ReqBaselineExport().xlsx(detail(List.of(
                item(1, "REQ-1", "标题 A", new BigDecimal("2.5")),
                item(2, "REQ-2", "标题 B", null))));

        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            Sheet sheet = workbook.getSheetAt(0);

            assertThat(sheet.getRow(0).getCell(0).getStringCellValue())
                    .contains("BASE-DEMO-REL-1-1")
                    .contains("成员：2 条")
                    .contains(ReqBaselineExport.WATERMARK);

            List<String> headers = new java.util.ArrayList<>();
            for (int i = 0; i < ReqBaselineExport.HEADERS.size(); i++) {
                headers.add(sheet.getRow(1).getCell(i).getStringCellValue());
            }
            assertThat(headers).containsExactlyElementsOf(ReqBaselineExport.HEADERS);

            assertThat(sheet.getRow(2).getCell(0).getStringCellValue()).isEqualTo("REQ-1");
            assertThat(sheet.getRow(2).getCell(1).getStringCellValue()).isEqualTo("标题 A");
            assertThat(sheet.getRow(2).getCell(7).getNumericCellValue()).isEqualTo(2.5);
            assertThat(sheet.getRow(3).getCell(0).getStringCellValue()).isEqualTo("REQ-2");
            assertThat(sheet.getRow(3).getCell(7).getCellType())
                    .isEqualTo(org.apache.poi.ss.usermodel.CellType.BLANK);

            // 0 抬头 / 1 表头 / 2..3 数据 / 4 页脚
            assertThat(sheet.getLastRowNum()).isEqualTo(4);
            assertThat(sheet.getRow(4).getCell(0).getStringCellValue())
                    .startsWith("水印：" + ReqBaselineExport.WATERMARK)
                    .contains("基线：BASE-DEMO-REL-1-1")
                    .contains("生成时间：")
                    .contains("请勿外传");
        }
    }

    @Test
    void emptySnapshotStillExportsAUsableWorkbook() throws Exception {
        byte[] bytes = new ReqBaselineExport().xlsx(detail(List.of()));
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            Sheet sheet = workbook.getSheetAt(0);
            assertThat(sheet.getLastRowNum()).isEqualTo(2);
            assertThat(sheet.getRow(2).getCell(0).getStringCellValue()).contains("生成时间：");
        }
    }
}
