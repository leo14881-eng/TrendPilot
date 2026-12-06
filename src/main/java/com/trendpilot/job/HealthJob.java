package com.trendpilot.job;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.trendpilot.health.ApiStats;
import com.trendpilot.market.Venue;
import com.trendpilot.notify.Messages;
import com.trendpilot.notify.Notifier;
import com.trendpilot.portfolio.ObservationBook;
import com.trendpilot.portfolio.Position;
import com.trendpilot.portfolio.ShadowBook;
import com.trendpilot.tracking.TrackingReport;

/**
 * 自检（每小时 :07 / :37）与每日汇总（每天 21:00），时间均为越南时间。
 * 自检项：Monitor / Discovery 是否按时跑、是否连续失败；WebSocket K 线是否停更；各接口最近 1 小时是否被限流或大量失败；
 * 昨天的统计快照是否写了。每日汇总另附 24 小时运行情况（启动次数、任务次数和失败、接口请求量、Telegram 失败、K 线新鲜度）。
 * 任务是否超时从"上次运行"和"本次启动"中较晚的时间算起，刚启动时不误报。
 * 同一组异常只提醒一次；异常变化时再提醒，全部消失时发一条恢复通知。
 */
@Component
public class HealthJob {

    static final String STATE_KEY = "health:problems";

    private final JobRuns runs;
    private final Notifier notifier;
    private final ShadowBook book;
    private final ObservationBook v1;
    private final AppState state;
    private final ZoneId zone;
    private final TrackingReport tracking;
    private final com.trendpilot.portfolio.DepthVariantBook depthVariant;
    private final com.trendpilot.portfolio.StrongVariantBook strongVariant;
    private final com.trendpilot.market.Markets markets;
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(HealthJob.class);
    private final JdbcClient jdbc;
    private final ApiStats api;
    private final Path snapshots;
    private final Path reports;

    static final Duration KLINE_STALE = Duration.ofMinutes(45);
    static final int API_LIMITED_PER_HOUR = 3;
    static final int API_ERRORS_PER_HOUR = 5;

    private final com.trendpilot.market.stream.StreamHub hub;
    private FastWatchBooks fastWatchBooks;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setFastWatchBooks(FastWatchBooks books) {
        this.fastWatchBooks = books;
    }
    private final boolean streamEnabled;
    private final boolean btcEnabled;

    public HealthJob(JobRuns runs, Notifier notifier, ShadowBook book, ObservationBook v1, AppState state,
                     @Value("${trendpilot.zone}") String zone, TrackingReport tracking, JdbcClient jdbc, ApiStats api,
                     @Value("${trendpilot.data-dir:./data}") String dataDir,
                     com.trendpilot.portfolio.DepthVariantBook depthVariant,
                     com.trendpilot.market.stream.StreamHub hub, com.trendpilot.market.stream.StreamProperties streamProps,
                     com.trendpilot.btcdaily.BtcDailyProperties btcProps,
                     com.trendpilot.portfolio.StrongVariantBook strongVariant,
                     com.trendpilot.market.Markets markets) {
        this.markets = markets;
        this.depthVariant = depthVariant;
        this.strongVariant = strongVariant;
        this.hub = hub;
        this.streamEnabled = streamProps.enabled();
        this.btcEnabled = btcProps.enabled();
        this.tracking = tracking;
        this.jdbc = jdbc;
        this.api = api;
        this.snapshots = Path.of(dataDir, "snapshots");
        this.reports = Path.of(dataDir, "reports");
        this.runs = runs;
        this.notifier = notifier;
        this.book = book;
        this.v1 = v1;
        this.state = state;
        this.zone = ZoneId.of(zone);
    }

    private org.springframework.beans.factory.ObjectProvider<com.trendpilot.variant.VariantRegistry> variants;
    private org.springframework.beans.factory.ObjectProvider<com.trendpilot.variant.ParamSets> paramSets;
    private org.springframework.beans.factory.ObjectProvider<com.trendpilot.variant.AutoPromoter> promoter;

