package com.example.req.release;

import com.example.req.requirement.RequirementErrors;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 契约 §5：规范序列化的可重复性与敏感性。
 *
 * <p>这组断言是「基线不可变」的地基——同一份数据两次必须同 hash（否则门禁无法对历史基线），
 * 任何一个字段变化必须不同 hash（否则重拍没有意义）。</p>
 */
class ReqBaselineHasherTest {

    private static ReqBaselineViews.Item item(long id, String title, BigDecimal estimate) {
        return new ReqBaselineViews.Item(id, "REQ-" + id, "RD", "DRAFT", null, "P1", 10L,
                5L, 3L, estimate, null, title);
    }

    @Test
    void sameSnapshotHashesTheSame() {
        List<ReqBaselineViews.Item> snapshot = List.of(item(1, "标题 A", new BigDecimal("2.5")),
                item(2, "标题 B", null));
        assertThat(ReqBaselineHasher.hash(snapshot))
                .isEqualTo(ReqBaselineHasher.hash(List.copyOf(snapshot)))
                .hasSize(64);
    }

    @Test
    void rowOrderDoesNotChangeTheHash() {
        ReqBaselineViews.Item first = item(1, "标题 A", new BigDecimal("2.5"));
        ReqBaselineViews.Item second = item(2, "标题 B", null);
        assertThat(ReqBaselineHasher.hash(List.of(first, second)))
                .isEqualTo(ReqBaselineHasher.hash(List.of(second, first)));
    }

    @Test
    void decimalScaleIsNormalisedBeforeHashing() {
        assertThat(ReqBaselineHasher.hash(List.of(item(1, "标题 A", new BigDecimal("4")))))
                .isEqualTo(ReqBaselineHasher.hash(List.of(item(1, "标题 A", new BigDecimal("4.00")))));
    }

    @Test
    void halfDayChangeChangesTheHash() {
        assertThat(ReqBaselineHasher.hash(List.of(item(1, "标题 A", new BigDecimal("4.0")))))
                .isNotEqualTo(ReqBaselineHasher.hash(List.of(item(1, "标题 A", new BigDecimal("4.5")))));
    }

    @Test
    void anyFieldChangeChangesTheHash() {
        ReqBaselineViews.Item base = item(1, "标题 A", new BigDecimal("4.0"));
        String hash = ReqBaselineHasher.hash(List.of(base));
        assertThat(ReqBaselineHasher.hash(List.of(new ReqBaselineViews.Item(
                1, "REQ-1", "RD", "DRAFT", null, "P1", 10L, 5L, 3L,
                new BigDecimal("4.0"), null, "标题 A 改了")))).isNotEqualTo(hash);
        assertThat(ReqBaselineHasher.hash(List.of(new ReqBaselineViews.Item(
                1, "REQ-1", "RD", "DONE", null, "P1", 10L, 5L, 3L,
                new BigDecimal("4.0"), null, "标题 A")))).isNotEqualTo(hash);
    }

    @Test
    void nullAndEmptyStringAreDifferent() {
        ReqBaselineViews.Item empty = new ReqBaselineViews.Item(1, "REQ-1", "RD", "DRAFT", null,
                "P1", 10L, 5L, 3L, null, null, "");
        assertThat(ReqBaselineHasher.line(empty)).contains("|∅|∅|");
        assertThat(ReqBaselineHasher.text(null)).isEqualTo("∅");
        assertThat(ReqBaselineHasher.days(null)).isEqualTo("∅");
        assertThat(ReqBaselineHasher.days(new BigDecimal("0.5"))).isEqualTo("0.50");
    }

    @Test
    void canonicalLineKeepsTheContractFieldOrder() {
        ReqBaselineViews.Item row = new ReqBaselineViews.Item(7, "REQ-7", "BUG", "FIXING",
                3L, "P0", 11L, 12L, 13L, new BigDecimal("1.5"), new BigDecimal("0.5"), "标题");
        assertThat(ReqBaselineHasher.line(row))
                .isEqualTo("7|REQ-7|BUG|FIXING|3|P0|11|12|13|1.50|0.50|标题");
    }

    @Test
    void emptySnapshotStillProducesAStableHash() {
        assertThat(ReqBaselineHasher.hash(List.of()))
                .isEqualTo(ReqBaselineHasher.hash(List.of()))
                .hasSize(64);
    }

    @Test
    void helperErrorsStayDomainNeutral() {
        assertThat(RequirementErrors.notFound("基线", 1L).status()).isEqualTo(404);
        LocalDateTime now = LocalDateTime.now();
        assertThat(now).isNotNull();
    }
}
