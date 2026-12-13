package com.trendpilot.backtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * 2026-12-11 山寨多头重设计研究：不再预测"哪个山寨要涨"，改为利用两件 4 年数据里最稳定的事：
 * 山寨篮子长期跑输 BTC、高波动山寨跑输低波动山寨（因子检验 2026-10-15）。全部用永续合约做市场中性（多空同金额），
 * 每周一 00:15 UTC 调仓，逐小时盯市，逐期计资金费（币安 U 本位结算记录）。价格用现货 15m 收盘代替永续价格。
 * <p>
 * 规则在看结果前登记在 docs/策略对比记录/2026-12-11-山寨多头重设计.md，这里只实现，不调参。
 */
public final class NeutralStudy {

    /** 每条腿的名义金额（U），多空各一条，合计 20,000U 等于硬顶。 */
    static final double LEG = 10_000;
    /** 永续 taker 手续费（Bybit 0.055%，单边）。 */
    static final double FEE = 0.00055;
    static final int POOL = 100;
    static final double MIN_VOL = Costs.THIN_VOLUME;
    static final int SEEDS = 50;

    enum Kind {
        /** 多 BTC / 空 7 天小时波动最高的 20% 山寨。 */
        K1,
        /** 多 BTC / 空成交额前 30 的山寨（等权）。 */
        K2,
        /** 多低波动 20% / 空高波动 20%（都在山寨里）。 */
        K3,
        /** 多 7 天平均资金费最低 20% / 空最高 20%。 */
        K4,
        /** K1 + 单币止损：空头的币从开仓均价涨 40% 就平掉，到下周一再按规则开（2026-12-11 压力测试补登记）。 */
        K1_STOP,
        /** K1 + 单币涨 25% 止损。 */
        K1_STOP25,
        /** K1 + 空头腿整体止损：本周空头腿亏到 1,000U（腿的 10%）就全部平掉，到下周一再开。 */
        K1_LEGSTOP,
        /** K1 + 山寨季开关 G28：每天检查，可做池山寨 28 天涨幅中位数高于 BTC 28 天涨幅就全部平仓、不开新仓。 */
        K1_GATE,
        /** K1 + 山寨季开关 G14：同上，用 14 天。 */
        K1_GATE14,
        /** K1 + 山寨季开关 B60：可做池里收盘在 50 日均线上方的山寨 ≥ 60%。 */
        K1_BREADTH,
        /** K1 + 单币 25% 止损 + 空头腿 1,000U 止损 + G28 开关。 */
        K1_SAFE,
        /** K1 + 40% 止损，空头只取波动最高的 10 / 15 / 30 个（小资金版比较，金额按 10,000U 一条腿算，报告里折算）。 */
        K1_N10, K1_N15, K1_N30,
        /** K1 + 单币 25% 止损 + 山寨季开关 B60（压力测试后补登记的组合）。 */
        K1_S25B60,
        /** 低杠杆、不止损（2026-12-13 用户"只要不爆仓就行"）：保证金 = 名义 ÷ 杠杆，亏损到保证金才爆仓；
         *  L2 = 2 倍（涨 50% 爆），L05 = 0.5 倍（涨 200% 爆），L033 = 1/3 倍（涨 300% 爆）；
         *  后缀 _4W / _12W = 每 4 / 12 周才调仓一次（中间不补仓、不减仓，长期拿着）。 */
        K1_L2, K1_L05, K1_L033, K1_L1_4W, K1_L05_4W, K1_L05_12W, K1_L033_12W,
        /** 账本熔断（2026-12-13 用户怕山寨季伤本金）：从上次高点（或恢复时）亏到本金 20,000U 的 15% / 20% / 25% 就全部平仓，
         *  停 4 周再按规则开，恢复时高点重新算。K1S_* = 25% 止损；K1B_* = 25% 止损 + B60 开关；K1S_4W = 25% 止损、每 4 周调仓。 */
        K1S_DD15, K1S_DD20, K1S_DD25, K1B_DD15, K1B_DD20, K1B_DD25, K1S_4W,
        /** 参照：只多 BTC（20,000U，不调仓）。 */
        BTC_HOLD,
        /** 参照：BTC 日收盘在 50 日均线上方才持有 20,000U，否则空仓（每天 00:15 判断）。 */
        BTC_MA50
    }

