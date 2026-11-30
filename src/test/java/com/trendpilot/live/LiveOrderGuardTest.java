package com.trendpilot.live;

import static com.trendpilot.live.LiveTestSupport.NOW;
import static com.trendpilot.live.LiveTestSupport.buy;
import static com.trendpilot.live.LiveTestSupport.d;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Map;

import org.junit.jupiter.api.Test;

class LiveOrderGuardTest {

    final LiveOrderGuard guard = new LiveOrderGuard(LiveTestSupport.enabledDryRun());

    /** 一切正常的账户情况。 */
    static GuardContext ok() {
        return new GuardContext(false, false, BigDecimal.ZERO, 0, BigDecimal.ZERO, Map.of("USDT", d("5000"), "BTC", d("0.01")),
                BigDecimal.ZERO, NOW.minusSeconds(60), NOW.minusSeconds(3600));
    }

    GuardDecision check(OrderIntent o, GuardContext c) {
        return guard.check(o, c, NOW);
    }

    @Test
    void passesWhenEverythingIsWithinLimits() {
        GuardDecision d = check(buy("s1", "0.01", "90000"), ok());
        assertThat(d.accepted()).as(d.reasonText()).isTrue();
        assertThat(d.reasons()).isEmpty();
    }

    @Test
    void killSwitchRejectsEverythingIncludingSells() {
        GuardContext c = new GuardContext(true, false, BigDecimal.ZERO, 0, BigDecimal.ZERO, ok().balances(), BigDecimal.ZERO,
                NOW, NOW);
        assertThat(check(buy("s1", "0.01", "90000"), c).reasonText()).contains("kill switch");
        OrderIntent sell = new OrderIntent("s2", "BTC-DAILY", "BYBIT", "BTCUSDT", Side.SELL, d("0.01"), d("90000"), d("90000"),
                NOW.minusSeconds(1));
        GuardDecision d = check(sell, c);
        assertThat(d.accepted()).isFalse();
        assertThat(d.reasonText()).contains("kill switch");
    }

    @Test
    void onlyWhitelistedBybitSpotUsdtPairs() {
        OrderIntent eth = new OrderIntent("s1", "BTC-DAILY", "BYBIT", "ETHUSDT", Side.BUY, d("0.1"), d("3000"), d("3000"), NOW);
        assertThat(check(eth, ok()).reasonText()).contains("交易对不在白名单");
        OrderIntent binance = new OrderIntent("s1", "BTC-DAILY", "BINANCE", "BTCUSDT", Side.BUY, d("0.01"), d("90000"), d("90000"), NOW);
        assertThat(check(binance, ok()).reasonText()).contains("交易所不在许可范围");
        OrderIntent usdc = new OrderIntent("s1", "BTC-DAILY", "BYBIT", "BTCUSDC", Side.BUY, d("0.01"), d("90000"), d("90000"), NOW);
        assertThat(check(usdc, ok()).accepted()).isFalse();
    }

    @Test
    void duplicateSignalIsRejected() {
        GuardContext c = new GuardContext(false, true, BigDecimal.ZERO, 0, BigDecimal.ZERO, ok().balances(), BigDecimal.ZERO,
                NOW.minusSeconds(60), NOW.minusSeconds(60));
        assertThat(check(buy("s1", "0.01", "90000"), c).reasonText()).contains("同一信号已经下过单");
    }

    @Test
    void orderSizeAndStrategyCapitalLimits() {
        assertThat(check(buy("s1", "0.02", "90000"), ok()).reasonText()).contains("单笔金额 1800.00 U 超过上限 1000.00 U");
        GuardContext nearlyFull = new GuardContext(false, false, d("4500"), 0, BigDecimal.ZERO, ok().balances(), BigDecimal.ZERO,
                NOW.minusSeconds(60), NOW.minusSeconds(60));
        assertThat(check(buy("s1", "0.01", "90000"), nearlyFull).reasonText()).contains("超过配置资金 5000.00 U");
        OrderIntent unknown = new OrderIntent("s1", "V6B", "BYBIT", "BTCUSDT", Side.BUY, d("0.01"), d("90000"), d("90000"), NOW);
        assertThat(check(unknown, ok()).reasonText()).contains("策略没有配置真钱资金：V6B");
    }

    @Test
    void insufficientBalanceIsRejected() {
        GuardContext poor = new GuardContext(false, false, BigDecimal.ZERO, 0, BigDecimal.ZERO, Map.of("USDT", d("500")),
                BigDecimal.ZERO, NOW.minusSeconds(60), NOW.minusSeconds(60));
        assertThat(check(buy("s1", "0.01", "90000"), poor).reasonText()).contains("USDT 余额不足");
        OrderIntent sell = new OrderIntent("s2", "BTC-DAILY", "BYBIT", "BTCUSDT", Side.SELL, d("0.01"), d("90000"), d("90000"), NOW);
        assertThat(check(sell, poor).reasonText()).contains("BTC 余额不足");
    }

