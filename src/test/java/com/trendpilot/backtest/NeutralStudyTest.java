package com.trendpilot.backtest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** Research 2026-12-11: market-neutral redesign candidates, backtest only. */
class NeutralStudyTest {

    private static final long START = 1_756_684_800_000L; // 2025-09-01 UTC (Monday)

    /** BTC flat; 40 alts fall 0.5% a day; funding +0.01% every 8h on every perp. */
    static Object[] world(int days, boolean funding) {
        return world(days, funding, 0.995);
    }

    /** dailyDrift = 山寨每天涨跌倍数（0.995 = 每天跌 0.5%）。 */
    static Object[] world(int days, boolean funding, double dailyDrift) {
        int size = days * 96;
        Map<String, Series> map = new HashMap<>();
        FuturesData fd = new FuturesData(java.nio.file.Path.of("unused"), START, size / 4 + 1);
        for (int k = 0; k <= 40; k++) {
            String sym = k == 0 ? MarketData.BTC : "C" + k + "USDT";
            Series s = new Series(sym, START, size);
            double p = 100;
            for (int i = 0; i < size; i++) {
                if (k > 0) p *= Math.pow(dailyDrift, 1.0 / 96) * (1 + ((i + k) % 2 == 0 ? 0.001 * k / 40 : -0.001 * k / 40));
                s.set(i, p, p, p, p, 50_000_000);
            }
            map.put(sym, s);
            FuturesData.Fut f = new FuturesData.Fut(sym, size / 4 + 1);
            for (int h = 0; h < f.funding.length; h++) {
                f.funding[h] = funding ? 0.01f : 0f;
                if (h % 8 == 0) f.settled[h] = funding ? 0.01f : 0f;
            }
            fd.put(sym, f);
        }
        MarketData data = new MarketData(START, size, map, 150, Set.of());
        return new Object[]{data, fd};
    }

    @Test
    void shortingABleedingBasketAgainstFlatBtcEarnsTheBleedMinusCosts() {
        Object[] w = world(80, false);
        MarketData data = (MarketData) w[0];
        NeutralStudy ns = new NeutralStudy(data, (FuturesData) w[1], new Regimes(data), 40 * 96, 60 * 96, 70 * 96, data.size);
        NeutralStudy.Result r = ns.run(NeutralStudy.Kind.K2, 1, null, "k2");
        // 40 days of short 10,000U on a basket falling ~0.5%/day: roughly +1,800U before costs
        assertThat(r.shortPnl).isBetween(1_500.0, 2_100.0);
        assertThat(r.longPnl).isCloseTo(0, within(1.0));
        assertThat(r.pnl).isBetween(1_400.0, 2_100.0);
        assertThat(r.costPaid).isGreaterThan(0);
        assertThat(r.fundingPnl).isCloseTo(0, within(1e-6));
        assertThat(r.liquidations).isZero();
    }

    @Test
    void fundingIsPaidByLongsAndReceivedByShorts() {
        Object[] w = world(80, true);
        MarketData data = (MarketData) w[0];
        NeutralStudy ns = new NeutralStudy(data, (FuturesData) w[1], new Regimes(data), 40 * 96, 60 * 96, 70 * 96, data.size);
        NeutralStudy.Result r = ns.run(NeutralStudy.Kind.K2, 1, null, "k2");
        // long 10,000 BTC pays, short basket (shrinking notional) receives: net slightly negative, small
        assertThat(Math.abs(r.fundingPnl)).isLessThan(30);
        NeutralStudy.Result hold = ns.run(NeutralStudy.Kind.BTC_HOLD, 1, null, "hold");
        assertThat(hold.fundingPnl).isZero();
        assertThat(hold.pnl).isCloseTo(-2 * 10_000 * (0.00055 + Costs.impact(50_000_000 * 96.0 / 96, 20_000)), within(5.0));
    }

    @Test
    void decidesOnTheClosedBarOnly() {
        Object[] w = world(60, false);
        MarketData data = (MarketData) w[0];
        NeutralStudy ns = new NeutralStudy(data, (FuturesData) w[1], new Regimes(data), 40 * 96, 50 * 96, 55 * 96, data.size);
        assertThat(ns.eligible(45 * 96)).doesNotContain(MarketData.BTC, MarketData.ETH);
        Map<String, Double> t = ns.target(NeutralStudy.Kind.K1, 45 * 96, null);
        assertThat(t.get(MarketData.BTC)).isEqualTo(10_000.0);
        assertThat(t.values().stream().filter(x -> x < 0).mapToDouble(Double::doubleValue).sum()).isCloseTo(-10_000, within(1e-6));
    }

    @Test
    void altSeasonGateStaysFlatAndStopsCapTheShortLoss() {
        Object[] w = world(100, false, 1.03);   // 山寨每天涨 3%，BTC 不动
        MarketData data = (MarketData) w[0];
        NeutralStudy ns = new NeutralStudy(data, (FuturesData) w[1], new Regimes(data), 40 * 96, 60 * 96, 70 * 96, data.size);
        NeutralStudy.Result raw = ns.run(NeutralStudy.Kind.K1, 1, null, "k1");
        NeutralStudy.Result gate = ns.run(NeutralStudy.Kind.K1_GATE, 1, null, "gate");
        NeutralStudy.Result stop = ns.run(NeutralStudy.Kind.K1_STOP25, 1, null, "stop");
        NeutralStudy.Result leg = ns.run(NeutralStudy.Kind.K1_LEGSTOP, 1, null, "leg");
        assertThat(raw.pnl).isLessThan(-5_000);
        assertThat(gate.pnl).isCloseTo(0, within(1.0));
        assertThat(stop.stops).isGreaterThan(0);
        assertThat(stop.pnl).isGreaterThan(raw.pnl);
        assertThat(leg.legStops).isGreaterThan(0);
        assertThat(leg.pnl).isGreaterThan(raw.pnl);
        assertThat(ns.altExcess(ns.eligible(50 * 96), 50 * 96, -28)).isGreaterThan(50);
    }
}
