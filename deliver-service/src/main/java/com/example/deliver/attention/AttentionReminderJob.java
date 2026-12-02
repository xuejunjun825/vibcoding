package com.example.deliver.attention;

import java.time.LocalDate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每日 09:30 的逾期提醒（DESIGN-ATTENTION-CENTER §4 R4）。
 *
 * <p>与手工 {@code POST /attention/reminder-scan} 共用
 * {@link AttentionService#scanAllTenants}，因此两条路径的通知内容、去重键与审计形状完全一致——
 * 「定时任务自己写一套 SQL」是这类功能最常见的漂移来源。</p>
 *
 * <p>cron 可被 {@code platform.attention.reminder-cron} 覆盖（与 r55 的缺陷提醒同一个占位符风格），
 * 时区固定 {@code Asia/Shanghai}：逾期是日历日概念，跟着 JVM 默认时区跑会在容器里偏一天。</p>
 */
@Component
public class AttentionReminderJob {

    private static final Logger log = LoggerFactory.getLogger(AttentionReminderJob.class);

    private final AttentionService service;

    public AttentionReminderJob(AttentionService service) {
        this.service = service;
    }

    @Scheduled(cron = "${platform.attention.reminder-cron:0 30 9 * * *}", zone = "Asia/Shanghai")
    public void remind() {
        try {
            AttentionViews.ReminderScanResult result = service.scanAllTenants(LocalDate.now());
            log.info("attention reminder scan: scanned={} reminded={}",
                    result.scanned(), result.reminded());
        } catch (RuntimeException ex) {
            // 定时任务失败不能拖垮调度线程，也不能把整个应用带下来：记一条 warn 等下一轮。
            log.warn("attention reminder scan failed", ex);
        }
    }
}
