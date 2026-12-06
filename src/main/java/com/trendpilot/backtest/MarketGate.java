package com.trendpilot.backtest;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

/**
 * Market-wide "no new longs" switch (research 2026-12-06, backtest only).
 * Uses only UTC daily closes that are already complete at the review bar q.
 * <ul>
 *   <li>{@code btc-sma50}: BTC last daily close above its 50-day simple average.</li>
 *   <li>{@code breadth50:X}: at least X% of the day's pool (top 150 by volume, BTC excluded) closes above its own 50-day average.
 *       Coins with fewer than 50 daily closes are skipped; fewer than 20 usable coins = no value.</li>
 *   <li>{@code A&B} both, {@code A|B} either.</li>
 * </ul>
 * Missing data means the gate is closed (no new position), never an extra trade.
 */
public final class MarketGate {

    static final int LEN = 50;
    static final int MIN_COINS = 20;

    private final MarketData data;
    private final Map<String, double[]> daily = new HashMap<>();
    private final Map<Integer, Double> breadthByDay = new HashMap<>();

    public MarketGate(MarketData data) {
        this.data = data;
    }

    /** Index of the last UTC day fully closed at bar q (bar q itself is closed). */
    static int lastClosedDay(int q) {
        return (q + 1) / MarketData.DAY - 1;
    }

    /** Daily closes of one series: last available 15m close inside each UTC day, NaN when the day has no bar. */
    static double[] dailyCloses(Series s) {
        int days = s.size() / MarketData.DAY;
        double[] out = new double[days];
        for (int d = 0; d < days; d++) {
            out[d] = Double.NaN;
            for (int i = (d + 1) * MarketData.DAY - 1; i >= d * MarketData.DAY; i--) {
                if (s.has(i)) {
                    out[d] = s.close[i];
                    break;
                }
            }
        }
        return out;
    }

    /** +1 above, 0 at or below, -1 unknown (any of the 50 closes missing). */
    static int aboveSma(double[] closes, int day) {
        if (day < LEN - 1 || day >= closes.length) return -1;
        double sum = 0;
        for (int d = day - LEN + 1; d <= day; d++) {
            if (Double.isNaN(closes[d])) return -1;
            sum += closes[d];
        }
        return closes[day] > sum / LEN ? 1 : 0;
    }

    private synchronized double[] closes(String sym) {
        return daily.computeIfAbsent(sym, k -> {
            Series s = data.get(k);
            return s == null ? new double[0] : dailyCloses(s);
        });
    }

    public boolean btcAbove(int q) {
        return aboveSma(closes(MarketData.BTC), lastClosedDay(q)) == 1;
    }

    /** Share (%) of the pool above its own 50-day average at the last closed day; NaN when not enough coins. */
    public synchronized double breadth(int q) {
        int day = lastClosedDay(q);
        Double cached = breadthByDay.get(day);
        if (cached != null) return cached;
        List<String> pool = data.universe(q);
        int n = 0;
        int up = 0;
        for (String sym : pool) {
            if (sym.equals(MarketData.BTC)) continue;
            int a = aboveSma(closes(sym), day);
            if (a < 0) continue;
            n++;
            up += a;
        }
        double v = n < MIN_COINS ? Double.NaN : 100.0 * up / n;
        breadthByDay.put(day, v);
        return v;
    }

    public IntPredicate gate(String spec) {
        if (spec.contains("&")) {
            String[] p = spec.split("&", 2);
            IntPredicate a = gate(p[0]);
            IntPredicate b = gate(p[1]);
            return q -> a.test(q) && b.test(q);
        }
        if (spec.contains("|")) {
            String[] p = spec.split("\\|", 2);
            IntPredicate a = gate(p[0]);
            IntPredicate b = gate(p[1]);
            return q -> a.test(q) || b.test(q);
        }
        if (spec.equals("btc-sma50")) return this::btcAbove;
        if (spec.startsWith("breadth50:")) {
            double min = Double.parseDouble(spec.substring("breadth50:".length()));
            return q -> {
                double v = breadth(q);
                return !Double.isNaN(v) && v >= min;
            };
        }
        throw new IllegalArgumentException("unknown market gate: " + spec);
    }
}
