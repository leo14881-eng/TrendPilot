package com.trendpilot.job;

import java.time.Instant;
import java.util.List;

/**
 * 每日汇总里由其他模块提供的一节（例如影子做空账本）。HealthJob 只读这些文字，不依赖提供方的包。
 * 出错时由 HealthJob 记一行"暂不可用"，不影响汇总其他部分。
 */
public interface DailySummarySection {

    /** 正文（Telegram）里的几行。 */
    List<String> brief(Instant now);

    /** 附件 .md 里的完整一节（含标题）。 */
    List<String> full(Instant now);
}
