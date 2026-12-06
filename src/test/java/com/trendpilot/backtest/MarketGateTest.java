package com.trendpilot.backtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.trendpilot.config.StrategyParams;
import com.trendpilot.signal.EarlySignalCalculator;

/** Research 2026-12-06: market-wide switch, backtest only. */
class MarketGateTest {

    private static final long START = 1_756_684_800_000L; // 2025-09-01 UTC

    /** BTC rises for 60 days then falls for 40; coin k rises when k is even, falls when odd. */
    static MarketData trend(int days) {
        int size = days * 96;
        Map<String, Series> map = new HashMap<>();
        for (int k = 0; k <= 30; k++) {
            String sym = k == 0 ? MarketData.BTC : "C" + k + "USDT";
            Series s = new Series(sym, START, size);
            double p = 100;
            for (int i = 0; i < size; i++) {
                int d = i / 96;
                double r = k == 0 ? (d < 60 ? 0.0002 : -0.0004) : (k % 2 == 0 ? 0.0002 : -0.0002);
                p *= 1 + r;
                s.set(i, p, p, p, p, 1_000_000 + k);
            }
            map.put(sym, s);
        }
        return new MarketData(START, size, map, 150, Set.of());
    }

    @Test
    void usesOnlyClosedDaysAndNeedsFiftyOfThem() {
        assertThat(MarketGate.lastClosedDay(94)).isEqualTo(-1);
        assertThat(MarketGate.lastClosedDay(95)).isEqualTo(0);
        assertThat(MarketGate.lastClosedDay(96 * 3 + 10)).isEqualTo(2);
        double[] c = new double[60];
        for (int i = 0; i < 60; i++) c[i] = i;
        assertThat(MarketGate.aboveSma(c, 48)).isEqualTo(-1);
        assertThat(MarketGate.aboveSma(c, 49)).isEqualTo(1);
        c[30] = Double.NaN;
        assertThat(MarketGate.aboveSma(c, 55)).isEqualTo(-1);
    }

    @Test
    void btcAndBreadthFollowTheTrendAndMissingDataClosesTheGate() {
        MarketData data = trend(100);
        MarketGate g = new MarketGate(data);
        int early = 20 * 96 + 50;   // fewer than 50 closed days: closed gate
        int up = 59 * 96 + 50;      // BTC still rising
        int down = 95 * 96 + 50;    // BTC has fallen for 35 days
        assertThat(g.gate("btc-sma50").test(early)).isFalse();
        assertThat(g.gate("btc-sma50").test(up)).isTrue();
        assertThat(g.gate("btc-sma50").test(down)).isFalse();
        assertThat(g.breadth(early)).isNaN();
        assertThat(g.breadth(up)).isCloseTo(50.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(g.gate("breadth50:40").test(up)).isTrue();
        assertThat(g.gate("breadth50:60").test(up)).isFalse();
        assertThat(g.gate("btc-sma50&breadth50:40").test(down)).isFalse();
        assertThat(g.gate("btc-sma50|breadth50:40").test(down)).isTrue();
    }

    @Test
    void gatedCandidatesBuyNothingWhileTheGateIsClosed() throws Exception {
        StrategyParams params = BacktestMain.loadParams();
        MarketData data = BacktestSmokeTest.synthetic(40, 45, 7); // 45 days: never 50 closed days, gate always closed
        Regimes regimes = new Regimes(data);
        SignalTape tape = new SignalTape(data, new EarlySignalCalculator(params));
        int fromQ = 10 * 96;
        for (CandidateStudy.Candidate c : CandidateStudy.gate()) {
            B0Sim sim = c.apply(EntryStudy.live(c.id(), data, regimes, tape, params, fromQ, data.size));
            sim.run();
            if (c.sim().containsKey("market-gate")) {
                assertThat(sim.trades()).as(c.id()).isEmpty();
                assertThat(c.liveCapable()).isFalse();
            } else {
                assertThat(sim.trades()).as(c.id()).isNotEmpty();
            }
        }
        assertThat(CandidateStudy.gate()).hasSize(9);
    }
}
