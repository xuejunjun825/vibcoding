package com.example.deliver.defect.disposition;

import java.time.LocalDate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每日 09:30 的逾期提醒扫描（契约 §5 R6）。
 *
 * <p>职责只有「什么时候扫、失败怎么办」；扫什么、发什么、怎么去重全在
 * {@link DefectDispositionService#scanAllTenants} 里，与手动端点 {@code POST /defects/legacy/reminder-scan}
 * 是同一个方法——两边口径必须一致，否则「手动扫过之后定时任务又发一遍」这种事迟早出现。</p>
 *
 * <p>异常吞掉只记日志：定时任务的失败不该让容器崩，也不该重试到把通知刷爆；下一次（或手动端点）
 * 自然会把漏掉的补上，因为提醒本身就是「当天有没有发过」的幂等语义。</p>
 */
@Component
public class DefectDispositionReminderJob {

    private static final Logger log = LoggerFactory.getLogger(DefectDispositionReminderJob.class);

    private final DefectDispositionService service;

    public DefectDispositionReminderJob(DefectDispositionService service) {
        this.service = service;
    }

    @Scheduled(cron = "${platform.defect.disposition-reminder-cron:0 30 9 * * *}",
            zone = "Asia/Shanghai")
    public void scanOverdueDispositions() {
        try {
            int reminded = service.scanAllTenants(LocalDate.now());
            if (reminded > 0) {
                log.info("遗留缺陷处置逾期扫描完成：发出 {} 条提醒", reminded);
            }
        } catch (RuntimeException ex) {
            log.warn("遗留缺陷处置逾期扫描失败，等下一次或手动触发：{}", ex.toString(), ex);
        }
    }
}
