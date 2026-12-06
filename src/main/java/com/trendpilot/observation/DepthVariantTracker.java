package com.trendpilot.observation;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.trendpilot.capital.ReviewResult;
import com.trendpilot.market.BarsLoader;
import com.trendpilot.market.Markets;
import com.trendpilot.market.OrderBook;
import com.trendpilot.market.SymbolBars;
import com.trendpilot.market.Venue;
import com.trendpilot.market.VenueMarket;
import com.trendpilot.monitor.ExitDecision;
import com.trendpilot.monitor.ExitPolicy;
import com.trendpilot.portfolio.DepthVariantBook;
import com.trendpilot.portfolio.Position;
import com.trendpilot.signal.EarlySignal;
import com.trendpilot.signal.EarlySignalCalculator;
import com.trendpilot.universe.UniverseFilter;

/**
 * 深度门槛放宽的影子对照（V2D15）：用户问"深度 30000 有没有必要"，用数据回答。
 * <ul>
 * <li>进入：V2 审核只因 DEPTH_LT_30000 被拒（其他规则全过）的新开仓，按放宽后的深度门槛重新审核（其余规则完全相同）为 BUY，
 *     且对照账本里没有这个币。按审核时取到的真实盘口模拟买入（含滑点和手续费），每笔 1,000U。</li>
 * <li>退出：与 V2 相同的退出规则，卖出按真实全数量盘口模拟成交（含滑点）。不加仓、不占 V2 资金、不发 Telegram。</li>
 * </ul>
 * 每周复盘比较 V2D15 与 V2 的净收益、胜率、回撤和滑点；满足设计文档第 8.1 节才会调整正式门槛。
 * <p>
 * <b>停用（用户 2026-12-06 决定）</b>：{@code trendpilot.depth-variant.retired: true} 时不再开新仓，现有持仓按原退出规则
 * （含 FastWatch）卖完；记录全部保留。结论：深度门槛维持 3 万（见 docs/策略对比记录/2026-12-06-V2D15深度门槛结论.md）。
 */
@Component
public class DepthVariantTracker {

    private static final Logger log = LoggerFactory.getLogger(DepthVariantTracker.class);

    private final DepthVariantBook book;
    private final Markets markets;
    private final EarlySignalCalculator signals;
    private final ExitPolicy exitPolicy;
    private final double minDepthUsdt;
    private final com.trendpilot.monitor.LossGuard guard;
    private final boolean retired;
    private com.trendpilot.job.AppState state;

    public static final String RETIRED_NOTE = "已停用（结论：深度门槛维持 3 万）";
    /** app_state 里的停用标记（状态摘要读取）。 */
    public static final String STATE_KEY = "depth-variant:retired";

