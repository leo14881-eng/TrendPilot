package com.trendpilot.risk;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.trendpilot.market.BookTicker;
import com.trendpilot.market.Ticker24h;

/**
 * 稳定币证据：参考交易对相对 1 美元的偏离。
 *
 * <ul>
 *   <li>价格用全市场最优价（bookTicker）的买卖中间价，不用 24 小时行情的最新成交价（成交稀少的交易对成交价可能很旧）。</li>
 *   <li>参考对必须"可信"：有买卖价、价差不超过 {@link #MAX_SPREAD_BPS}、24 小时成交额不低于 {@link #MIN_QUOTE_VOLUME}。</li>
 *   <li>USDCUSDT 是必需参考：它不可信时整体视为证据缺失（不开新仓）；它偏离超线照常判脱钩。</li>
 *   <li>FDUSDUSDT 是可选参考：可信时参与判断，不可信（流动性差、价差大、没报价）时只记录、不参与，避免误报。</li>
 * </ul>
 */
public final class StableReferences {

    public static final String REQUIRED = "USDCUSDT";
    public static final List<String> SYMBOLS = List.of(REQUIRED, "FDUSDUSDT");
    /** 稳定币对正常价差远小于 1 bp；超过 20 bps 说明盘口不可信。 */
    public static final double MAX_SPREAD_BPS = 20;
    /** 24 小时成交额（USDT）低于这个值的参考对视为流动性不足。 */
    public static final double MIN_QUOTE_VOLUME = 5_000_000;

    /** 单个参考对的结果；status 为 OK 时 deviationPct 参与判断。 */
    public record Ref(String symbol, String status, double deviationPct, double spreadBps, double quoteVolume) {
        public boolean usable() {
            return "OK".equals(status);
        }
    }

    /** deviationPct 为参与判断的参考对中的最大偏离；必需参考不可信时为 NaN（证据缺失）。 */
    public record Result(double deviationPct, List<Ref> refs) {
        /** 写入 app_state / 状态摘要的一行，例如 "USDCUSDT 0.010% OK, FDUSDUSDT 0.850% THIN"。 */
        public String summary() {
            List<String> parts = new ArrayList<>();
            for (Ref r : refs) {
                String dev = Double.isNaN(r.deviationPct()) ? "-" : String.format(Locale.ROOT, "%.3f%%", r.deviationPct());
                String spread = Double.isNaN(r.spreadBps()) ? "-" : String.format(Locale.ROOT, "%.1f", r.spreadBps());
                parts.add(r.symbol() + " " + dev + " " + r.status() + " spread_bps=" + spread
                        + " vol=" + String.format(Locale.ROOT, "%.0f", r.quoteVolume()));
            }
            return String.join(", ", parts);
        }
    }

    private StableReferences() {
    }

    public static Result evaluate(Map<String, BookTicker> quotes, Map<String, Ticker24h> tickers) {
        List<Ref> refs = new ArrayList<>();
        double worst = Double.NaN;
        boolean requiredOk = false;
        for (String s : SYMBOLS) {
            Ref r = ref(s, quotes.get(s), tickers.get(s));
            refs.add(r);
            if (!r.usable()) continue;
            if (s.equals(REQUIRED)) requiredOk = true;
            worst = Double.isNaN(worst) ? r.deviationPct() : Math.max(worst, r.deviationPct());
        }
        return new Result(requiredOk ? worst : Double.NaN, refs);
    }

    static Ref ref(String symbol, BookTicker q, Ticker24h t) {
        double volume = t == null ? 0 : t.quoteVolume();
        if (q == null || !(q.bid() > 0) || !(q.ask() > 0) || q.ask() < q.bid()) {
            return new Ref(symbol, "NO_QUOTE", Double.NaN, Double.NaN, volume);
        }
        double mid = (q.bid() + q.ask()) / 2;
        double dev = Math.abs(mid - 1) * 100;
        double spread = q.spreadBps();
        if (!(spread <= MAX_SPREAD_BPS)) return new Ref(symbol, "WIDE_SPREAD", dev, spread, volume);
        if (!(volume >= MIN_QUOTE_VOLUME)) return new Ref(symbol, "THIN", dev, spread, volume);
        return new Ref(symbol, "OK", dev, spread, volume);
    }
}
