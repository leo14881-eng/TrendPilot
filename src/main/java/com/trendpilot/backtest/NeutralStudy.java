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
        /** K1 + 停手开关：调仓时可做池山寨 28 天涨幅中位数高于 BTC 28 天涨幅，这一周全部空仓（补登记）。 */
        K1_GATE,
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
            case K1_GATE -> "K1 + 山寨 28 天强于 BTC 时停手";
            case BTC_HOLD -> "参照：一直持有 BTC 20,000U";
            case BTC_MA50 -> "参照：BTC 50 日线上方持有 20,000U";
        };
    }

    /** 一次模拟的结果。 */
    static final class Result {
        final String name;
        double[] equityByHour;
        double pnl, pnlValid, pnlRecent, maxDd, fundingPnl, costPaid, longPnl, shortPnl;
        int trades, liquidations, stops;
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
        double qty, margin, avg;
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
        if (k == Kind.K1_GATE && altsStrong(el, q)) return t;
        switch (k) {
            case K1, K1_STOP, K1_GATE -> {
                Map<String, Double> v = new HashMap<>();
                for (String s : el) v.put(s, vol7d(s, q));
                shorts = tail(el, v, 0.2, true);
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
        return z.getHour() == 0 && z.getDayOfWeek() == DayOfWeek.MONDAY;
    }

    /** 可做池山寨 28 天涨幅中位数 > BTC 28 天涨幅。 */
    boolean altsStrong(List<String> el, int q) {
        List<Double> r = new ArrayList<>();
        for (String s : el) {
            double x = new FactorStudy.Ctx(data, s, q).ret(28 * MarketData.DAY);
            if (!Double.isNaN(x)) r.add(x);
        }
        double b = new FactorStudy.Ctx(data, MarketData.BTC, q).ret(28 * MarketData.DAY);
        if (r.size() < 10 || Double.isNaN(b)) return false;
        java.util.Collections.sort(r);
        return r.get(r.size() / 2) > b;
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
        int idx = 0;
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
                    boolean stop = k == Kind.K1_STOP && p0.qty < 0 && !Double.isNaN(p) && p >= p0.avg * 1.4;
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
            if (rebalanceHour(k, q)) {
                // 只用上一根已收盘的数据决定，这一根收盘价成交
                Map<String, Double> tgt = target(k, q - 1, random);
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
                    p0.margin = Math.abs(newQty) * p0.avg;
                    cash -= d * p + c;
                    r.costPaid += c;
                    r.trades++;
                    if (Math.abs(p0.qty * p) < 1) pos.remove(s);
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
                r.maxDd = Math.max(r.maxDd, peak - eq);
                if (z.getDayOfWeek() == DayOfWeek.MONDAY && z.getHour() == 0) {
                    if (weekStartT != 0) r.weekly.add(new double[]{weekStartT, eq - weekStartEq});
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
            if (k != Kind.BTC_HOLD && k != Kind.BTC_MA50) {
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
        b.append("\n### 尾部风险\n\n| 方案 | 空头单币最大浮亏 U | 止损次数 | 爆仓次数 | 最差一周 U |\n|---|---:|---:|---:|---:|\n");
        for (Result r : main.values()) {
            double worst = r.weekly.stream().mapToDouble(x -> x[1]).min().orElse(0);
            b.append(String.format(Locale.ROOT, "| %s | %,.0f | %d | %d | %,.0f |%n", r.name, r.worstCoinLoss, r.stops, r.liquidations, worst));
        }
        b.append("\n### 按年份（U）\n\n| 方案 | 2020 | 2021 | 2022 | 2023 | 2024 | 2025 | 2026 |\n|---|---:|---:|---:|---:|---:|---:|---:|\n").append(years);
        b.append("\n### 六种行情（U，按每小时盈亏归到当时的行情）\n\n| 方案 |");
        for (int g = 1; g < Regimes.NAMES.length; g++) b.append(' ').append(Regimes.NAMES[g]).append(" |");
        b.append("\n|---|");
        for (int g = 1; g < Regimes.NAMES.length; g++) b.append("---:|");
        b.append('\n').append(regs);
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