    static String title(Kind k) {
        return switch (k) {
            case K1 -> "K1 多 BTC / 空高波动山寨（前 20%）";
            case K2 -> "K2 多 BTC / 空成交额前 30 山寨";
            case K3 -> "K3 多低波动山寨 / 空高波动山寨（各 20%）";
            case K4 -> "K4 多低资金费 / 空高资金费（各 20%）";
            case K1_STOP -> "K1 + 单币涨 40% 止损";
            case K1_GATE -> "K1 + 开关 G28（山寨 28 天强于 BTC 就停）";
            case K1_STOP25 -> "K1 + 单币涨 25% 止损";
            case K1_LEGSTOP -> "K1 + 空头腿本周亏 1,000U 全平";
            case K1_GATE14 -> "K1 + 开关 G14（山寨 14 天强于 BTC 就停）";
            case K1_BREADTH -> "K1 + 开关 B60（≥60% 山寨在 50 日线上就停）";
            case K1_SAFE -> "K1 + 25% 止损 + 腿止损 + G28";
            case K1_N10 -> "K1 + 40% 止损，空 10 个";
            case K1_S25B60 -> "K1 + 25% 止损 + 开关 B60";
            case K1_L2 -> "K1 不止损，空头 2 倍杠杆，每周调仓";
            case K1_L05 -> "K1 不止损，空头 0.5 倍杠杆，每周调仓";
            case K1_L033 -> "K1 不止损，空头 1/3 倍杠杆，每周调仓";
            case K1_L1_4W -> "K1 不止损，1 倍，每 4 周调仓";
            case K1_L05_4W -> "K1 不止损，0.5 倍，每 4 周调仓";
            case K1_L05_12W -> "K1 不止损，0.5 倍，每 12 周调仓";
            case K1_L033_12W -> "K1 不止损，1/3 倍，每 12 周调仓";
            case K1S_DD15 -> "K1S（25% 止损）+ 亏 15% 熔断";
            case K1S_DD20 -> "K1S（25% 止损）+ 亏 20% 熔断";
            case K1S_DD25 -> "K1S（25% 止损）+ 亏 25% 熔断";
            case K1B_DD15 -> "K1（止损+B60）+ 亏 15% 熔断";
            case K1B_DD20 -> "K1（止损+B60）+ 亏 20% 熔断";
            case K1B_DD25 -> "K1（止损+B60）+ 亏 25% 熔断";
            case K1S_4W -> "K1S（25% 止损），每 4 周调仓";
            case K1_N15 -> "K1 + 40% 止损，空 15 个";
            case K1_N30 -> "K1 + 40% 止损，空 30 个";
            case BTC_HOLD -> "参照：一直持有 BTC 20,000U";
            case BTC_MA50 -> "参照：BTC 50 日线上方持有 20,000U";
        };
    }

    /** 一次模拟的结果。 */
    static final class Result {
        final String name;
        double[] equityByHour;
        double pnl, pnlValid, pnlRecent, maxDd, fundingPnl, costPaid, longPnl, shortPnl;
        int trades, liquidations, stops, legStops, gateExits, breakerExits;
        double worstCoinLoss;
        final Map<Integer, Double> byYear = new java.util.TreeMap<>();
        final double[] byRegime = new double[Regimes.NAMES.length];
        final List<double[]> weekly = new ArrayList<>();
        final List<String> log = new ArrayList<>();

        Result(String name) {
            this.name = name;
        }
    }

    private final MarketData data;
    private final FuturesData fd;
    private final Regimes regimes;
    private final int fromQ, splitQ, recentQ, endQ;

    public NeutralStudy(MarketData data, FuturesData fd, Regimes regimes, int fromQ, int splitQ, int recentQ, int endQ) {
        this.data = data;
        this.fd = fd;
        this.regimes = regimes;
        this.fromQ = fromQ;
        this.splitQ = splitQ;
        this.recentQ = recentQ;
        this.endQ = endQ;
    }

    /** 持仓：数量（正 = 多，负 = 空）、开仓名义（爆仓判断用）、开仓均价。 */
    private static final class Pos {
        double qty, margin, avg, ref;
    }

    /** q 时（第 q 根收盘）可做的山寨：池内前 100、不含 BTC/ETH、有永续、现货满 30 天、24h 成交额 ≥ 3M。 */
    List<String> eligible(int q) {
        List<String> out = new ArrayList<>();
        List<String> uni = data.universe(q);
        for (int i = 0; i < uni.size() && i < POOL; i++) {
            String s = uni.get(i);
            if (s.equals(MarketData.ETH)) continue;
            Series x = data.get(s);
            if (x == null || !x.has(q) || x.firstIndex() < 0 || q - x.firstIndex() < 30 * MarketData.DAY) continue;
            if (x.volume(q, MarketData.DAY) < MIN_VOL) continue;
            if (Double.isNaN(funding(s, q / 4))) continue;
            out.add(s);
        }
        return out;
    }

    private double funding(String s, int h) {
        FuturesData.Fut f = fd.get(s);
        return f == null || h < 0 || h >= f.funding.length ? Double.NaN : f.funding[h];
    }

    /** 最近 168 小时平均资金费率（%/期），缺一半以上为 NaN。 */
    double funding7d(String s, int h) {
        FuturesData.Fut f = fd.get(s);
        if (f == null) return Double.NaN;
        double sum = 0;
        int n = 0;
        for (int i = Math.max(0, h - 167); i <= h && i < f.funding.length; i++) {
            if (!Float.isNaN(f.funding[i])) {
                sum += f.funding[i];
                n++;
            }
        }
        return n < 84 ? Double.NaN : sum / n;
    }

    double vol7d(String s, int q) {
        return new FactorStudy.Ctx(data, s, q).vol(168);
    }

    /** 按 score 从小到大排序后取前 frac / 后 frac。 */
    static List<String> tail(List<String> syms, Map<String, Double> score, double frac, boolean top) {
        List<String> ok = new ArrayList<>();
        for (String s : syms) if (score.containsKey(s) && !Double.isNaN(score.get(s))) ok.add(s);
        ok.sort(Comparator.comparingDouble(score::get));
        int n = Math.max(1, (int) Math.round(ok.size() * frac));
        if (ok.size() < 10) return List.of();
        return top ? new ArrayList<>(ok.subList(ok.size() - n, ok.size())) : new ArrayList<>(ok.subList(0, n));
    }

