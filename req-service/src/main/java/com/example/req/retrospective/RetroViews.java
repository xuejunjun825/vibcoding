package com.example.req.retrospective;

import java.util.List;
import java.util.Map;

/**
 * 复盘单的 HTTP 形状（record only；实体/行数组不出服务层）。
 *
 * <p>与 PDR 一致：时间一律 ISO 字符串（{@code SysDb.asIso} 负责），金额/日期用字符串或
 * {@code LocalDate} 的 ISO 文本，避免前端为 {@code LocalDateTime} 的序列化格式写第二套解析。</p>
 */
public final class RetroViews {

    private RetroViews() {
    }

    /** 列表行。措施计数是派生值，一次 group by 算好，列表页不逐行查。 */
    public record RetroView(long id,
                            String code,
                            String type,
                            String title,
                            String status,
                            String triggerReason,
                            Long projectId,
                            Long releaseId,
                            Long ownerUserId,
                            ActionStats actionStats,
                            String createdAt,
                            String updatedAt) {
    }

    public record RequirementRef(long id,
                                 String code,
                                 String title,
                                 String status) {
    }

    public record ActionView(long id,
                             int seq,
                             String content,
                             long ownerUserId,
                             String ownerName,
                             Long verifiedBy,
                             String verifiedByName,
                             String dueDate,
                             String verifyMethod,
                             String status,
                             String reminderSentAt,
                             String escalatedAt,
                             String completedAt,
                             String verifiedAt,
                             boolean overdue) {
    }

    /**
     * R4 的收口统计；{@code open} = OPEN + DOING，{@code overdue} 只数
     * {@code dueDate < 今天 且 status NOT IN (DONE, VERIFIED, CANCELLED)}（Lead m00451 §6）。
     */
    public record ActionStats(int total, int open, int done, int verified, int cancelled,
                              int overdue) {
    }

    public record AttachmentRef(long id,
                                String fileName,
                                long size,
                                Long uploadedBy,
                                String createdAt) {
    }

    public record RetroDetail(long id,
                              String code,
                              String type,
                              String title,
                              String status,
                              String triggerReason,
                              Long projectId,
                              Long releaseId,
                              Long ownerUserId,
                              String objective,
                              String actual,
                              String highlights,
                              String problems,
                              String risks,
                              String incidentScope,
                              List<RequirementRef> requirements,
                              List<ActionView> actions,
                              ActionStats actionStats,
                              Map<String, Object> customFields,
                              List<AttachmentRef> attachments,
                              /** 仅供前端展示；权威判定在 transitions 接口内。 */
                              List<String> allowedTransitions,
                              /** 展示用：项目名 / 版本编号 / 负责人姓名（后端 LEFT JOIN 取，null 表示未关联）。 */
                              String projectName,
                              String releaseCode,
                              String ownerName,
                              String createdAt,
                              String updatedAt,
                              int version) {
    }

    public record RetroPage(List<RetroView> items, long total, int page, int size) {
    }

    // ------------------------------------------------------------------ 入参

    /** POST /retrospectives。 */
    public record CreateRequest(String type,
                                String title,
                                Long projectId,
                                Long releaseId,
                                String triggerReason,
                                Long ownerUserId,
                                String objective,
                                String actual,
                                String highlights,
                                String problems,
                                String risks,
                                String incidentScope,
                                List<Long> requirementIds) {
    }

    /** PUT /retrospectives/{id}：五段内容 + 标题/负责人（CLOSED 后被服务层拒绝）。 */
    public record UpdateRequest(String title,
                                Long ownerUserId,
                                String objective,
                                String actual,
                                String highlights,
                                String problems,
                                String risks,
                                String incidentScope) {
    }

    /** POST /retrospectives/{id}/actions。 */
    public record ActionCreateRequest(String content,
                                      Long ownerUserId,
                                      String dueDate,
                                      String verifyMethod) {
    }

    /** PUT /retrospectives/{id}/actions/{actionId}。 */
    public record ActionUpdateRequest(String content,
                                      Long ownerUserId,
                                      String dueDate,
                                      String verifyMethod,
                                      String status) {
    }

    /** POST /retrospectives/{id}/transitions。 */
    public record TransitionRequest(String action, String reason) {
    }

    public record TransitionResult(long id, String status) {
    }

    public record DeleteResult(boolean deleted) {
    }

    /** POST /retrospectives/reminder-scan：与定时任务同一份计数。 */
    public record ReminderScanResult(int scanned, int reminded, int escalated) {
    }
}
