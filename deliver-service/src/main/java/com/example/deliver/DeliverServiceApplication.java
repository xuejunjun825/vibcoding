package com.example.deliver;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Delivery side of the platform: defects, tasks, sprints, test assets, gates, traceability.
 *
 * <p>Entity and repository scanning is widened to {@code com.example} because the shared
 * runtime module ({@code platform-common}) contributes both: the tenant/auth filter beans and
 * the entities/repositories it reads per request. Narrowing it back to this package would
 * silently drop those beans and only show up as a missing-tenant failure at runtime.</p>
 *
 * <p>{@code @EnableScheduling} 是本模块自己加的开关：遗留缺陷处置的「每日 09:30 逾期扫描」
 * （契约 §5 R6）跑在 deliver-service 里，而这个应用此前没有任何定时任务（复盘提醒在 req-service，
 * 那边的开关不会跨进程生效）。少了这一行，任务类里的 {@code @Scheduled} 只是死注解——
 * 症状是「逾期样本永远不提醒」，不会报错，所以在这里写明原因。</p>
 */
@SpringBootApplication(scanBasePackages = "com.example")
@EnableJpaRepositories(basePackages = "com.example")
@EntityScan(basePackages = "com.example")
@EnableScheduling
public class DeliverServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(DeliverServiceApplication.class, args);
    }
}
