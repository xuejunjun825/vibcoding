package com.example.req.retrospective;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 改进措施到期提醒的定时入口（DESIGN-RETROSPECTIVE §5 R5）。
 *
 * <p>每日 08:40 Asia/Shanghai 跑一次：提前 3 天提醒责任人（{@code RETRO_ACTION_DUE_SOON}），
 * 逾期当天提醒责任人 + 本租户全体 PMO（{@code RETRO_ACTION_OVERDUE}）。</p>
 *
 * <p>扫描逻辑全部在 {@link RetrospectiveService#scanReminders()}：手动入口
 * {@code POST /retrospectives/reminder-scan} 调的是同一个方法，这里只负责「按时触发 + 记日志」。
 * 两处各写一份扫描，3 天阈值与逾期口径迟早会漂移。</p>
 */
@Component
public class RetroActionReminderJob {

    private static final Logger log = LoggerFactory.getLogger(RetroActionReminderJob.class);

    private final RetrospectiveService service;

    public RetroActionReminderJob(RetrospectiveService service) {
        this.service = service;
    }

    @Scheduled(cron = "${platform.retro.reminder-cron:0 40 8 * * *}", zone = "Asia/Shanghai")
    public void scanAllTenants() {
        try {
            RetroViews.ReminderScanResult result = service.scanReminders();
            if (result.reminded() > 0 || result.escalated() > 0) {
                log.info("retro reminders: scanned={} reminded={} escalated={}",
                        result.scanned(), result.reminded(), result.escalated());
            }
        } catch (RuntimeException ex) {
            // 定时任务必须吞掉异常：一次扫描失败不能让调度线程停摆。
            log.warn("retro reminder scan failed: {}", ex.getMessage(), ex);
        }
    }
}