    public DepthVariantTracker(DepthVariantBook book, Markets markets, EarlySignalCalculator signals,
                               ExitPolicy exitPolicy, com.trendpilot.monitor.LossGuard guard,
                               @Value("${trendpilot.variants.depth-min-usdt:15000}") double minDepthUsdt,
                               @Value("${trendpilot.depth-variant.retired:false}") boolean retired) {
        this.guard = guard;
        this.retired = retired;
        this.book = book;
        this.markets = markets;
        this.signals = signals;
        this.exitPolicy = exitPolicy.copy(); // 独立计数，不和 V2 共用状态
        this.minDepthUsdt = minDepthUsdt;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setState(com.trendpilot.job.AppState state) {
        this.state = state;
    }

    /** 停用后不再开新仓（持仓照常按规则卖完）。 */
    public boolean retired() {
        return retired;
    }

    /** 日报、每日汇总用的状态说明。 */
    public String statusNote() {
        if (!retired) return "运行中（深度门槛放宽到 " + String.format(java.util.Locale.ROOT, "%.0f", minDepthUsdt) + "，对照用）";
        int open = book.positions().size();
        return open == 0 ? RETIRED_NOTE : "停开新仓，剩余 " + open + " 个持仓按原规则卖完后" + RETIRED_NOTE;
    }

    public double minDepthUsdt() {
        return minDepthUsdt;
    }

    public DepthVariantBook book() {
        return book;
    }

    /** V2 只因深度不足被拒：拒绝原因只有一条 DEPTH_LT_*。 */
    public static boolean rejectedOnlyForDepth(ReviewResult v2) {
        return v2.decision() == com.trendpilot.capital.Decision.REJECT && v2.reasons().size() == 1
                && v2.reasons().getFirst().startsWith("DEPTH_LT_");
    }

    /** relaxed：按放宽门槛重新审核的结果（只有 BUY 新开仓才进入）。@return 本轮进入的标的 */
    public List<String> enter(String gen, Instant now, Map<String, Venue> venueOf, List<ReviewResult> relaxed) {
        if (state != null) state.put(STATE_KEY, Boolean.toString(retired));
        List<String> entered = new ArrayList<>();
        if (retired) return entered;
        for (ReviewResult r : relaxed) {
            if (!r.approved() || r.action() != com.trendpilot.capital.Action.BUY || r.fill() == null) continue;
            if (book.position(r.symbol()).isPresent()) continue;
            book.open(venueOf.get(r.symbol()), r.symbol(), r.fill(), gen, now);
            entered.add(r.symbol());
        }
        if (!entered.isEmpty()) {
            log.info("V2D15 对照买入 {} 个 {}：{}", entered.size(), gen, entered);
        }
        return entered;
    }

    /** 一个持仓本轮的行情输入（锁外抓取）。 */
    public record Inputs(OrderBook book, com.trendpilot.market.SymbolInfo info, SymbolBars bars, SymbolBars btc) {
    }

    /** 抓取盘口、交易状态和 K 线（联网，在组合锁外调用）。缺数据的持仓不放进结果，本轮不判断。 */
    public Map<String, Inputs> fetch(Instant now) {
        return fetch(now, null);
    }

    /** only = 只抓这些标的（FastWatch 快速确认，先丢掉盘口缓存重新取）；null = 全部持仓。 */
    public Map<String, Inputs> fetch(Instant now, java.util.Set<String> only) {
        Map<String, Inputs> out = new java.util.HashMap<>();
        Map<Venue, List<Position>> byVenue = book.positions().stream()
                .filter(p -> only == null || only.contains(p.symbol())).collect(Collectors.groupingBy(Position::venue,
                () -> new EnumMap<>(Venue.class), Collectors.toList()));
        for (var e : byVenue.entrySet()) {
            VenueMarket m = markets.get(e.getKey());
            if (m == null) continue;
            BarsLoader.Result bars;
            try {
                List<String> names = new ArrayList<>(e.getValue().stream().map(Position::symbol).toList());
                names.add(UniverseFilter.BTC);
                bars = m.bars().load(names, now);
            } catch (RuntimeException ex) {
                log.warn("V2D15 本轮跳过 {}：K 线获取失败 {}", e.getKey(), ex.getMessage());
                continue;
            }
            for (Position pos : guard.needDailyAtr(DepthVariantBook.BOOK, e.getValue())) {
                guard.provideDailyAtr(DepthVariantBook.BOOK, pos, com.trendpilot.monitor.LossGuard.dailyAtrPct(m, pos.symbol(), now));
            }
            for (Position pos : e.getValue()) {
                try {
                    if (only != null) m.depth().invalidate(pos.symbol());
                    OrderBook ob = m.depth().getCovering(pos.symbol(), com.trendpilot.job.DiscoveryJob.DEPTH_SPAN_PCT,
                            pos.costBasis().doubleValue() * 1.5);
                    if (ob == null || !ob.sane()) continue; // 盘口缺失或异常：本轮不判断
                    out.put(pos.symbol(), new Inputs(ob, m.directory().get(pos.symbol()), bars.bars().get(pos.symbol()),
                            bars.bars().get(UniverseFilter.BTC)));
                } catch (RuntimeException ex) {
                    log.debug("V2D15 {} 本轮缺数据：{}", pos.symbol(), ex.getMessage());
                }
            }
        }
        return out;
    }

    /** Monitor 每 5 分钟调用：与 V2 相同的退出规则，按真实盘口判断和成交。@return 本轮退出的标的 */
    public List<String> manage(String gen, Instant now) {
        return manage(gen, now, fetch(now));
    }

    /** 只用已抓好的输入做判断和记账（不联网，在组合锁内调用）。 */
    public List<String> manage(String gen, Instant now, Map<String, Inputs> inputs) {
        return manage(gen, now, inputs, Map.of());
    }

    /** peakHints：FastWatch 在两次检查之间看到的持续最高净利（同 V2 的快速确认）。 */
    public List<String> manage(String gen, Instant now, Map<String, Inputs> inputs, Map<String, java.math.BigDecimal> peakHints) {
        List<String> exits = new ArrayList<>();
        for (Position current : book.positions()) {
            Inputs in = inputs.get(current.symbol());
            if (in == null) continue;
            Position pos = com.trendpilot.variant.VariantRules.withPeakHint(current,
                    exitPolicy.depthPeakHint(current, peakHints.get(current.symbol()), in.book()));
            try {
                EarlySignal sig = (in.bars() == null || in.btc() == null) ? null : signals.compute(in.bars(), in.btc());
                long hour = sig == null ? -1 : in.bars().hourly().getLast().openTime();
                boolean fresh = sig != null && book.isNewObservation(pos.symbol(), hour);
                ExitDecision d = exitPolicy.evaluate(pos, in.info(), in.book(), sig, fresh);
                var lastHour = in.bars() == null || in.bars().hourly().isEmpty() ? null : in.bars().hourly().getLast();
                if (lastHour != null && in.info() != null && in.info().trading()) {
                    String g = guard.check(DepthVariantBook.BOOK, pos, d, lastHour.close(), lastHour.openTime(), now);
                    if (g != null) d = com.trendpilot.monitor.LossGuard.asExit(d, g);
                }
                if (fresh && !d.sell()) book.markObserved(pos.symbol(), hour);
                for (String note : d.notes()) {
                    if (!note.equals("PROTECTION_GAPPED")) book.note(pos, note, gen, now);
                }
                if (d.sell()) {
                    book.close(pos, d.fill(), d.netPnl(), d.reason(), gen, now);
                    exits.add(pos.symbol());
                } else {
                    book.update(d.updated(), d.netPnl(), now);
                }
            } catch (RuntimeException ex) {
                log.warn("V2D15 {} 本轮判断出错，跳过：{}", pos.symbol(), ex.toString());
            }
        }
        if (!exits.isEmpty()) log.info("V2D15 对照卖出 {} 个 {}：{}", exits.size(), gen, exits);
        return exits;
    }
}