    @org.springframework.beans.factory.annotation.Autowired
    void setOptimize(org.springframework.beans.factory.ObjectProvider<com.trendpilot.variant.VariantRegistry> variants,
                     org.springframework.beans.factory.ObjectProvider<com.trendpilot.variant.ParamSets> paramSets,
                     org.springframework.beans.factory.ObjectProvider<com.trendpilot.variant.AutoPromoter> promoter) {
        this.variants = variants;
        this.paramSets = paramSets;
        this.promoter = promoter;
    }

    private org.springframework.beans.factory.ObjectProvider<DailySummarySection> sections;

    @org.springframework.beans.factory.annotation.Autowired
    void setSections(org.springframework.beans.factory.ObjectProvider<DailySummarySection> sections) {
        this.sections = sections;
    }

    /** 其他模块提供的一节汇总：正文几行、附件几行。 */
    record Section(List<String> brief, List<String> full) {
    }

    /** 其他模块提供的汇总小节（影子做空账本等）；某一节出错只记一行，不影响其他部分。 */
    List<Section> sectionLines(Instant now) {
        List<Section> out = new ArrayList<>();
        if (sections == null) return out;
        sections.orderedStream().forEach(s -> {
            try {
                out.add(new Section(s.brief(now), s.full(now)));
            } catch (RuntimeException e) {
                log.warn("每日汇总小节暂不可用：{}", e.toString());
                out.add(new Section(List.of("（一节汇总暂不可用：" + e.getClass().getSimpleName() + "）"), List.of()));
            }
        });
        return out;
    }

    /** V5 以外的影子变体：(简版一行, 完整一行)；读不到时返回空。 */
    private List<String[]> variantLines() {
        List<String[]> out = new ArrayList<>();
        try {
            var reg = variants == null ? null : variants.getIfAvailable();
            if (reg == null) return out;
            for (var v : reg.all()) {
                String risk = com.trendpilot.variant.VariantTracker.statusLabel(
                        state.get(com.trendpilot.variant.VariantTracker.statusKey(v.name())).orElse("NORMAL"));
                if (v.name().equals(com.trendpilot.portfolio.StrongVariantBook.BOOK)) {
                    out.add(new String[]{"V5 风控：" + risk, "V5 风控：" + risk + "（V5 自己的亏损冻结 / 减半 / 恢复期）"});
                    continue;
                }
                var st = v.book().stats();
                String tag = "（" + com.trendpilot.variant.VariantRegistry.statusLabel(v) + "，风控" + risk + "：" + v.overrides().describe() + "）";
                out.add(new String[]{st.shortLine() + tag, st.line() + tag});
            }
        } catch (RuntimeException e) {
            out.add(new String[]{"影子变体暂时读不到", "影子变体暂时读不到：" + e.getMessage()});
        }
        return out;
    }

    /** 自动优化：V2 参数集一行 + 最近一次评估（每个变体一行）。 */
    private List<String> optimizeLines() {
        List<String> out = new ArrayList<>();
        try {
            var ps = paramSets == null ? null : paramSets.getIfAvailable();
            if (ps != null) out.add(ps.line());
            var pr = promoter == null ? null : promoter.getIfAvailable();
            if (pr != null) pr.latestLines().forEach(l -> out.add("评估 " + l));
        } catch (RuntimeException e) {
            out.add("自动优化状态暂时读不到");
        }
        return out;
    }

    /** 自检中发现的一项异常；key 用于判断"是不是同一个异常"，text 用于展示。 */
    public record Problem(String key, String text) {
    }

    /** 每 5 分钟检查一次（同一组异常只提醒一次，恢复时再提醒），发现问题最多晚 5 分钟。 */
    @Scheduled(cron = "30 */5 * * * *", zone = "${trendpilot.zone}")
    public void check() {
        check(Instant.now().truncatedTo(ChronoUnit.SECONDS));
    }

    /** @return 本次是否发出了提醒（异常或恢复） */
    public boolean check(Instant now) {
        List<Problem> problems = problems(now);
        String current = String.join(",", problems.stream().map(Problem::key).sorted().toList());
        String previous = state.get(STATE_KEY).orElse("");
        if (current.equals(previous)) {
            return false; // 同一组异常已经提醒过，或一直正常
        }
        state.put(STATE_KEY, current);
        String text = problems.isEmpty()
                ? "✅ 自检恢复正常"
                : "❗ 自检发现异常\n" + Messages.lines(problems.stream().map(Problem::text).toList());
        return notifier.send("health:" + now, text);
    }

