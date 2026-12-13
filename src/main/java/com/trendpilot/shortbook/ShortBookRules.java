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
    /** K1 市场中性（2026-12-11）：多 BTC 永续 / 空 7 天波动最高的 20% 山寨永续，每周一调仓；K1R = 空头篮子换成随机挑的同样数量。 */
    public static final String K1 = "K1";
    public static final String K1_RANDOM = "K1R";
    /** K1S（2026-12-13 用户同意并排对比）：和 K1 同样选币、同样 25% 止损，但没有山寨季开关。 */
    public static final String K1_STOP_ONLY = "K1S";
    public static final List<String> BOOKS = List.of(U1, U1_RANDOM, N3, N3_RANDOM, K1, K1_RANDOM, K1_STOP_ONLY);

    /** K1 每条腿的名义（多空各 10,000U，合计 = 资金 20,000U，1 倍）。 */
    public static final double K1_LEG = 10_000;
    /** 可做池：前一天（UTC）成交额前 100 的 USDT 永续。 */
    public static final int K1_POOL = 100;
    /** 预筛：按 24h 成交额先取前 150，再用小时线算准确的前一天成交额。 */
    public static final int K1_PREFILTER = 150;
    public static final double K1_MIN_TURNOVER = 3_000_000;
    public static final int K1_MIN_AGE_DAYS = 30;
    public static final double K1_SHORT_FRAC = 0.2;
    /** 至少这么多币有 7 天波动数据才开这一周（否则缺数据不动作）。 */
    public static final int K1_MIN_ELIGIBLE = 50;
    public static final int K1_HOLD_DAYS = 7;
    public static final String K1_LONG = "BTCUSDT";
    /** K1 空单单币止损：开仓后日线最高价 ≥ 开仓价 × 1.25（2026-12-11 压力测试后加入）。 */
    public static final double K1_STOP_PCT = 0.25;
    /** 单个空头币最多 500U（本金 20,000U 的 2.5%）；逐仓 1 倍，一个币最坏亏掉自己这 500U。 */
    public static final double K1_MAX_SHORT_EACH = 500;
    /** K1 / K1S 账本熔断（2026-12-13 用户：怕山寨季伤本金，回撤不能超过本金 50%）：从高点亏到 4,000U（本金 20%）
     *  就全部按最新估值平仓、停 4 周，恢复时高点从当时重新算。回测 2020-22 最大回撤 8,469 → 7,168U，2022-26 利润 25,552 → 23,094U。 */
    public static final double K1_BREAKER_U = 4_000;
    public static final java.time.Duration K1_BREAKER_PAUSE = java.time.Duration.ofDays(28);
    /** 硬底线：账本累计亏到本金 40%（8,000U）就全部平仓、永久停（代替 25% 停开新仓），离用户的 50% 上限留余量。 */
    public static final double K1_HARD_STOP_U = 8_000;

    /** K1 山寨季开关 B60：可做池里日收盘在自己 50 日均线上方的山寨占比 ≥ 60% 就全部平仓、不开新仓（用户 2026-12-11"山寨季来的时候不开空"）。 */
    public static final double K1_GATE_BREADTH = 0.6;

    /** 收盘在 50 日收盘均线上方（升序日收盘，最后一个是最新已收盘日）；不足 40 天返回 null。 */
    public static Boolean aboveSma50(List<Double> closes) {
        if (closes.size() < 40) return null;
        int from = Math.max(0, closes.size() - 50);
        double sum = 0;
        for (int i = from; i < closes.size(); i++) sum += closes.get(i);
        return closes.get(closes.size() - 1) > sum / (closes.size() - from);
    }

    /** K1 族（都有 25% 单币止损）。 */
    public static boolean k1Book(String book) {
        return K1.equals(book) || K1_RANDOM.equals(book) || K1_STOP_ONLY.equals(book);
    }

    /** 受山寨季开关管的账本（K1S 不受）。 */
    public static boolean gatedBook(String book) {
        return K1.equals(book) || K1_RANDOM.equals(book);
    }
    /** 稳定币、黄金等不算山寨（只用于 K1 空头篮子）。 */
    public static final java.util.Set<String> K1_EXCLUDED_BASES = java.util.Set.of("USDC", "USDE", "FDUSD", "DAI", "TUSD", "USDD",
            "PYUSD", "RLUSD", "USD1", "USDP", "BUSD", "XAUT", "PAXG", "EUR", "USTC");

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

    /** 1 倍多单的净收益率（占名义）：价格收益 + 资金费（多头付为负）− 往返成本，封顶 −100%。 */
    public static double longNet(double entry, double exit, double fundingFrac) {
        double r = exit / entry - 1;
        return Math.max(r + fundingFrac - COST, -1.0);
    }

    /** K1 开仓日：每周日（UTC）收盘 = 周一 00:00。今天（UTC）是周一时返回昨天，否则 null。 */
    public static LocalDate k1EntryDayFor(LocalDate today) {
        return today.getDayOfWeek() == java.time.DayOfWeek.MONDAY ? today.minusDays(1) : null;
    }

    /** 小时收益率的标准差（%）；有效收益少于一半返回 NaN。closes 升序。 */
    public static double hourlyVol(List<Double> closes, int hours) {
        int n = closes.size();
        double sum = 0, sum2 = 0;
        int k = 0;
        for (int i = Math.max(1, n - hours); i < n; i++) {
            double a = closes.get(i - 1), b = closes.get(i);
            if (!(a > 0) || !(b > 0)) continue;
            double r = (b / a - 1) * 100;
            sum += r;
            sum2 += r * r;
            k++;
        }
        if (k < hours / 2) return Double.NaN;
        double m = sum / k;
        return Math.sqrt(Math.max(0, sum2 / k - m * m));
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
