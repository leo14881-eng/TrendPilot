package com.trendpilot.shortbook;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 两个影子做空账本的固定规则（照 docs/策略对比记录/2026-12-01-发散思路.md 第一节登记的版本，不调参）。
 * <ul>
 * <li><b>U1</b> 代币解锁前做空：DefiLlama emissions 里单日 cliff 解锁量 ≥ 解锁前一天流通量 1% 的事件，
 *     解锁日 T 前 7 天（T−7）收盘开 1 倍空单，T 日收盘平仓。</li>
 * <li><b>N3</b> 做空新上线永续（事后补登记，只做前向验证）：上线第一根日线为第 0 天，第 1 天收盘开 1 倍空单，第 30 天收盘平仓。</li>
 * <li>每笔名义 1,000U（20,000U 的 5%），不加杠杆；资金费逐期计入（正费率空头收取）；
 *     成本 = Bybit 永续 taker 0.055%/边 + 滑点 0.1%/边（往返 0.31%）；单笔亏损封顶 −100%（1 倍逐仓）。</li>
 * <li>持有期间任何一根日线最高价 ≥ 开仓价 × 2（1 倍空单的理论爆仓线）按爆仓记账：亏掉全部名义。</li>
 * </ul>
 * "收盘"都是 Bybit USDT 永续的 UTC 日线收盘价。
 */
public final class ShortBookRules {

    private ShortBookRules() {
    }

    public static final String U1 = "U1";
    public static final String U1_RANDOM = "U1R";
    public static final String N3 = "N3";
    public static final String N3_RANDOM = "N3R";
    /** 主账本 → 随机基准账本（同样数量、同样持有期、随机挑币）。 */
    public static final Map<String, String> RANDOM_OF = Map.of(U1, U1_RANDOM, N3, N3_RANDOM);
    public static final List<String> BOOKS = List.of(U1, U1_RANDOM, N3, N3_RANDOM);

    public static final double CAPITAL = 20_000;
    public static final double NOTIONAL = 1_000;
    /** 往返成本：2 × (taker 0.055% + 滑点 0.1%)。 */
    public static final double COST = 2 * (0.00055 + 0.001);
    public static final double MIN_UNLOCK_FRAC = 0.01;
    public static final int U1_DAYS_BEFORE = 7;
    public static final int N3_ENTRY_K = 1;
    public static final int N3_EXIT_K = 30;
    /** 理论爆仓线：1 倍空单价格翻倍。 */
    public static final double LIQUIDATION_MULT = 2.0;
    /** 净值从高点回撤超过 25% 停开新仓（和影子变体同一口径）。 */
    public static final double DD_STOP = 0.25;
    /** 随机基准只挑上线满 60 天的老合约。 */
    public static final int RANDOM_MIN_AGE_DAYS = 60;
    /** U1 随机基准排除前后 14 天内有 ≥1% 解锁的币（研究的随机基准口径）。 */
    public static final int RANDOM_UNLOCK_GAP_DAYS = 14;

    static final long DAY_MS = 86_400_000L;

    public static LocalDate dayOf(long ms) {
        return LocalDate.ofEpochDay(Math.floorDiv(ms, DAY_MS));
    }

    public static LocalDate today(Instant now) {
        return now.atOffset(ZoneOffset.UTC).toLocalDate();
    }

    /** 某个 UTC 日开盘时刻（毫秒）。 */
    public static long startMs(LocalDate day) {
        return day.toEpochDay() * DAY_MS;
    }

    /** 某个 UTC 日收盘时刻 = 次日 00:00 UTC（毫秒）。 */
    public static long closeMs(LocalDate day) {
        return startMs(day.plusDays(1));
    }

    /** U1：解锁日 T 的开仓日（用这一天的收盘价开仓）。 */
    public static LocalDate u1EntryDay(LocalDate unlockDay) {
        return unlockDay.minusDays(U1_DAYS_BEFORE);
    }

    /** 今天（UTC）能开的 U1：解锁日 = 今天 + 6（昨天收盘 = T−7 收盘）。 */
    public static LocalDate u1UnlockDayEnterableOn(LocalDate today) {
        return today.minusDays(1).plusDays(U1_DAYS_BEFORE);
    }

    /** 1 倍空单的净收益率（占名义）：−价格收益 + 资金费 − 往返成本，封顶 −100%。 */
    public static double shortNet(double entry, double exit, double fundingFrac) {
        double r = exit / entry - 1;
        return Math.max(-r + fundingFrac - COST, -1.0);
    }

    public static boolean liquidated(double entry, double high) {
        return high >= entry * LIQUIDATION_MULT;
    }

    /** 研究脚本的币种排除：BTC、ETH 开头的合约不算新币（newperp_short.py）。 */
    public static boolean excludedBase(String symbol) {
        return symbol.startsWith("BTC") || symbol.startsWith("ETH");
    }

    /** 一个解锁日的 cliff 事件：解锁量、解锁前一天的流通量、占比。 */
    public record Cliff(LocalDate day, double tokens, double circBefore, double frac) {
    }

    /**
     * 从 DefiLlama `emissions/<协议>` 文件算每个 cliff 解锁日的占比（unlocks.py 原样）：
     * metadata.events 里 unlockType = cliff 的事件按 UTC 日加总 noOfTokens；
     * 流通量 = documentedData 各分类 unlocked 按日相加，取不晚于 T−1 的最后一天；流通量 ≤ 0 的跳过。
     */
    public static List<Cliff> cliffs(JsonNode protocol) {
        TreeMap<Long, Double> series = new TreeMap<>();
        for (JsonNode cat : protocol.path("documentedData").path("data")) {
            for (JsonNode pt : cat.path("data")) {
                if (!pt.has("timestamp")) continue;
                long day = Math.floorDiv((long) pt.path("timestamp").asDouble(), 86_400L);
                series.merge(day, pt.path("unlocked").asDouble(0), Double::sum);
            }
        }
        TreeMap<Long, Double> cliff = new TreeMap<>();
        for (JsonNode ev : protocol.path("metadata").path("events")) {
            if (!"cliff".equals(ev.path("unlockType").asText())) continue;
            long day = Math.floorDiv((long) ev.path("timestamp").asDouble(), 86_400L);
            double amt = 0;
            for (JsonNode n : ev.path("noOfTokens")) amt += n.asDouble(0);
            cliff.merge(day, amt, Double::sum);
        }
        List<Cliff> out = new ArrayList<>();
        if (series.isEmpty()) return out;
        for (var e : cliff.entrySet()) {
            var prev = series.floorEntry(e.getKey() - 1);
            if (prev == null || prev.getValue() <= 0) continue;
            out.add(new Cliff(LocalDate.ofEpochDay(e.getKey()), e.getValue(), prev.getValue(), e.getValue() / prev.getValue()));
        }
        return out;
    }
}
