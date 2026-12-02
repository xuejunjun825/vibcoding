package com.example.deliver.defect.disposition;

import java.time.LocalDate;
import java.util.List;

import com.example.platform.common.error.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 遗留缺陷处置的纯规则单测（契约 §5 R1–R6）。
 *
 * <p>这些用例故意不碰 Spring、不碰数据库：规则（400 / 409 的判定与顺序）是这一批代码里最容易
 * 被「顺手放宽」的部分，纯函数测试是唯一能低成本钉住它的办法。每个用例名都带规则号，方便
 * 契约评审时逐条对照。</p>
 */
class DispositionRulesTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 2);

    // ------------------------------------------------------------------ R3 measure 白名单

    @Test
    @DisplayName("R3: measure 接受三种合法值并规范化大小写/空格")
    void measureAcceptsWhitelistAndNormalises() {
        assertThat(DispositionRules.measure(" fix_now ")).isEqualTo(DispositionRules.FIX_NOW);
        assertThat(DispositionRules.measure("defer_to_release"))
                .isEqualTo(DispositionRules.DEFER_TO_RELEASE);
        assertThat(DispositionRules.measure("Waive")).isEqualTo(DispositionRules.WAIVE);
    }

    @Test
    @DisplayName("R3: 非法 measure → 400 VALIDATION_FAILED，detail.allowed 给出白名单")
    void measureRejectsUnknownWithAllowedList() {
        assertThatThrownBy(() -> DispositionRules.measure("EXTEND"))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(400);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.VALIDATION_FAILED);
                    assertThat(ex.detail()).containsEntry("field", "measure")
                            .containsEntry("value", "EXTEND");
                    @SuppressWarnings("unchecked")
                    List<String> allowed = (List<String>) ex.detail().get("allowed");
                    assertThat(allowed)
                            .containsExactlyInAnyOrder("FIX_NOW", "DEFER_TO_RELEASE", "WAIVE");
                });
    }

    @Test
    @DisplayName("R3: 状态过滤参数非法 → 400，不做「静默返回空列表」")
    void dispositionStatusRejectsUnknown() {
        assertThat(DispositionRules.dispositionStatus("closed")).isEqualTo(DispositionRules.CLOSED);
        assertThatThrownBy(() -> DispositionRules.dispositionStatus("DONE"))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo(DispositionErrors.VALIDATION_FAILED));
    }

    // ------------------------------------------------------------------ R4 WAIVE 文字门槛

    @Test
    @DisplayName("R4: 非 WAIVE 的理由只要非空即可（1 个字也通过）")
    void reasonRequiredOnlyForNonWaive() {
        assertThat(DispositionRules.reason("修", DispositionRules.FIX_NOW)).isEqualTo("修");
        assertThatThrownBy(() -> DispositionRules.reason("   ", DispositionRules.FIX_NOW))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(400);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.VALIDATION_FAILED);
                    assertThat(ex.detail()).containsEntry("field", "reason");
                });
    }

    @Test
    @DisplayName("R4: WAIVE 理由 <10 字 → 400 WAIVE_REASON_TOO_SHORT（detail 带 min/actual）")
    void waiveReasonTooShort() {
        assertThatThrownBy(() -> DispositionRules.reason("太短太短太短太短", DispositionRules.WAIVE))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(400);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.WAIVE_REASON_TOO_SHORT);
                    assertThat(ex.detail()).containsEntry("field", "reason")
                            .containsEntry("min", 10)
                            .containsEntry("actual", 8);
                });
    }

    @Test
    @DisplayName("R4: WAIVE 空理由也算太短，与「理由不足」同一个码（前端一条提示）")
    void waiveEmptyReasonIsTooShort() {
        assertThatThrownBy(() -> DispositionRules.reason(null, DispositionRules.WAIVE))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo(DispositionErrors.WAIVE_REASON_TOO_SHORT));
    }

    @Test
    @DisplayName("R4: WAIVE 理由恰好 10 个汉字（按 code point 数，不按 char）通过")
    void waiveReasonBoundaryByCodePoint() {
        String ten = "十个汉字正好通过口径";
        assertThat(ten.codePointCount(0, ten.length())).isEqualTo(10);
        assertThat(DispositionRules.reason(ten, DispositionRules.WAIVE)).isEqualTo(ten);
    }

    @Test
    @DisplayName("R4: WAIVE 缺关闭条件 → 400 WAIVE_CLOSING_REQUIRED")
    void waiveRequiresClosingCondition() {
        assertThatThrownBy(() -> DispositionRules.closingCondition("", DispositionRules.WAIVE))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(400);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.WAIVE_CLOSING_REQUIRED);
                    assertThat(ex.detail()).containsEntry("field", "closingCondition");
                });
    }

    @Test
    @DisplayName("R4: 非 WAIVE 缺关闭条件走通用 VALIDATION_FAILED（语义不同，码不同）")
    void fixNowClosingConditionUsesValidationFailed() {
        assertThatThrownBy(() -> DispositionRules.closingCondition(null, DispositionRules.FIX_NOW))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.code()).isEqualTo(DispositionErrors.VALIDATION_FAILED);
                    assertThat(ex.detail()).containsEntry("field", "closingCondition");
                });
    }

    @Test
    @DisplayName("R4: P0/P1 不允许 WAIVE → 409 WAIVE_FORBIDDEN_SEVERITY（detail.severity）")
    void waiveForbiddenForHighSeverity() {
        assertThatThrownBy(() -> DispositionRules.assertWaivable(DispositionRules.WAIVE, "p0"))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.WAIVE_FORBIDDEN_SEVERITY);
                    assertThat(ex.detail()).containsEntry("severity", "P0");
                });
        assertThatThrownBy(() -> DispositionRules.assertWaivable(DispositionRules.WAIVE, "P1"))
                .isInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("R4: P0/P1 仍然可以 FIX_NOW / DEFER（豁免被拦不等于不能处置）")
    void highSeverityStillAllowsOtherMeasures() {
        assertThatCode(() -> DispositionRules.assertWaivable(DispositionRules.FIX_NOW, "P0"))
                .doesNotThrowAnyException();
        assertThatCode(() -> DispositionRules.assertWaivable(DispositionRules.DEFER_TO_RELEASE, "P1"))
                .doesNotThrowAnyException();
        assertThatCode(() -> DispositionRules.assertWaivable(DispositionRules.WAIVE, "P2"))
                .doesNotThrowAnyException();
    }

    // ------------------------------------------------------------------ R1 版本 / 缺陷前置

    @Test
    @DisplayName("R1: 版本未发布 → 409 RELEASE_NOT_PUBLISHED，detail.releaseStatus 回显真实状态")
    void releaseNotPublished() {
        assertThatThrownBy(() -> DispositionRules.assertReleasePublished(7L, "PLAN"))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.RELEASE_NOT_PUBLISHED);
                    assertThat(ex.detail()).containsEntry("releaseId", 7L)
                            .containsEntry("releaseStatus", "PLAN");
                });
    }

    @Test
    @DisplayName("R1: 缺陷没挂版本（releaseId=null）视同未发布，detail.releaseStatus=NONE")
    void releaseMissingIsNotPublished() {
        assertThatThrownBy(() -> DispositionRules.assertReleasePublished(null, null))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.code()).isEqualTo(DispositionErrors.RELEASE_NOT_PUBLISHED);
                    assertThat(ex.detail()).containsEntry("releaseStatus", "NONE");
                });
    }

    @Test
    @DisplayName("R1: PUBLISHED 版本放行")
    void publishedReleasePasses() {
        assertThatCode(() -> DispositionRules.assertReleasePublished(7L, "PUBLISHED"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("R1: 缺陷已关闭 → 409 DEFECT_ALREADY_CLOSED（比 DISPOSITION_EXISTS 更具体）")
    void closedDefectRejected() {
        assertThatThrownBy(() -> DispositionRules.assertDefectOpen(3L, "DEMO-D-03", "CLOSED"))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.DEFECT_ALREADY_CLOSED);
                    assertThat(ex.detail()).containsEntry("defectCode", "DEMO-D-03")
                            .containsEntry("defectStatus", "CLOSED");
                });
        assertThatCode(() -> DispositionRules.assertDefectOpen(1L, "DEMO-D-01", "IN_PROGRESS"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("R2/§11-5: 非 ACTIVE 的处置不能改也不能关 → 409 DISPOSITION_NOT_ACTIVE")
    void onlyActiveIsMutable() {
        assertThatThrownBy(() -> DispositionRules.assertActive(9L, "CLOSED"))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.DISPOSITION_NOT_ACTIVE);
                    assertThat(ex.detail()).containsEntry("status", "CLOSED");
                });
        assertThatThrownBy(() -> DispositionRules.assertActive(9L, "SUPERSEDED"))
                .isInstanceOf(ApiException.class);
        assertThatCode(() -> DispositionRules.assertActive(9L, "ACTIVE")).doesNotThrowAnyException();
    }

    // ------------------------------------------------------------------ R3 顺延目标

    @Test
    @DisplayName("R3: 非 DEFER 一律丢弃 targetReleaseId（前端残留字段不该落库）")
    void targetIgnoredForNonDefer() {
        assertThat(DispositionRules.targetReleaseId(DispositionRules.FIX_NOW, 5L, 1L, null))
                .isNull();
        assertThat(DispositionRules.targetReleaseId(DispositionRules.WAIVE, 5L, 1L, null))
                .isNull();
    }

    @Test
    @DisplayName("R3: DEFER 缺目标版本 → 400 TARGET_RELEASE_INVALID reason=MISSING")
    void deferRequiresTarget() {
        assertThatThrownBy(() -> DispositionRules.targetReleaseId(
                DispositionRules.DEFER_TO_RELEASE, null, 1L, null))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(400);
                    assertThat(ex.code()).isEqualTo(DispositionErrors.TARGET_RELEASE_INVALID);
                    assertThat(ex.detail()).containsEntry("reason", "MISSING");
                });
    }

    @Test
    @DisplayName("R3: DEFER 目标版本不存在 → 400 reason=NOT_FOUND")
    void deferTargetNotFound() {
        assertThatThrownBy(() -> DispositionRules.targetReleaseId(
                DispositionRules.DEFER_TO_RELEASE, 5L, 1L, null))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.detail()).containsEntry("reason", "NOT_FOUND"));
    }

    @Test
    @DisplayName("R3: DEFER 目标就是当前版本 → 400 reason=SAME_AS_CURRENT")
    void deferTargetSameAsCurrent() {
        assertThatThrownBy(() -> DispositionRules.targetReleaseId(DispositionRules.DEFER_TO_RELEASE,
                5L, 5L, new DispositionRules.ReleaseSnapshot(5L, "DEMO-REL-2", "PLAN")))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.detail()).containsEntry("reason", "SAME_AS_CURRENT"));
    }

    @Test
    @DisplayName("R3（§11-8）: 目标版本已发布 → 400 reason=PUBLISHED（真判 status，不看 id）")
    void deferTargetMustBeUnpublished() {
        assertThatThrownBy(() -> DispositionRules.targetReleaseId(DispositionRules.DEFER_TO_RELEASE,
                9L, 5L, new DispositionRules.ReleaseSnapshot(9L, "DEMO-REL-2", "PUBLISHED")))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.detail()).containsEntry("reason", "PUBLISHED"));
    }

    @Test
    @DisplayName("R3: 合法顺延返回目标 id（存在的未发布版本）")
    void deferTargetAccepted() {
        assertThat(DispositionRules.targetReleaseId(DispositionRules.DEFER_TO_RELEASE, 9L, 5L,
                new DispositionRules.ReleaseSnapshot(9L, "DEMO-REL-1", "PLAN")))
                .isEqualTo(9L);
    }

    // ------------------------------------------------------------------ R6 逾期

    @Test
    @DisplayName("R6: 逾期 = 在案且截止日早于今天；当天到期不算逾期")
    void overdueBoundary() {
        assertThat(DispositionRules.overdue("ACTIVE", TODAY.minusDays(1), TODAY)).isTrue();
        assertThat(DispositionRules.overdue("ACTIVE", TODAY, TODAY)).isFalse();
        assertThat(DispositionRules.overdue("ACTIVE", TODAY.plusDays(1), TODAY)).isFalse();
    }

    @Test
    @DisplayName("R6: 已关闭 / 已作废的处置永远不算逾期（历史行不该再催办）")
    void closedIsNeverOverdue() {
        assertThat(DispositionRules.overdue("CLOSED", TODAY.minusDays(30), TODAY)).isFalse();
        assertThat(DispositionRules.overdue("SUPERSEDED", TODAY.minusDays(30), TODAY)).isFalse();
        assertThat(DispositionRules.overdue("ACTIVE", null, TODAY)).isFalse();
    }
}
