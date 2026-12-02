package com.example.req.retrospective;

import java.util.List;

import com.example.platform.common.error.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 错误码就是对前端的契约：状态码、code、detail 的键名都要钉死。
 *
 * <p>前端已按这些键名做分支（fe-retro 的 10 个缺口里有一半是 detail 形状），
 * 所以这里逐个断言，而不是只断言「抛了异常」。</p>
 */
class RetroErrorsTest {

    @Test
    @DisplayName("close 的 409 detail 只有 openSeqs（Lead m00451 §3）")
    void actionsOpenDetailShape() {
        ApiException error = RetroErrors.actionsOpen(9L, List.of(1, 3));
        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo("RETRO_ACTIONS_OPEN");
        assertThat(error.detail()).containsOnlyKeys("openSeqs");
        assertThat(error.detail().get("openSeqs")).isEqualTo(List.of(1, 3));
    }

    @Test
    @DisplayName("非法类型 / 触发原因都带 allowed 列表供前端渲染")
    void invalidTypeAndTriggerCarryAllowed() {
        ApiException type = RetroErrors.invalidType("SPRINT");
        assertThat(type.status()).isEqualTo(400);
        assertThat(type.code()).isEqualTo("INVALID_RETRO_TYPE");
        assertThat(type.detail()).containsKey("allowed");

        ApiException trigger = RetroErrors.invalidTrigger("PHASE", "ROLLBACK");
        assertThat(trigger.status()).isEqualTo(400);
        assertThat(trigger.code()).isEqualTo("INVALID_TRIGGER_REASON");
        assertThat(trigger.detail()).containsKey("allowed");
    }

    @Test
    @DisplayName("R1 证据不足的 detail.reason 固定")
    void triggerNotMetReason() {
        ApiException error = RetroErrors.triggerNotMet("INCIDENT", "P1_DEFECT");
        assertThat(error.status()).isEqualTo(400);
        assertThat(error.code()).isEqualTo("RETRO_TRIGGER_NOT_MET");
        assertThat(error.detail()).containsEntry("reason", "NO_P0_P1_DEFECT_OR_ROLLBACK");
    }

    @Test
    @DisplayName("R3 非法流转复用 ILLEGAL_TRANSITION，detail 带 from/action")
    void illegalTransitionDetail() {
        ApiException error = RetroErrors.invalidTransition(5L, "CLOSED", "start");
        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo("ILLEGAL_TRANSITION");
        assertThat(error.detail()).containsEntry("from", "CLOSED").containsEntry("action", "start");
    }

    @Test
    @DisplayName("已提醒措施的删除用独立错误码，detail 带 reminderSentAt（Lead m00451 §4）")
    void actionRemindedDetail() {
        ApiException error = RetroErrors.actionReminded(7L, "2026-12-01T09:00:00");
        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo("RETRO_ACTION_REMINDED");
        assertThat(error.detail()).containsEntry("reminderSentAt", "2026-12-01T09:00:00");
    }

    @Test
    @DisplayName("R6 缺故障报告是 409 且有 attachmentCount")
    void incidentReportRequired() {
        ApiException error = RetroErrors.incidentReportRequired(3L, 0);
        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo("RETRO_INCIDENT_REPORT_REQUIRED");
        assertThat(error.detail()).containsEntry("attachmentCount", 0);
    }

    @Test
    @DisplayName("越权/不存在都是 404，文案不泄露数据是否存在")
    void notFoundAndOutOfScope() {
        assertThat(RetroErrors.notFound(1L).status()).isEqualTo(404);
        assertThat(RetroErrors.requirementOutOfScope(2L).status()).isEqualTo(404);
        assertThat(RetroErrors.requirementOutOfScope(2L).getMessage())
                .contains("不存在或不在你的数据范围内");
    }
}
