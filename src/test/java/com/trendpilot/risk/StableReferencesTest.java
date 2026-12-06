package com.trendpilot.risk;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.trendpilot.market.BookTicker;
import com.trendpilot.market.Ticker24h;

/** 判断口径不变（最新成交价最大偏离）；盘口质量只记录、不参与判断。 */
class StableReferencesTest {

    private final Map<String, BookTicker> quotes = new HashMap<>();
    private final Map<String, Ticker24h> tickers = new HashMap<>();

    private void put(String symbol, double bid, double ask, double lastPrice, double volume) {
        quotes.put(symbol, new BookTicker(symbol, bid, ask));
        tickers.put(symbol, new Ticker24h(symbol, lastPrice, 0, volume));
    }

    @Test
    void healthyReferences() {
        put("USDCUSDT", 0.9999, 1.0000, 1.0001, 5e8);
        put("FDUSDUSDT", 0.9990, 0.9991, 0.999, 2e7);
        StableReferences.Result r = StableReferences.evaluate(quotes, tickers);
        assertThat(r.deviationPct()).isCloseTo(0.1, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(r.summary()).contains("USDCUSDT last=0.010% mid=0.005% OK").contains("FDUSDUSDT last=0.100% mid=0.095% OK");
    }

    @Test
    void realUsdcDepegBlocks() {
        put("USDCUSDT", 0.9939, 0.9941, 0.994, 5e8); // 偏离 0.6%
        put("FDUSDUSDT", 0.9999, 1.0000, 1.0, 2e7);
        assertThat(StableReferences.evaluate(quotes, tickers).deviationPct()).isGreaterThan(0.5);
    }

    @Test
    void fdusdDepegLikeDecember6StillBlocksAndIsShown() {
        put("USDCUSDT", 0.99915, 0.99920, 0.9992, 1.5e9);
        put("FDUSDUSDT", 0.99440, 0.99450, 0.9944, 2.5e7);
        StableReferences.Result r = StableReferences.evaluate(quotes, tickers);
        assertThat(r.deviationPct()).isGreaterThan(0.5);
        assertThat(r.summary()).contains("FDUSDUSDT last=0.560%").contains("OK spread_bps=1.0");
    }

    @Test
    void qualityIsRecordedButDoesNotChangeTheDecision() {
        put("USDCUSDT", 0.9999, 1.0000, 1.0, 5e8);
        put("FDUSDUSDT", 0.9850, 0.9990, 0.993, 30_000); // 价差大、成交额小：仍按最新成交价判断（口径不变）
        StableReferences.Result r = StableReferences.evaluate(quotes, tickers);
        assertThat(r.deviationPct()).isGreaterThan(0.5);
        assertThat(r.refs().get(1).status()).isEqualTo("WIDE_SPREAD");
    }

    @Test
    void noPricesIsMissingEvidence() {
        assertThat(StableReferences.evaluate(quotes, tickers).deviationPct()).isNaN();
        quotes.put("USDCUSDT", new BookTicker("USDCUSDT", 0.9999, 1.0));
        assertThat(StableReferences.evaluate(quotes, tickers).deviationPct()).isNaN(); // 只有盘口没有成交价：同原来，缺失
    }
}