    /** 目标组合：符号 → 名义（正多负空）。random 非空时同样大小的篮子随机挑（随机对照）。 */
    Map<String, Double> target(Kind k, int q, Random random) {
        Map<String, Double> t = new LinkedHashMap<>();
        if (k == Kind.BTC_HOLD) {
            t.put(MarketData.BTC, 2 * LEG);
            return t;
        }
        if (k == Kind.BTC_MA50) {
            if (FactorStudy.btcAboveMa(data.btc, q, 50)) t.put(MarketData.BTC, 2 * LEG);
            return t;
        }
        List<String> el = eligible(q);
        if (el.size() < 20) return t;
        List<String> longs = new ArrayList<>(), shorts = new ArrayList<>();
        if (gateOn(k, el, q)) return t;
        switch (k) {
            case K1, K1_STOP, K1_STOP25, K1_LEGSTOP, K1_GATE, K1_GATE14, K1_BREADTH, K1_SAFE, K1_N10, K1_N15, K1_N30, K1_S25B60,
                 K1_L2, K1_L05, K1_L033, K1_L1_4W, K1_L05_4W, K1_L05_12W, K1_L033_12W,
                 K1S_DD15, K1S_DD20, K1S_DD25, K1B_DD15, K1B_DD20, K1B_DD25, K1S_4W -> {
                Map<String, Double> v = new HashMap<>();
                for (String s : el) v.put(s, vol7d(s, q));
                int fixed = k == Kind.K1_N10 ? 10 : k == Kind.K1_N15 ? 15 : k == Kind.K1_N30 ? 30 : 0;
                shorts = tail(el, v, 0.2, true);
                if (fixed > 0) {
                    List<String> all = tail(el, v, 1.0, true);
                    shorts = all.size() < fixed ? List.of() : new ArrayList<>(all.subList(all.size() - fixed, all.size()));
                }
                longs = List.of(MarketData.BTC);
            }
            case K2 -> {
                shorts = new ArrayList<>(el.subList(0, Math.min(30, el.size())));
                longs = List.of(MarketData.BTC);
            }
            case K3 -> {
                Map<String, Double> v = new HashMap<>();
                for (String s : el) v.put(s, vol7d(s, q));
                shorts = tail(el, v, 0.2, true);
                longs = tail(el, v, 0.2, false);
            }
            case K4 -> {
                Map<String, Double> v = new HashMap<>();
                for (String s : el) v.put(s, funding7d(s, q / 4));
                shorts = tail(el, v, 0.2, true);
                longs = tail(el, v, 0.2, false);
            }
            default -> {
            }
        }
        if (shorts.isEmpty() || longs.isEmpty()) return t;
        if (random != null) {
            List<String> pool = new ArrayList<>(el);
            java.util.Collections.shuffle(pool, random);
            int ns = shorts.size();
            List<String> rs = new ArrayList<>(pool.subList(0, ns));
            if (!longs.contains(MarketData.BTC)) {
                longs = new ArrayList<>(pool.subList(ns, Math.min(pool.size(), ns + longs.size())));
            }
            shorts = rs;
        }
        for (String s : longs) t.merge(s, LEG / longs.size(), Double::sum);
        for (String s : shorts) t.merge(s, -LEG / shorts.size(), Double::sum);
        return t;
    }