    public List<Problem> problems(Instant now) {
        Instant startup = runs.lastStarted(StartupCheck.JOB).orElse(null);
        List<Problem> out = new ArrayList<>();
        stale(out, MonitorJob.JOB, startup, now, Duration.ofMinutes(15));
        stale(out, DiscoveryJob.JOB, startup, now, Duration.ofMinutes(90));
        if (btcEnabled) stale(out, com.trendpilot.btcdaily.BtcDailyJob.JOB, startup, now, Duration.ofMinutes(45));
        for (String job : List.of(MonitorJob.JOB, DiscoveryJob.JOB, com.trendpilot.btcdaily.BtcDailyJob.JOB)) {
            List<String> recent = jdbc.sql("""
                    SELECT program_status FROM job_run WHERE job = :j AND started_at <= :now
                    ORDER BY started_at DESC LIMIT 3
                    """).param("j", job).param("now", now.toString()).query(String.class).list();
            if (recent.size() == 3 && recent.stream().allMatch("FAILED"::equals)) {
                out.add(new Problem(job + ":failing", job + " 最近 3 次都失败"));
            }
        }
        for (Map.Entry<Venue, Instant> e : klineLatest(now).entrySet()) {
            long minutes = Duration.between(e.getValue(), now).toMinutes();
            if (minutes > KLINE_STALE.toMinutes()) {
                out.add(new Problem("kline:" + e.getKey(), e.getKey() + " K 线 " + minutes + " 分钟没有更新（实时行情可能断了）"));
            }
        }
        // FastWatch 靠 WebSocket 最优价：持仓超过 3 分钟没有新推送时，先用批量 bookTicker（有缓存）核对。
        // 冷门币最优价不变就没有推送，批量报价有效就不算异常；批量报价也拿不到或不在交易才提醒
        if (streamEnabled && startup != null && Duration.between(startup, now).toMinutes() >= 5) {
            // V2D15 和影子变体也接了 FastWatch（2026-11-02）：同一个币多本账都持有时只核对一次
            java.util.Map<String, Position> watched = new java.util.LinkedHashMap<>();
            book.positions().forEach(p -> watched.putIfAbsent(p.venue() + ":" + p.symbol(), p));
            if (fastWatchBooks != null) {
                try {
                    fastWatchBooks.positions().values().forEach(l -> l.forEach(p -> watched.putIfAbsent(p.venue() + ":" + p.symbol(), p)));
                } catch (RuntimeException e) {
                    log.warn("健康检查读取影子账本持仓失败：{}", e.toString());
                }
            }
            List<Position> quiet = watched.values().stream()
                    .filter(p -> hub.quote(p.venue(), p.symbol(), 180) == null).toList();
            if (!quiet.isEmpty()) {
                Map<String, String> issues = quoteIssues(quiet, this::restQuotes, this::symbolInfo);
                if (!issues.isEmpty()) {
                    out.add(new Problem("quotes:" + String.join(",", issues.keySet()),
                            Messages.lines(issues.entrySet().stream().map(e -> e.getKey() + " 超过 3 分钟没有实时推送，"
                                    + e.getValue() + "（FastWatch 快速保护暂时失效，5 分钟一次的持仓检查照常）").toList())));
                }
            }
        }
        api.since(Duration.ofHours(1), now).forEach((host, c) -> {
            if (c.limited() >= API_LIMITED_PER_HOUR) {
                out.add(new Problem("api-limited:" + host, host + " 最近 1 小时被限流 " + c.limited() + " 次（共 " + c.requests() + " 次请求）"));
            } else if (c.errors() >= API_ERRORS_PER_HOUR && c.errors() * 3 >= c.requests()) {
                out.add(new Problem("api-errors:" + host, host + " 最近 1 小时失败 " + c.errors() + " 次（共 " + c.requests() + " 次请求）"));
            }
        });
        // 快照每天 23:58 写；过了 00:30 还没有昨天的就提醒
        var local = now.atZone(zone);
        if (startup != null && Duration.between(startup, now).toHours() >= 24 && local.toLocalTime().isAfter(java.time.LocalTime.of(0, 30))) {
            Path file = snapshots.resolve(local.toLocalDate().minusDays(1) + ".json");
            if (!Files.exists(file)) out.add(new Problem("snapshot", "昨天的统计快照没有写出：" + file.getFileName()));
        }
        return out;
    }

