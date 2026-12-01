package com.example.req.release;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 基线的规范序列化与内容指纹（契约 §5）。
 *
 * <p>规则：字段固定顺序 {@code requirement_id|code|type|status|parent_id|priority|domain_id|
 * owner_user_id|assignee_vendor_id|estimate_days|actual_days|title}；null 一律写 {@code ∅}；人天
 * 固定两位小数；行按 {@code requirement_id} 升序；行之间 {@code \n}；UTF-8 取 SHA-256 的十六进制。
 * 同一份数据两次序列化必须同 hash，任何一个字段变化必须不同 hash——否则「基线不可变」只是口号。</p>
 *
 * <p>刻意不用 JSON 做序列化：JSON 的对象键序、数字格式（{@code 4} vs {@code 4.0}）都依赖库的默认
 * 行为，换一个 Jackson 版本就可能换一个 hash，门禁就再也对不上历史基线。</p>
 */
public final class ReqBaselineHasher {

    /** null 的占位符；不能换成空串——空串与「字段真的为空」不可区分。 */
    public static final String NULL_TOKEN = "∅";

    private ReqBaselineHasher() {
    }

    public static String hash(List<ReqBaselineViews.Item> items) {
        return sha256(canonical(items));
    }

    /** 规范文本：行已按 requirement_id 升序拼好，便于单测与排障直接对照。 */
    public static String canonical(List<ReqBaselineViews.Item> items) {
        List<ReqBaselineViews.Item> sorted = new ArrayList<>(items);
        sorted.sort(Comparator.comparingLong(ReqBaselineViews.Item::requirementId));
        return sorted.stream().map(ReqBaselineHasher::line).collect(Collectors.joining("\n"));
    }

    static String line(ReqBaselineViews.Item item) {
        List<String> cells = new ArrayList<>(12);
        cells.add(Long.toString(item.requirementId()));
        cells.add(text(item.code()));
        cells.add(text(item.type()));
        cells.add(text(item.status()));
        cells.add(item.parentId() == null ? NULL_TOKEN : Long.toString(item.parentId()));
        cells.add(text(item.priority()));
        cells.add(item.domainId() == null ? NULL_TOKEN : Long.toString(item.domainId()));
        cells.add(item.ownerUserId() == null ? NULL_TOKEN : Long.toString(item.ownerUserId()));
        cells.add(item.assigneeVendorId() == null ? NULL_TOKEN : Long.toString(item.assigneeVendorId()));
        cells.add(days(item.estimateDays()));
        cells.add(days(item.actualDays()));
        cells.add(text(item.title()));
        return String.join("|", cells);
    }

    public static String text(String value) {
        return value == null ? NULL_TOKEN : value;
    }

    /** 人天固定两位小数：{@code 4} → {@code 4.00}，与 DECIMAL(6,1) 的读回值 {@code 4.0} 归一。 */
    public static String days(BigDecimal value) {
        return value == null ? NULL_TOKEN : value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    static String sha256(String canonical) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺少 SHA-256", e);
        }
    }
}
