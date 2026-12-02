package com.example.req.requirement;

import com.fasterxml.jackson.annotation.JsonAnySetter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 需求接口的请求体。任何未声明的字段都进 {@code extra}，用于识别"直写 status"。 */
public final class RequirementDtos {

    private RequirementDtos() {
    }

    public static class CreateRequest {
        public String type;
        public String title;
        public String description;
        public List<Long> domainIds = new ArrayList<>();
        public String priority;
        public LocalDate expectedDeliveryDate;
        public Long parentId;
        public Long ownerUserId;
        /** 可选项目组（r41）：不传 = 不挂项目，行为与 r40 完全一致。 */
        public Long projectId;
        /** 可选产品（r49）：必须已由 projectId 指向的项目启用（R4，否则 400 PRODUCT_NOT_IN_PROJECT）。 */
        public Long productId;
        /** 可选模块（r49）：必须属于 productId 指向的产品（R5，否则 400 MODULE_MISMATCH）。 */
        public Long moduleId;
        public BigDecimal estimateDays;
        public BigDecimal actualDays;
        public List<Object> attachments = new ArrayList<>();
        private final Map<String, Object> extra = new LinkedHashMap<>();

        @JsonAnySetter
        public void any(String name, Object value) {
            extra.put(name, value);
        }

        public Map<String, Object> extra() {
            return extra;
        }
    }

    public static class UpdateRequest {
        public String title;
        public String description;
        public String priority;
        public LocalDate expectedDeliveryDate;
        public List<Long> domainIds;
        /** 可选项目组（r41）：不传 = 不改；显式 null 与缺省同义（本类无「清空项目」语义）。 */
        public Long projectId;
        /** 可选产品（r49）：不传 = 不改；变更时按更新后的 projectId/productId 重跑 R4/R5。 */
        public Long productId;
        /** 可选模块（r49）：不传 = 不改。 */
        public Long moduleId;
        private final Map<String, Object> extra = new LinkedHashMap<>();

        @JsonAnySetter
        public void any(String name, Object value) {
            extra.put(name, value);
        }

        public Map<String, Object> extra() {
            return extra;
        }
    }

    /** definitionId 仅 review_start 使用：前端选定的 REQ_REVIEW 流程版本；null 表示自动绑定。 */
    public record ActionRequest(String action, String comment, Long definitionId) {
    }

    public static class DecomposeRequest {
        public String title;
        public String description;
        public List<Long> domainIds = new ArrayList<>();
        public String priority;
        public LocalDate expectedDeliveryDate;
        public BigDecimal estimateDays;
        public BigDecimal actualDays;
        public Long ownerUserId;
        private final Map<String, Object> extra = new LinkedHashMap<>();

        @JsonAnySetter
        public void any(String name, Object value) {
            extra.put(name, value);
        }

        public Map<String, Object> extra() {
            return extra;
        }
    }

    public record AssignVendorRequest(Long vendorId, Long ownerUserId, String reason) {
    }

    public record DeliverRequest(BigDecimal estimateDays, BigDecimal actualDays, String mrUrl,
                                Long ownerUserId) {
    }

    public record QuickTestRequest(String result, String note) {
    }

    /**
     * 需求挂载/移出迭代（r53）：{@code {"sprintId": 12}} 挂入，{@code {"sprintId": null}} 移出。
     *
     * <p>用 {@code Long} 而不是 {@code long}：「移出」必须能表达成显式 null，缺字段与 null
     * 在 JSON 上同形，因此 body 本身必填（Controller {@code @RequestBody} 默认 required=true），
     * 空 body 是 400 而不是「静默移出」。</p>
     */
    public record SprintAssignRequest(Long sprintId) {
    }

    /**
     * 提交工时评估（r26）。沿用既有 {@code @JsonAnySetter} 风格：未知字段可被显式 400，
     * 而不是被 Jackson 静默忽略。
     */
    public static class SubmitEstimateRequest {
        public BigDecimal estimateDays;
        public String note;
        private final Map<String, Object> extra = new LinkedHashMap<>();

        @JsonAnySetter
        public void any(String name, Object value) {
            extra.put(name, value);
        }

        public Map<String, Object> extra() {
            return extra;
        }
    }

    public record CreateCommand(String type, String title, String description, List<Long> domainIds,
                                String priority, LocalDate expectedDeliveryDate, Long parentId,
                                Long ownerUserId, BigDecimal estimateDays, BigDecimal actualDays,
                                Long projectId, Long productId, Long moduleId) {

        /** 十一参兼容构造：r49 之前的所有调用方与单测都不挂产品/模块。 */
        public CreateCommand(String type, String title, String description, List<Long> domainIds,
                             String priority, LocalDate expectedDeliveryDate, Long parentId,
                             Long ownerUserId, BigDecimal estimateDays, BigDecimal actualDays,
                             Long projectId) {
            this(type, title, description, domainIds, priority, expectedDeliveryDate, parentId,
                    ownerUserId, estimateDays, actualDays, projectId, null, null);
        }

        /** 十参兼容构造：既有单测与拆解路径不挂项目组。 */
        public CreateCommand(String type, String title, String description, List<Long> domainIds,
                             String priority, LocalDate expectedDeliveryDate, Long parentId,
                             Long ownerUserId, BigDecimal estimateDays, BigDecimal actualDays) {
            this(type, title, description, domainIds, priority, expectedDeliveryDate, parentId,
                    ownerUserId, estimateDays, actualDays, null, null, null);
        }
    }
}
