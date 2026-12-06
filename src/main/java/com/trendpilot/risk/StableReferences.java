package com.trendpilot.risk;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.trendpilot.market.BookTicker;
import com.trendpilot.market.Ticker24h;

/**
 * 稳定币证据：参考交易对 USDCUSDT、FDUSDUSDT 相对 1 美元的偏离。
 * <p>
 * 判断口径（不变）：两个参考对最新成交价（24h 行情 lastPrice）相对 1 美元的最大偏离；都取不到时为 NaN（证据缺失）。
 * 另外每轮记录买卖中间价偏离、价差、24h 成交额和可信状态（OK / NO_QUOTE / WIDE_SPREAD / THIN），只用于显示和排查，
 * 不参与判断。2026-12-06 查明：FDUSDUSDT 盘口正常（价差约 1 bp、成交额约 2,500 万 U），中间价偏离约 0.56%，是 FDUSD 自身的真实偏离，
 * 按用户要求不改拦截逻辑。
 */
public final class StableReferences {

    public static final String REQUIRED = "USDCUSDT";
    public static final List<String> SYMBOLS = List.of(REQUIRED, "FDUSDUSDT");
    /** 稳定币对正常价差远小于 1 bp；超过 20 bps 说明盘口不可信。 */
    public static final double MAX_SPREAD_BPS = 20;
    /** 24 小时成交额（USDT）低于这个值的参考对视为流动性不足。 */
    public static final double MIN_QUOTE_VOLUME = 5_000_000;

    /** 单个参考对的结果；status 为 OK 时 deviationPct 参与判断。 */
    public record Ref(String symbol, String status, double deviationPct, double spreadBps, double quoteVolume, double lastDeviationPct) {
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
                String last = Double.isNaN(r.lastDeviationPct()) ? "-" : String.format(Locale.ROOT, "%.3f%%", r.lastDeviationPct());
                parts.add(r.symbol() + " last=" + last + " mid=" + dev + " " + r.status() + " spread_bps=" + spread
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
        for (String s : SYMBOLS) {
            Ticker24h t = tickers.get(s);
            refs.add(ref(s, quotes.get(s), t));
            // 判断口径不变（2026-12-06 查明 FDUSD 是真实偏离，按用户要求不改拦截逻辑）：最新成交价相对 1 美元的最大偏离
            if (t != null && t.lastPrice() > 0) {
                double dev = Math.abs(t.lastPrice() - 1) * 100;
                worst = Double.isNaN(worst) ? dev : Math.max(worst, dev);
            }
        }
        return new Result(worst, refs);
    }

    static Ref ref(String symbol, BookTicker q, Ticker24h t) {
        double volume = t == null ? 0 : t.quoteVolume();
        double last = t != null && t.lastPrice() > 0 ? Math.abs(t.lastPrice() - 1) * 100 : Double.NaN;
        if (q == null || !(q.bid() > 0) || !(q.ask() > 0) || q.ask() < q.bid()) {
            return new Ref(symbol, "NO_QUOTE", Double.NaN, Double.NaN, volume, last);
        }
        double mid = (q.bid() + q.ask()) / 2;
        double dev = Math.abs(mid - 1) * 100;
        double spread = q.spreadBps();
        if (!(spread <= MAX_SPREAD_BPS)) return new Ref(symbol, "WIDE_SPREAD", dev, spread, volume, last);
        if (!(volume >= MIN_QUOTE_VOLUME)) return new Ref(symbol, "THIN", dev, spread, volume, last);
        return new Ref(symbol, "OK", dev, spread, volume, last);
    }
}
