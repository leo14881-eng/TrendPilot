package com.trendpilot.risk;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.trendpilot.market.BookTicker;
import com.trendpilot.market.Ticker24h;

class StableReferencesTest {

    private final Map<String, BookTicker> quotes = new HashMap<>();
    private final Map<String, Ticker24h> tickers = new HashMap<>();

    private void put(String symbol, double bid, double ask, double lastPrice, double volume) {
        quotes.put(symbol, new BookTicker(symbol, bid, ask));
        tickers.put(symbol, new Ticker24h(symbol, lastPrice, 0, volume));
    }

    @Test
    void healthyReferencesAreUsed() {
        put("USDCUSDT", 0.9999, 1.0000, 1.0, 5e8);
        put("FDUSDUSDT", 0.9990, 0.9991, 0.999, 2e7);
        StableReferences.Result r = StableReferences.evaluate(quotes, tickers);
        assertThat(r.deviationPct()).isBetween(0.08, 0.1);
        assertThat(r.refs()).allMatch(StableReferences.Ref::usable);
        assertThat(r.summary()).contains("USDCUSDT 0.005% OK").contains("FDUSDUSDT 0.095% OK");
    }

    @Test
    void realUsdcDepegIsStillBlocked() {
        put("USDCUSDT", 0.9939, 0.9941, 0.994, 5e8); // 偏离 0.6%
        put("FDUSDUSDT", 0.9999, 1.0000, 1.0, 2e7);
        StableReferences.Result r = StableReferences.evaluate(quotes, tickers);
        assertThat(r.deviationPct()).isGreaterThan(0.5);
        assertThat(blocked(r)).isTrue();
    }

    @Test
    void usdcDepegWithWideSpreadStillBlocksAsMissingEvidence() {
        put("USDCUSDT", 0.990, 0.996, 0.993, 5e8); // 价差约 60 bps
        StableReferences.Result r = StableReferences.evaluate(quotes, tickers);
        assertThat(r.deviationPct()).isNaN();
        assertThat(blocked(r)).isTrue();
    }

    @Test
    void illiquidOrStaleFdusdDoesNotRaiseFalseAlarm() {
        put("USDCUSDT", 0.9999, 1.0000, 1.0, 5e8);
        // 最新成交价很旧（0.98），盘口价差大
        put("FDUSDUSDT", 0.9850, 0.9990, 0.98, 2e7);
        StableReferences.Result wide = StableReferences.evaluate(quotes, tickers);
        assertThat(wide.deviationPct()).isLessThan(0.01);
        assertThat(wide.refs().get(1).status()).isEqualTo("WIDE_SPREAD");
        assertThat(blocked(wide)).isFalse();

        // 价差正常但成交额很小：也不参与判断
        put("FDUSDUSDT", 0.9930, 0.9931, 0.993, 30_000);
        StableReferences.Result thin = StableReferences.evaluate(quotes, tickers);
        assertThat(thin.refs().get(1).status()).isEqualTo("THIN");
        assertThat(blocked(thin)).isFalse();

        // 交易对已下架（没有报价）
        quotes.remove("FDUSDUSDT");
        tickers.remove("FDUSDUSDT");
        StableReferences.Result gone = StableReferences.evaluate(quotes, tickers);
        assertThat(gone.refs().get(1).status()).isEqualTo("NO_QUOTE");
        assertThat(blocked(gone)).isFalse();
    }

    @Test
    void liquidFdusdDepegStillCounts() {
        put("USDCUSDT", 0.9999, 1.0000, 1.0, 5e8);
        put("FDUSDUSDT", 0.9930, 0.9931, 0.993, 2e7);
        assertThat(blocked(StableReferences.evaluate(quotes, tickers))).isTrue();
    }

    @Test
    void missingUsdcIsMissingEvidence() {
        put("FDUSDUSDT", 0.9999, 1.0000, 1.0, 2e7);
        assertThat(StableReferences.evaluate(quotes, tickers).deviationPct()).isNaN();
        put("USDCUSDT", 0.9999, 1.0000, 1.0, 1_000); // 成交额不足
        assertThat(StableReferences.evaluate(quotes, tickers).deviationPct()).isNaN();
    }

    /** 和 SystemRiskAssessor 同一口径：NaN = 证据缺失（不开新仓），超过 0.5% = 脱钩。 */
    private static boolean blocked(StableReferences.Result r) {
        return Double.isNaN(r.deviationPct()) || r.deviationPct() > 0.5;
    }
}