    private boolean rebalanceHour(Kind k, int q) {
        ZonedDateTime z = Instant.ofEpochMilli(data.time(q)).atZone(ZoneOffset.UTC);
        if (z.getMinute() != 15 && q != firstTradeQ()) return false;
        if (k == Kind.BTC_HOLD) return q == firstTradeQ();
        if (k == Kind.BTC_MA50) return z.getHour() == 0;
        if (z.getHour() != 0 || z.getDayOfWeek() != DayOfWeek.MONDAY) return false;
        int n = rebalanceWeeks(k);
        if (n == 1) return true;
        // 从第一次能交易之后的第一个周一算起，每 n 周一次
        long d0 = Instant.ofEpochMilli(data.time(firstTradeQ())).atZone(ZoneOffset.UTC).toLocalDate()
                .with(java.time.temporal.TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY)).toEpochDay();
        long d = z.toLocalDate().toEpochDay();
        return d >= d0 && ((d - d0) / 7) % n == 0;
    }

    /** 账本熔断线（U，本金 20,000U 的百分比）；0 = 没有。 */
    static double breaker(Kind k) {
        return switch (k) {
            case K1S_DD15, K1B_DD15 -> 3000;
            case K1S_DD20, K1B_DD20 -> 4000;
            case K1S_DD25, K1B_DD25 -> 5000;
            default -> 0;
        };
    }

    static final long BREAKER_PAUSE_MS = 28L * 24 * 3600 * 1000;

    static int rebalanceWeeks(Kind k) {
        return switch (k) {
            case K1_L1_4W, K1_L05_4W, K1S_4W -> 4;
            case K1_L05_12W, K1_L033_12W -> 12;
            default -> 1;
        };
    }

    /** 空头杠杆：保证金 = 名义 ÷ 杠杆（默认 1 倍）。 */
    static double leverage(Kind k) {
        return switch (k) {
            case K1_L2 -> 2;
            case K1_L05, K1_L05_4W, K1_L05_12W -> 0.5;
            case K1_L033, K1_L033_12W -> 1.0 / 3;
            default -> 1;
        };
    }

    /** 0 = BTC 跌、篮子跌得少；1 = BTC 跌、篮子涨；2 = BTC 跌、篮子跌得更多；3 = BTC 涨或平。 */
    static int cls(double[] w) {
        if (!(w[2] < 0)) return 3;
        if (w[3] >= 0) return 1;
        return w[3] > w[2] ? 0 : 2;
    }

    static double stopPct(Kind k) {
        return switch (k) {
            case K1_STOP, K1_N10, K1_N15, K1_N30 -> 0.4;
            case K1_STOP25, K1_SAFE, K1_S25B60, K1S_DD15, K1S_DD20, K1S_DD25, K1B_DD15, K1B_DD20, K1B_DD25, K1S_4W -> 0.25;
            default -> 0;
        };
    }

    static double legStop(Kind k) {
        return k == Kind.K1_LEGSTOP || k == Kind.K1_SAFE ? 1000 : 0;
    }

    static boolean hasGate(Kind k) {
        return k == Kind.K1_GATE || k == Kind.K1_GATE14 || k == Kind.K1_BREADTH || k == Kind.K1_SAFE || k == Kind.K1_S25B60
                || k == Kind.K1B_DD15 || k == Kind.K1B_DD20 || k == Kind.K1B_DD25;
    }

    boolean gateOn(Kind k, List<String> el, int q) {
        return switch (k) {
            case K1_GATE, K1_SAFE -> altsStrong(el, q, 28);
            case K1_GATE14 -> altsStrong(el, q, 14);
            case K1_BREADTH, K1_S25B60, K1B_DD15, K1B_DD20, K1B_DD25 -> breadth50(el, q) >= 0.6;
            default -> false;
        };
    }

    /** 可做池里收盘在自己 50 日收盘均线上方的比例；不足 10 个币为 NaN。 */
    double breadth50(List<String> el, int q) {
        int n = 0, up = 0;
        for (String s : el) {
            Series x = data.get(s);
            double sum = 0;
            int k = 0;
            for (int d = 0; d < 50; d++) {
                double c = x.lastClose(q - d * MarketData.DAY, 8);
                if (!Double.isNaN(c)) {
                    sum += c;
                    k++;
                }
            }
            if (k < 40 || !x.has(q)) continue;
            n++;
            if (x.close[q] > sum / k) up++;
        }
        return n < 10 ? Double.NaN : (double) up / n;
    }

    /** 可做池山寨 days 天涨幅中位数 > BTC 同期涨幅。 */
    boolean altsStrong(List<String> el, int q) {
        return altsStrong(el, q, 28);
    }

    boolean altsStrong(List<String> el, int q, int days) {
        double ex = altExcess(el, q, -days);
        return !Double.isNaN(ex) && ex > 0;
    }

    /** 山寨涨幅中位数 − BTC 涨幅（百分点）。days < 0 = 过去 |days| 天；days > 0 = 之后 days 天（只用于事后标注真山寨季）。 */
    double altExcess(List<String> el, int q, int days) {
        int n = Math.abs(days) * MarketData.DAY;
        int a = days < 0 ? q - n : q, b = days < 0 ? q : q + n;
        if (a < 0 || b >= data.size) return Double.NaN;
        List<Double> r = new ArrayList<>();
        for (String s : el) {
            Series x = data.get(s);
            double pa = x.lastClose(a, 8), pb = x.lastClose(b, 8);
            if (pa > 0 && pb > 0) r.add((pb / pa - 1) * 100);
        }
        double ba = data.btc.lastClose(a, 8), bb = data.btc.lastClose(b, 8);
        if (r.size() < 10 || !(ba > 0) || !(bb > 0)) return Double.NaN;
        java.util.Collections.sort(r);
        return r.get(r.size() / 2) - (bb / ba - 1) * 100;
    }

    /**
     * 开关的识别延迟和误判：事后标注"真山寨季日" = 这一天之后 28 天山寨中位数比 BTC 多涨 ≥ 10 个百分点（只用于评估，不参与交易）；
     * 相隔 ≤ 7 天的真山寨季日合成一段。延迟 = 开关在这段里（或开始前 14 天内）第一次打开的日期 − 这段开始日；没打开算漏报。
     * 误判 = 开关打开的一段（相隔 ≤ 3 天合并）里没有一天是真山寨季日。
     */
    String gateStats() {
        int days = (endQ - fromQ) / MarketData.DAY;
        boolean[] truth = new boolean[days];
        boolean[][] on = new boolean[3][days];
        Kind[] gs = {Kind.K1_GATE, Kind.K1_GATE14, Kind.K1_BREADTH};
        for (int d = 0; d < days; d++) {
            int q = fromQ + d * MarketData.DAY;
            List<String> el = eligible(q);
            if (el.size() < 20) continue;
            double fx = altExcess(el, q, 28);
            truth[d] = !Double.isNaN(fx) && fx >= 10;
            for (int g = 0; g < 3; g++) on[g][d] = gateOn(gs[g], el, q);
        }
        List<int[]> eps = runs(truth, 7);
        StringBuilder b = new StringBuilder("### 山寨季开关：识别延迟与误判\n\n");
        b.append("事后标注的真山寨季（之后 28 天山寨中位数比 BTC 多涨 ≥ 10 个百分点，相隔 ≤ 7 天合并）共 ").append(eps.size()).append(" 段：");
        for (int[] e : eps) b.append(day(e[0])).append("～").append(day(e[1])).append("；");
        b.append("\n\n| 开关 | 打开天数占比 | 打开段数 | 误判段数 | 识别到的真山寨季段 | 漏报 | 延迟天数（每段，负数 = 提前） |\n|---|---:|---:|---:|---:|---:|---|\n");
        for (int g = 0; g < 3; g++) {
            List<int[]> ons = runs(on[g], 3);
            int fa = 0;
            for (int[] o : ons) {
                boolean hit = false;
                for (int d = o[0]; d <= o[1]; d++) hit |= truth[d];
                if (!hit) fa++;
            }
            int hitN = 0, miss = 0;
            StringBuilder dl = new StringBuilder();
            for (int[] e : eps) {
                int first = -1;
                for (int d = Math.max(0, e[0] - 14); d <= e[1]; d++) if (on[g][d]) { first = d; break; }
                if (first < 0) { miss++; dl.append("漏 "); } else { hitN++; dl.append(first - e[0]).append(' '); }
            }
            long onDays = 0;
            for (boolean x : on[g]) if (x) onDays++;
            b.append(String.format(Locale.ROOT, "| %s | %d%% | %d | %d | %d | %d | %s |%n", title(gs[g]), onDays * 100 / Math.max(1, days), ons.size(), fa, hitN,
                    miss, dl.toString().trim()));
        }
        return b.append('\n').toString();
    }

    private String day(int d) {
        return Instant.ofEpochMilli(data.time(fromQ + d * MarketData.DAY)).atZone(ZoneOffset.UTC).toLocalDate().toString();
    }

    static List<int[]> runs(boolean[] v, int gap) {
        List<int[]> out = new ArrayList<>();
        int s = -1, last = -1;
        for (int i = 0; i < v.length; i++) {
            if (!v[i]) continue;
            if (s >= 0 && i - last <= gap + 1) { last = i; continue; }
            if (s >= 0) out.add(new int[]{s, last});
            s = i;
            last = i;
        }
        if (s >= 0) out.add(new int[]{s, last});
        return out;
    }

    private int firstTradeQ() {
        return fromQ + 1;
    }

    private double price(String s, int q) {
        Series x = data.get(s);
        return x == null ? Double.NaN : x.lastClose(q, MarketData.DAY);
    }

    private double vol24(String s, int q) {
        Series x = data.get(s);
        return x == null ? 0 : x.volume(q, MarketData.DAY);
    }

    /** 跑一个方案。costMult = 成本倍数（敏感度），random = 随机对照（null 为真实规则）。 */
    Result run(Kind k, double costMult, Random random, String name) {
        Result r = new Result(name);
        Map<String, Pos> pos = new LinkedHashMap<>();
        double cash = 0, peak = 0;
        int hours = (endQ - fromQ) / 4 + 1;
        r.equityByHour = new double[hours];
        double prevEq = 0, weekStartEq = 0;
        long weekStartT = 0;
        double weekBtc = Double.NaN;
        int idx = 0;
        double bkPeak = 0;
        long pausedUntil = Long.MIN_VALUE;
        boolean paused = false;
        // 逐 15m 推进（调仓在 :15 收盘；盯市和资金费按整点）
        for (int q = firstTradeQ(); q < endQ; q++) {
            ZonedDateTime z = Instant.ofEpochMilli(data.time(q)).atZone(ZoneOffset.UTC);
            int h = (int) ((data.time(q) - data.start) / Series.H);
            boolean hourMark = z.getMinute() == 0;
            if (hourMark) {
                // 资金费：结算时刻持仓，多付空收（费率为正时）
                // 参照方案持现货 BTC，不计资金费；K1～K4 全部用永续（BTC 多头腿也付资金费，偏保守）
                if (k != Kind.BTC_HOLD && k != Kind.BTC_MA50) for (Map.Entry<String, Pos> e : pos.entrySet()) {
                    FuturesData.Fut f = fd.get(e.getKey());
                    double rate = f == null || h >= f.settled.length ? Double.NaN : f.settled[h];
                    if (e.getKey().equals(MarketData.BTC)) rate = btcSettled(h);
                    if (Double.isNaN(rate)) continue;
                    double p = price(e.getKey(), q);
                    if (Double.isNaN(p)) continue;
                    double pay = e.getValue().qty * p * rate / 100;
                    cash -= pay;
                    r.fundingPnl -= pay;
                }
                // 下架：现货 1 天没数据，按最后收盘平仓；空头 1 倍逐仓爆仓（亏损 ≥ 保证金）
                for (var it = pos.entrySet().iterator(); it.hasNext(); ) {
                    var e = it.next();
                    Series x = data.get(e.getKey());
                    Pos p0 = e.getValue();
                    double p = price(e.getKey(), q);
                    boolean gone = x == null || x.lastIndex() < q - MarketData.DAY;
                    boolean liq = p0.qty < 0 && !Double.isNaN(p) && -p0.qty * (p - p0.avg) >= p0.margin;
                    if (p0.qty < 0 && !Double.isNaN(p)) r.worstCoinLoss = Math.max(r.worstCoinLoss, -p0.qty * (p - p0.avg));
                    boolean stop = stopPct(k) > 0 && p0.qty < 0 && !Double.isNaN(p) && p >= p0.avg * (1 + stopPct(k));
                    if (stop && !liq) r.stops++;
                    if (gone || liq || stop) {
                        double px = gone ? x == null ? p0.avg : x.lastClose(x.lastIndex(), 1) : p;
                        double c = Math.abs(p0.qty) * px * (FEE + Costs.impact(vol24(e.getKey(), q), Math.abs(p0.qty) * px)) * costMult;
                        double legPnl = p0.qty * (px - p0.avg);
                        if (p0.qty > 0) r.longPnl += legPnl; else r.shortPnl += legPnl;
                        cash += p0.qty * px - c;
                        r.costPaid += c;
                        r.trades++;
                        if (liq) r.liquidations++;
                        it.remove();
                    }
                }
            }
            boolean flatten = false;
            if (hourMark && legStop(k) > 0 && !pos.isEmpty()) {
                double leg = 0;
                for (Map.Entry<String, Pos> e : pos.entrySet()) {
                    double p = price(e.getKey(), q);
                    if (e.getValue().qty < 0 && !Double.isNaN(p)) leg += e.getValue().qty * (p - e.getValue().ref);
                }
                if (leg <= -legStop(k)) {
                    flatten = true;
                    r.legStops++;
                }
            }
            if (!flatten && !paused && hourMark && breaker(k) > 0 && !pos.isEmpty() && bkPeak - prevEq >= breaker(k)) {
                flatten = true;
                paused = true;
                pausedUntil = data.time(q) + BREAKER_PAUSE_MS;
                r.breakerExits++;
            }
            if (!flatten && hasGate(k) && !pos.isEmpty() && z.getHour() == 0 && z.getMinute() == 15 && !rebalanceHour(k, q)
                    && gateOn(k, eligible(q - 1), q - 1)) {
                flatten = true;
                r.gateExits++;
            }
            if (rebalanceHour(k, q) || flatten) {
                // 只用上一根已收盘的数据决定，这一根收盘价成交
                if (paused && !flatten && data.time(q) >= pausedUntil) {
                    paused = false;
                    bkPeak = prevEq; // 恢复：高点从现在重新算
                }
                Map<String, Double> tgt = flatten || paused ? new HashMap<>() : target(k, q - 1, random);
                if (k == Kind.BTC_MA50 && tgt.containsKey(MarketData.BTC) && pos.containsKey(MarketData.BTC)) tgt = null;
                java.util.Set<String> all = new java.util.LinkedHashSet<>();
                if (tgt != null) {
                    all.addAll(pos.keySet());
                    all.addAll(tgt.keySet());
                }
                for (String s : all) {
                    double p = price(s, q);
                    if (Double.isNaN(p) || p <= 0) continue;
                    Pos p0 = pos.computeIfAbsent(s, x -> new Pos());
                    double want = tgt.getOrDefault(s, 0.0) / p;
                    double d = want - p0.qty;
                    if (Math.abs(d * p) < 1) {
                        if (p0.qty == 0) pos.remove(s);
                        continue;
                    }
                    double c = Math.abs(d) * p * (FEE + Costs.impact(vol24(s, q), Math.abs(d) * p)) * costMult;
                    // 已实现部分记到多/空腿
                    if (p0.qty != 0 && Math.signum(d) != Math.signum(p0.qty)) {
                        double closed = Math.min(Math.abs(d), Math.abs(p0.qty)) * Math.signum(p0.qty);
                        double legPnl = closed * (p - p0.avg);
                        if (p0.qty > 0) r.longPnl += legPnl; else r.shortPnl += legPnl;
                    }
                    double newQty = p0.qty + d;
                    if (p0.qty == 0 || Math.signum(newQty) != Math.signum(p0.qty)) {
                        p0.avg = p; // 新开或反手
                    } else if (Math.abs(newQty) > Math.abs(p0.qty)) {
                        p0.avg = (p0.qty * p0.avg + d * p) / newQty; // 加仓
                    }
                    p0.qty = newQty;
                    p0.margin = Math.abs(newQty) * p0.avg / leverage(k);
                    cash -= d * p + c;
                    r.costPaid += c;
                    r.trades++;
                    if (Math.abs(p0.qty * p) < 1) pos.remove(s);
                }
                for (Map.Entry<String, Pos> e : pos.entrySet()) {
                    double p = price(e.getKey(), q);
                    if (!Double.isNaN(p)) e.getValue().ref = p;
                }
            }
            if (hourMark) {
                double eq = cash;
                for (Map.Entry<String, Pos> e : pos.entrySet()) {
                    double p = price(e.getKey(), q);
                    eq += e.getValue().qty * (Double.isNaN(p) ? e.getValue().avg : p);
                }
                if (idx < r.equityByHour.length) r.equityByHour[idx++] = eq;
                double dlt = eq - prevEq;
                prevEq = eq;
                r.byYear.merge(z.getYear(), dlt, Double::sum);
                r.byRegime[regimes.at(q)] += dlt;
                if (q >= splitQ) r.pnlValid += dlt;
                if (q >= recentQ) r.pnlRecent += dlt;
                peak = Math.max(peak, eq);
                if (!paused) bkPeak = Math.max(bkPeak, eq);
                r.maxDd = Math.max(r.maxDd, peak - eq);
                if (z.getDayOfWeek() == DayOfWeek.MONDAY && z.getHour() == 0) {
                    double bNow = data.btc.lastClose(q, 8);
                    double bsum = 0;
                    int bn = 0;
                    for (Map.Entry<String, Pos> e : pos.entrySet()) {
                        double p = price(e.getKey(), q);
                        if (e.getValue().qty < 0 && !Double.isNaN(p) && e.getValue().ref > 0) {
                            bsum += p / e.getValue().ref - 1;
                            bn++;
                        }
                    }
                    if (weekStartT != 0) r.weekly.add(new double[]{weekStartT, eq - weekStartEq, (bNow / weekBtc - 1) * 100,
                            bn == 0 ? Double.NaN : bsum / bn * 100});
                    weekBtc = bNow;
                    weekStartT = data.time(q);
                    weekStartEq = eq;
                }
                r.pnl = eq;
            }
        }
        // 未平仓的多空腿按最后价计入
        for (Map.Entry<String, Pos> e : pos.entrySet()) {
            double p = price(e.getKey(), endQ - 1);
            if (Double.isNaN(p)) continue;
            double legPnl = e.getValue().qty * (p - e.getValue().avg);
            if (e.getValue().qty > 0) r.longPnl += legPnl; else r.shortPnl += legPnl;
        }
        r.equityByHour = Arrays.copyOf(r.equityByHour, idx);
        return r;
    }

    private double btcSettled(int h) {
        FuturesData.Fut f = fd.get(MarketData.BTC);
        return f == null || h >= f.settled.length ? Double.NaN : f.settled[h];
    }

    /** 每周盈亏均值与 95% 区间。 */
    static double[] weeklyCi(Result r) {
        return FactorStudy.ci(r.weekly.stream().mapToDouble(w -> w[1]).toArray());
    }

    public String runAll(Path outDir) throws IOException {
        StringBuilder b = new StringBuilder();
        b.append("## 市场中性候选（每周一 00:15 UTC 调仓，多空各 10,000U，永续 1 倍，逐期计资金费）\n\n");
        b.append("成本：手续费单边 0.055% + 冲击（按现货 24h 成交额分档）；价格用现货收盘代替永续。随机对照：同一天同一可做池，篮子换成随机挑的同样数量的币，")
                .append(SEEDS).append(" 个种子。\n\n");
        b.append("| 方案 | 全期 U | 验证期 U | 2026-10-01 起 U | 最大回撤 U | 每周 U（95% 区间） | 多头腿价格 U | 空头腿价格 U | 资金费 U | 成本 U | 成本×2 全期 U | 随机对照全期 均值 / 95 分位 | 好于随机的比例 | 爆仓次数 |\n");
        b.append("|---|---:|---:|---:|---:|---|---:|---:|---:|---:|---:|---|---:|---:|\n");
        Map<Kind, Result> main = new LinkedHashMap<>();
        StringBuilder years = new StringBuilder(), regs = new StringBuilder();
        for (Kind k : Kind.values()) {
            Result r = run(k, 1, null, title(k));
            main.put(k, r);
            Result r2 = run(k, 2, null, title(k) + "（成本×2）");
            String rnd = "—";
            String beat = "—";
            if (k == Kind.K1 || k == Kind.K2 || k == Kind.K3 || k == Kind.K4) {
                double[] tot = new double[SEEDS];
                for (int i = 0; i < SEEDS; i++) tot[i] = run(k, 1, new Random(1000 + i), "rnd").pnl;
                double[] sorted = tot.clone();
                Arrays.sort(sorted);
                double mean = Arrays.stream(tot).average().orElse(0);
                rnd = String.format(Locale.ROOT, "%,.0f / %,.0f", mean, sorted[(int) Math.floor(0.95 * (SEEDS - 1))]);
                long better = Arrays.stream(tot).filter(x -> r.pnl > x).count();
                beat = String.format(Locale.ROOT, "%d%%", better * 100 / SEEDS);
            }
            double[] w = weeklyCi(r);
            b.append(String.format(Locale.ROOT, "| %s | %,.0f | %,.0f | %,.0f | %,.0f | %.0f（%.0f ～ %.0f） | %,.0f | %,.0f | %,.0f | %,.0f | %,.0f | %s | %s | %d |%n",
                    r.name, r.pnl, r.pnlValid, r.pnlRecent, r.maxDd, w[0], w[1], w[2], r.longPnl, r.shortPnl, r.fundingPnl, r.costPaid, r2.pnl, rnd, beat,
                    r.liquidations));
            years.append("| ").append(r.name).append(" |");
            for (int y = 2020; y <= 2026; y++) years.append(String.format(Locale.ROOT, " %,.0f |", r.byYear.getOrDefault(y, 0.0)));
            years.append('\n');
            regs.append("| ").append(r.name).append(" |");
            for (int g = 1; g < Regimes.NAMES.length; g++) regs.append(String.format(Locale.ROOT, " %,.0f |", r.byRegime[g]));
            regs.append('\n');
            writeEquity(outDir, k, r);
        }
        b.append("\n### 尾部风险\n\n| 方案 | 空头单币最大浮亏 U | 单币止损次数 | 腿止损次数 | 开关平仓次数 | 熔断次数 | 爆仓次数 | 最差一周 U |\n|---|---:|---:|---:|---:|---:|---:|---:|\n");
        for (Result r : main.values()) {
            double worst = r.weekly.stream().mapToDouble(x -> x[1]).min().orElse(0);
            b.append(String.format(Locale.ROOT, "| %s | %,.0f | %d | %d | %d | %d | %d | %,.0f |%n", r.name, r.worstCoinLoss, r.stops, r.legStops, r.gateExits,
                    r.breakerExits, r.liquidations, worst));
        }
        b.append("\n### 按年份（U）\n\n| 方案 | 2020 | 2021 | 2022 | 2023 | 2024 | 2025 | 2026 |\n|---|---:|---:|---:|---:|---:|---:|---:|\n").append(years);
        b.append("\n### 六种行情（U，按每小时盈亏归到当时的行情）\n\n| 方案 |");
        for (int g = 1; g < Regimes.NAMES.length; g++) b.append(' ').append(Regimes.NAMES[g]).append(" |");
        b.append("\n|---|");
        for (int g = 1; g < Regimes.NAMES.length; g++) b.append("---:|");
        b.append('\n').append(regs);
        b.append("\n### BTC 下跌周拆分（K1 持仓周；篮子 = 当周空头篮子平均涨跌）\n\n| 方案 | 情形 | 周数 | 占持仓周 | 合计 U | 每周均值 U | 最差一周 U | 最长连续亏损周 | 连续亏损最多 U |\n|---|---|---:|---:|---:|---:|---:|---:|---:|\n");
        for (Kind k : List.of(Kind.K1, Kind.K1_SAFE, Kind.K1_S25B60)) {
            Result r = main.get(k);
            if (r == null) continue;
            List<double[]> held = r.weekly.stream().filter(x -> !Double.isNaN(x[3])).toList();
            String[] names = {"BTC 跌、山寨也跌但跌得少", "BTC 跌、山寨涨", "BTC 跌、山寨跌得更多", "BTC 涨的周"};
            for (int c = 0; c < 4; c++) {
                final int cc = c;
                List<double[]> wk = held.stream().filter(x -> cls(x) == cc).toList();
                double sum = wk.stream().mapToDouble(x -> x[1]).sum();
                double worst = wk.stream().mapToDouble(x -> x[1]).min().orElse(0);
                int run = 0, best = 0;
                double runU = 0, bestU = 0;
                for (double[] x : held) {
                    if (cls(x) == cc && x[1] < 0) {
                        run++;
                        runU += x[1];
                        if (runU < bestU) bestU = runU;
                        best = Math.max(best, run);
                    } else {
                        run = 0;
                        runU = 0;
                    }
                }
                b.append(String.format(Locale.ROOT, "| %s | %s | %d | %d%% | %,.0f | %,.0f | %,.0f | %d | %,.0f |%n", title(k), names[c], wk.size(),
                        held.isEmpty() ? 0 : wk.size() * 100 / held.size(), sum, wk.isEmpty() ? 0 : sum / wk.size(), worst, best, bestU));
            }
        }
        b.append('\n').append(gateStats());
        b.append("\n### 每周盈亏分位（U）\n\n| 方案 | 周数 | 最差 | 5% | 中位 | 95% | 最好 | 赚钱周占比 |\n|---|---:|---:|---:|---:|---:|---:|---:|\n");
        for (Result r : main.values()) {
            double[] v = r.weekly.stream().mapToDouble(x -> x[1]).sorted().toArray();
            if (v.length == 0) continue;
            long pos = Arrays.stream(v).filter(x -> x > 0).count();
            b.append(String.format(Locale.ROOT, "| %s | %d | %,.0f | %,.0f | %,.0f | %,.0f | %,.0f | %d%% |%n", r.name, v.length, v[0], v[(int) (0.05 * (v.length - 1))],
                    v[(v.length - 1) / 2], v[(int) (0.95 * (v.length - 1))], v[v.length - 1], pos * 100 / v.length));
        }
        b.append('\n');
        return b.toString();
    }

    private void writeEquity(Path outDir, Kind k, Result r) throws IOException {
        StringBuilder s = new StringBuilder("week_start_utc,pnl_u\n");
        for (double[] w : r.weekly) s.append(Instant.ofEpochMilli((long) w[0])).append(',').append(String.format(Locale.ROOT, "%.2f", w[1])).append('\n');
        Files.writeString(outDir.resolve("neutral-" + k.name().toLowerCase(Locale.ROOT) + "-weekly.csv"), s.toString());
    }

    static int qOf(MarketData data, LocalDate d) {
        return (int) ((d.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() - data.start) / Series.Q);
    }
}
