package com.trendpilot.shortbook;

import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.trendpilot.job.JobRuns;
import com.trendpilot.notify.Notifier;

/**
 * 影子做空账本的定时任务（开关 trendpilot.short-books.enabled）：每天 UTC 00:11、08:11、16:11（越南 07:11、15:11、23:11），
 * 和 Bybit 资金费结算时刻对齐；另外启动 3 分钟后跑一次。只在持有运行权的实例上执行（待命实例的定时任务整体跳过）。
 * 只做影子记账：不下单、不依赖真钱模块。
 */
@Component
public class ShortBookJob {

    private static final Logger log = LoggerFactory.getLogger(ShortBookJob.class);
    static final String JOB = "SHORT_BOOKS";

    private final ShortBookService service;
    private final Notifier notifier;
    private final JobRuns runs;
    private final boolean enabled;

    public ShortBookJob(ShortBookService service, Notifier notifier, JobRuns runs,
                        @Value("${trendpilot.short-books.enabled:true}") boolean enabled) {
        this.service = service;
        this.notifier = notifier;
        this.runs = runs;
        this.enabled = enabled;
    }

    @Scheduled(cron = "0 11 0/8 * * *", zone = "UTC")
    public void scheduled() {
        if (enabled) run(Instant.now());
    }

    @Scheduled(initialDelayString = "PT3M", fixedDelayString = "P3650D")
    public void afterStartup() {
        if (enabled) run(Instant.now());
    }

    public ShortBookService.Outcome run(Instant now) {
        Instant started = Instant.now();
        try {
            ShortBookService.Outcome o = service.run(now, notifier::send);
            String note = (o.actions().isEmpty() ? "no action" : String.join("; ", o.actions()))
                    + (o.problems().isEmpty() ? "" : " | " + String.join("; ", o.problems()));
            runs.record(JOB, "SB-" + now, started, Instant.now(), "SUCCESS", o.problems().isEmpty() ? "COMPLETE" : "PARTIAL",
                    note.length() > 1000 ? note.substring(0, 1000) : note);
            if (!o.actions().isEmpty()) log.info("影子做空账本：{}", o.actions());
            if (!o.problems().isEmpty()) log.warn("影子做空账本：本轮部分数据缺失（只影响相应动作）：{}", o.problems());
            return o;
        } catch (RuntimeException e) {
            log.warn("影子做空账本：本轮失败，不动作：{}", e.toString());
            runs.record(JOB, "SB-" + now, started, Instant.now(), "FAILED", "NO_DATA", e.getClass().getSimpleName());
            return null;
        }
    }
}