    /**
     * 没有实时推送的持仓逐个核对：不在交易 → 提醒；批量报价取不到 → 提醒；批量报价里没有有效买卖价 → 提醒；
     * 有有效买卖价（bid > 0、ask > 0、bid < ask）→ 只是盘口安静，不提醒。@return 代码（排序）→ 情况说明
     */
    static Map<String, String> quoteIssues(List<Position> positions,
                                           java.util.function.Function<Venue, Map<String, com.trendpilot.market.BookTicker>> rest,
                                           java.util.function.BiFunction<Venue, String, com.trendpilot.market.SymbolInfo> info) {
        Map<String, String> out = new java.util.TreeMap<>();
        Map<Venue, Map<String, com.trendpilot.market.BookTicker>> byVenue = new java.util.EnumMap<>(Venue.class);
        for (Position p : positions) {
            com.trendpilot.market.SymbolInfo si = info.apply(p.venue(), p.symbol());
            if (si != null && !si.trading()) {
                out.put(p.symbol(), "交易所显示该币当前不在交易");
                continue;
            }
            Map<String, com.trendpilot.market.BookTicker> quotes = byVenue.computeIfAbsent(p.venue(), rest);
            if (quotes == null) {
                out.put(p.symbol(), p.venue() + " 批量报价也暂时取不到");
                continue;
            }
            com.trendpilot.market.BookTicker t = quotes.get(p.symbol());
            boolean valid = t != null && t.bid() > 0 && t.ask() > 0 && t.bid() < t.ask();
            if (!valid) out.put(p.symbol(), "批量报价里也没有有效买卖价");
        }
        return out;
    }

    /** 某交易所的批量最优价（TickerCache，30 秒缓存，走统一限流）；取不到返回 null。 */
    private Map<String, com.trendpilot.market.BookTicker> restQuotes(Venue venue) {
        try {
            var m = markets.get(venue);
            if (m == null) return null;
            Map<String, com.trendpilot.market.BookTicker> out = new java.util.HashMap<>();
            for (var t : m.tickers().bookTickers()) out.put(t.symbol(), t);
            return out;
        } catch (RuntimeException e) {
            log.debug("自检核对 {} 批量报价取不到：{}", venue, e.toString());
            return null;
        }
    }