    @Test
    void missingDataMeansNoAction() {
        GuardContext missing = new GuardContext(false, false, null, null, null, null, null, null, null);
        GuardDecision d = check(buy("s1", "0.01", "90000"), missing);
        assertThat(d.accepted()).isFalse();
        assertThat(d.reasons()).contains("余额数据缺失", "策略持仓数据缺失", "今日下单统计缺失", "账户净值数据缺失或过期，不开新仓");
        OrderIntent noQuote = new OrderIntent("s1", "BTC-DAILY", "BYBIT", "BTCUSDT", Side.BUY, d("0.01"), d("90000"), null, null);
        assertThat(check(noQuote, ok()).reasons()).contains("行情数据缺失");
        OrderIntent noQty = new OrderIntent("s1", "BTC-DAILY", "BYBIT", "BTCUSDT", Side.BUY, null, d("90000"), d("90000"), NOW);
        assertThat(check(noQty, ok()).reasons()).contains("数量或价格缺失");
        assertThat(guard.check(buy("s1", "0.01", "90000"), null, NOW).accepted()).isFalse();
    }

    @Test
    void staleQuoteIsRejected() {
        OrderIntent stale = new OrderIntent("s1", "BTC-DAILY", "BYBIT", "BTCUSDT", Side.BUY, d("0.01"), d("90000"), d("90000"),
                NOW.minusSeconds(31));
        assertThat(check(stale, ok()).reasonText()).contains("行情数据已过期 31 秒");
        OrderIntent fresh = new OrderIntent("s1", "BTC-DAILY", "BYBIT", "BTCUSDT", Side.BUY, d("0.01"), d("90000"), d("90000"),
                NOW.minusSeconds(30));
        assertThat(check(fresh, ok()).accepted()).isTrue();
    }

    @Test
    void priceFarFromLastTradeIsRejected() {
        OrderIntent far = new OrderIntent("s1", "BTC-DAILY", "BYBIT", "BTCUSDT", Side.BUY, d("0.01"), d("91000"), d("90000"), NOW);
        assertThat(check(far, ok()).reasonText()).contains("价格偏离最新成交价 1.11%");
        OrderIntent near = new OrderIntent("s1", "BTC-DAILY", "BYBIT", "BTCUSDT", Side.BUY, d("0.01"), d("90900"), d("90000"), NOW);
        assertThat(check(near, ok()).accepted()).isTrue();
    }

    @Test
    void dailyCountAndAmountLimits() {
        GuardContext manyOrders = new GuardContext(false, false, BigDecimal.ZERO, 20, BigDecimal.ZERO, ok().balances(),
                BigDecimal.ZERO, NOW.minusSeconds(60), NOW.minusSeconds(60));
        assertThat(check(buy("s1", "0.01", "90000"), manyOrders).reasonText()).contains("今日下单次数已达上限 20");
        GuardContext bigDay = new GuardContext(false, false, BigDecimal.ZERO, 3, d("4500"), ok().balances(), BigDecimal.ZERO,
                NOW.minusSeconds(60), NOW.minusSeconds(60));
        assertThat(check(buy("s1", "0.01", "90000"), bigDay).reasonText()).contains("今日下单金额将达 5400.00 U");
    }

    @Test
    void drawdownHaltStopsNewBuysButNotSells() {
        GuardContext dd = new GuardContext(false, false, BigDecimal.ZERO, 0, BigDecimal.ZERO, ok().balances(), d("25"),
                NOW.minusSeconds(60), NOW.minusSeconds(60));
        assertThat(check(buy("s1", "0.01", "90000"), dd).reasonText()).contains("停开新仓线");
        OrderIntent sell = new OrderIntent("s2", "BTC-DAILY", "BYBIT", "BTCUSDT", Side.SELL, d("0.01"), d("90000"), d("90000"), NOW);
        assertThat(check(sell, dd).accepted()).isTrue();
    }

    @Test
    void newBuysNeedFreshEquityAndRecentReconcile() {
        GuardContext old = new GuardContext(false, false, BigDecimal.ZERO, 0, BigDecimal.ZERO, ok().balances(), BigDecimal.ZERO,
                NOW.minusSeconds(16 * 60), NOW.minusSeconds(37 * 3600));
        GuardDecision d = check(buy("s1", "0.01", "90000"), old);
        assertThat(d.reasons()).contains("账户净值数据缺失或过期，不开新仓", "最近 36 小时没有通过的余额核对，不开新仓");
    }
}