    /** 交易状态（交易对信息有缓存）；取不到返回 null，只按报价判断。 */
    private com.trendpilot.market.SymbolInfo symbolInfo(Venue venue, String symbol) {
        try {
            var m = markets.get(venue);
            return m == null ? null : m.directory().get(symbol);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 最近 24 小时内有 K 线的交易所，各自最新一根 K 线的收盘时间。 */
    Map<Venue, Instant> klineLatest(Instant now) {
        Map<Venue, Instant> out = new java.util.EnumMap<>(Venue.class);
        jdbc.sql("""
                SELECT venue, MAX(close_time) AS t FROM kline_15m
                WHERE open_time >= :from AND open_time <= :now GROUP BY venue
                """).param("from", now.minus(Duration.ofHours(24)).toEpochMilli()).param("now", now.toEpochMilli())
                .query((rs, i) -> Map.entry(rs.getString("venue"), rs.getLong("t"))).list()
                .forEach(e -> {
                    try {
                        out.put(Venue.valueOf(e.getKey()), Instant.ofEpochMilli(Math.min(e.getValue(), now.toEpochMilli())));
                    } catch (IllegalArgumentException ignored) {
                        // 未知交易所名，跳过
                    }
                });
        return out;
    }

    /** 每日汇总里的 24 小时运行情况。 */
    List<String> healthLines(Instant now) {
        Instant from = now.minus(Duration.ofHours(24));
        List<String> lines = new ArrayList<>();
        lines.add("🩺 运行情况（24 小时）");
        Instant startup = runs.lastStarted(StartupCheck.JOB).orElse(null);
        long starts = jdbc.sql("SELECT COUNT(*) FROM job_run WHERE job = :j AND started_at >= :f")
                .param("j", StartupCheck.JOB).param("f", from.toString()).query(Long.class).single();
        lines.add(String.format(Locale.ROOT, "服务已连续运行 %s，24 小时内启动 %d 次",
                startup == null ? "?" : String.format(Locale.ROOT, "%.1f 小时", Duration.between(startup, now).toMinutes() / 60.0), starts));
        for (String job : List.of(MonitorJob.JOB, MonitorJob.FAST_JOB, DiscoveryJob.JOB)) {
            Map<String, Object> r = jdbc.sql("""
                    SELECT COUNT(*) AS n, COALESCE(SUM(program_status = 'FAILED'), 0) AS f,
                           COALESCE(SUM(data_status NOT IN ('COMPLETE', 'N/A')), 0) AS d
                    FROM job_run WHERE job = :j AND started_at >= :f
                    """).param("j", job).param("f", from.toString()).query().singleRow();
            lines.add(String.format(Locale.ROOT, "%s：运行 %s 次，失败 %s 次，数据不完整 %s 次", job, r.get("n"), r.get("f"), r.get("d")));
        }
        Map<Venue, Instant> k = klineLatest(now);
        lines.add(k.isEmpty() ? "K 线：24 小时内没有数据" : "K 线最新：" + String.join("，", k.entrySet().stream()
                .map(e -> e.getKey() + " " + Duration.between(e.getValue(), now).toMinutes() + " 分钟前").toList()));
        Map<String, ApiStats.Counts> calls = api.since(Duration.ofHours(24), now);
        lines.add(calls.isEmpty() ? "接口请求：无（统计从本次启动开始）" : "接口请求（从本次启动或 24 小时内）：");
        calls.forEach((host, c) -> lines.add(String.format(Locale.ROOT, "· %s %d 次，限流 %d，失败 %d", host, c.requests(), c.limited(), c.errors())));
        long tgFailed = jdbc.sql("""
                SELECT COUNT(*) FROM notification_outbox WHERE status = 'FAILED' AND created_at >= :f AND created_at < :n
                """).param("f", from.toString()).param("n", now.minus(Duration.ofMinutes(10)).toString()).query(Long.class).single();
        lines.add("Telegram 未发出：" + tgFailed + " 条");
        return lines;
    }

    private void stale(List<Problem> out, String job, Instant startup, Instant now, Duration max) {
        Instant last = runs.lastStarted(job).orElse(null);
        // 从上次运行和本次启动中较晚的时间算起；启动后还在宽限期内的不算异常
        Instant since = last == null ? startup : (startup == null || last.isAfter(startup) ? last : startup);
        if (since == null || Duration.between(since, now).compareTo(max) <= 0) {
            return;
        }
        long minutes = Duration.between(since, now).toMinutes();
        out.add(new Problem(job, last == null || last.isBefore(since)
                ? job + " 启动 " + minutes + " 分钟了还没有运行"
                : job + " 上次运行在 " + minutes + " 分钟前"));
    }

    /** 每日汇总正文上限（Telegram 单条 4096，扣掉项目名前缀后留余量）。 */
    static final int BRIEF_MAX = 3000;
    /** V1 不可执行（规则说明第 11 节：没有数量上限，每笔名义 1,000U），汇总里单独标注，不和策略账本比较。 */
    static final String V1_SAMPLE_LABEL = "V1 观察样本（不可执行，不计入策略比较）";

    /** 把统计行开头的"V1："换成 V1 观察样本的标注。 */
    static String v1Sample(String statsLine) {
        return statsLine.startsWith("V1：") ? V1_SAMPLE_LABEL + statsLine.substring(2) : V1_SAMPLE_LABEL + "：" + statsLine;
    }
    /** 正文里最多列出的 V2 持仓 / 被套行数，其余见附件。 */
    static final int BRIEF_MAX_ROWS = 20;

    /** 每日汇总：brief 发 Telegram 正文（只列 V2），full 是完整明细（Markdown，作附件发送并存档）。 */
    public record Digest(String brief, String full) {
    }

    @Scheduled(cron = "0 0 21 * * *", zone = "${trendpilot.zone}")
    public void dailySummary() {
        Instant now = Instant.now();
        java.time.LocalDate day = now.atZone(zone).toLocalDate();
        Digest d = digest(now);
        notifier.send("daily:" + day, d.brief());
        try {
            Files.createDirectories(reports);
            Files.writeString(reports.resolve("daily-summary-" + day + ".md"), d.full());
        } catch (java.io.IOException e) {
            org.slf4j.LoggerFactory.getLogger(HealthJob.class).warn("每日汇总明细写文件失败：{}", e.getMessage());
        }
        notifier.sendDocument("daily-doc:" + day, "TrendPilot-daily-summary-" + day + ".md", d.full(),
                "每日汇总完整明细（含 V1 全部持仓、运行情况）");
    }

    private org.springframework.beans.factory.ObjectProvider<com.trendpilot.observation.DepthVariantTracker> depthTracker;

    @org.springframework.beans.factory.annotation.Autowired
    void setDepthTracker(org.springframework.beans.factory.ObjectProvider<com.trendpilot.observation.DepthVariantTracker> t) {
        this.depthTracker = t;
    }

    /** V2D15 状态（运行中 / 停开新仓 / 已停用）。 */
    private String depthNote() {
        var t = depthTracker == null ? null : depthTracker.getIfAvailable();
        return t == null ? "状态未知" : t.statusNote();
    }

    public Digest digest(Instant now) {
        List<Position> positions = book.positions();
        String head = String.format(Locale.ROOT, "持仓 %d 个，占用成本 %.2f U，已实现盈亏 %.2f U",
                positions.size(), book.deployedCost(), book.realizedPnl());
        List<String> v2Rows = positions.stream().map(p -> String.format(Locale.ROOT, "· %s %d 笔，成本 %.2f U%s%s", p.symbol(),
                p.tranches(), p.costBasis().doubleValue(), p.protectArmed() ? "，利润保护中" : "",
                p.lossRecovery() ? "，LOSS_RECOVERY" : "")).toList();
        List<String> v2Under = underwater(book, now);
        List<String> v1Under = underwater(v1, now);
        var v2Stats = book.stats();
        var v1Stats = v1.stats();
        var dStats = depthVariant.stats();
        var sStats = strongVariant.stats();
        String tracking;
        List<String> trackingFull;
        try {
            var summary = this.tracking.summary(now);
            tracking = String.join(" ", this.tracking.lines(summary, false));
            trackingFull = this.tracking.lines(summary, false);
        } catch (RuntimeException e) {
            tracking = "信号跟踪统计暂不可用：" + e.getMessage();
            trackingFull = List.of(tracking);
        }
        List<String> problems = problems(now).stream().map(Problem::text).toList();
        String selfCheck = problems.isEmpty() ? "自检：全部正常" : "自检异常：" + String.join("；", problems);

        // 正文：只列 V2，其余一行汇总
        List<String> b = new ArrayList<>();
        b.add("📊 TrendPilot 每日汇总（影子账本 V2）");
        b.add(head);
        addCapped(b, v2Rows);
        b.add("");
        b.add(v2Under.isEmpty() ? "V2 被套持仓：无" : "V2 被套持仓（浮亏中，" + v2Under.size() + " 个）");
        addCapped(b, v2Under);
        b.add("");
        b.add("📈 累计对比");
        b.add(v2Stats.shortLine());
        b.add(dStats.shortLine() + "（深度门槛放宽，对照用；" + depthNote() + "）");
        b.add(sStats.shortLine() + "（强信号买入，对照用）");
        List<String[]> vLines = variantLines();
        vLines.forEach(l -> b.add(l[0]));
        List<String> opt = optimizeLines();
        opt.forEach(b::add);
        b.add(v1Sample(v1Stats.shortLine()) + "（按参考价记账）");
        b.add("");
        b.add(tracking);
        b.add(selfCheck);
        // 其他模块的小节放在自检后面：正文超长时先截掉它们（附件里完整保留），自检不会被截掉
        List<Section> extra = sectionLines(now);
        for (Section sec : extra) {
            b.addAll(sec.brief());
        }
        b.add("完整明细（V1 全部持仓、被套列表、运行情况）见附件 .md");
        String brief = cap(Messages.lines(b));

        // 完整明细（Markdown）
        List<String> f = new ArrayList<>();
        f.add("# TrendPilot 每日汇总 " + now.atZone(zone).toLocalDate());
        f.add("");
        f.add("## V2 持仓");
        f.add(head);
        f.add("");
        v2Rows.forEach(r -> f.add(md(r)));
        f.add("");
        f.add("## 累计对比");
        f.add("- " + v2Stats.line());
        f.add("- " + dStats.line() + "（深度门槛放宽到 15000 时多买的币，对照用；" + depthNote() + "）");
        f.add("- " + sStats.line() + "（只买 1h 相对 BTC 明显走强的币，与 V2 同期对比，对照用）");
        vLines.forEach(l -> f.add("- " + l[1]));
        f.add("- " + v1Sample(v1Stats.line()));
        f.add("");
        f.add("## 自动优化");
        opt.forEach(l -> f.add("- " + l));
        f.add("");
        f.add("注：V2 按全数量盘口模拟成交，V1 按参考价 + 手续费记账，V1 收益不能当作可执行收益；最大回撤含浮亏。");
        f.add("");
        f.add("## 被套持仓（浮亏中，" + (v2Under.size() + v1Under.size()) + " 个）");
        f.add("");
        f.add("### V2（" + v2Under.size() + " 个）");
        v2Under.forEach(r -> f.add(md(r)));
        f.add("");
        f.add("### V1（" + v1Under.size() + " 个）");
        v1Under.forEach(r -> f.add(md(r)));
        f.add("");
        f.add("## V1 全部持仓（" + v1.positions().size() + " 个）");
        f.add("");
        for (Position p : v1.positions()) {
            f.add(String.format(Locale.ROOT, "- %s%s 成本 %.2f U，浮动 %.2f U，已持有 %.1f 天", p.symbol(), Messages.venueTag(p.venue()),
                    p.costBasis().doubleValue(), v1.markNet(p.symbol()), Duration.between(p.openedAt(), now).toHours() / 24.0));
        }
        f.add("");
        for (Section sec : extra) {
            if (sec.full().isEmpty()) continue;
            f.addAll(sec.full());
            f.add("");
        }
        f.add("## 信号跟踪");
        trackingFull.forEach(f::add);
        f.add("");
        f.add("## 运行情况（24 小时）");
        healthLines(now).stream().skip(1).forEach(r -> f.add(md(r)));
        f.add("");
        f.add(selfCheck);
        return new Digest(brief, String.join("\n", f) + "\n");
    }

    private List<String> underwater(com.trendpilot.portfolio.Ledger ledger, Instant now) {
        List<String> out = new ArrayList<>();
        for (Position p : ledger.positions()) {
            double net = ledger.markNet(p.symbol());
            if (net >= 0) continue;
            out.add(String.format(Locale.ROOT, "· %s%s 浮亏 %.2f U（%.1f%%），已持有 %.1f 天",
                    p.symbol(), Messages.venueTag(p.venue()), net, net / p.costBasis().doubleValue() * 100,
                    Duration.between(p.openedAt(), now).toHours() / 24.0));
        }
        return out;
    }

    private static void addCapped(List<String> out, List<String> rows) {
        rows.stream().limit(BRIEF_MAX_ROWS).forEach(out::add);
        if (rows.size() > BRIEF_MAX_ROWS) out.add("……另有 " + (rows.size() - BRIEF_MAX_ROWS) + " 个见附件");
    }

    static String cap(String text) {
        if (text.length() <= BRIEF_MAX) return text;
        String tail = "\n……完整内容见附件";
        String cut = text.substring(0, BRIEF_MAX - tail.length());
        int nl = cut.lastIndexOf('\n');
        return (nl > 0 ? cut.substring(0, nl) : cut) + tail;
    }

    private static String md(String line) {
        return line.startsWith("· ") ? "- " + line.substring(2) : line;
    }
}
