package com.trendpilot.monitor;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.trendpilot.market.OrderBook;
import com.trendpilot.market.SymbolInfo;
import com.trendpilot.market.Venue;
import com.trendpilot.portfolio.Position;
import com.trendpilot.signal.EarlySignal;
import com.trendpilot.support.TestData;

class ExitPolicyTest {

    private final ExitPolicy policy = new ExitPolicy(TestData.params());
    private final Instant now = Instant.parse("2026-10-14T10:20:00Z");
    private final SymbolInfo trading = new SymbolInfo("ABCUSDT", "ABC", "USDT", true, "");
    private final EarlySignal neutral = signal(0.1, 0.1, 0.1, 0.1);
    private final EarlySignal weak = signal(-0.5, -1, -0.3, -0.2);

    /** 买入 10 个，均价 100，成本 1001。 */
    private Position bought() {
        return new Position(Venue.BINANCE, "ABCUSDT", new BigDecimal("10"), new BigDecimal("1001"), new BigDecimal("1000"), 1,
                new BigDecimal("100"), now, "D-0", now, false, BigDecimal.ZERO, BigDecimal.ZERO, 0, false);
    }

    private OrderBook book(double mid) {
        return TestData.book("ABCUSDT", mid, 1, 1000, now);
    }

    @Test
    void protectionArmsAtTwoPercentThenSellsWhenNetFallsBelowFloor() {
        ExitDecision up = policy.evaluate(bought(), trading, book(103), neutral);
        assertThat(up.sell()).isFalse();
        assertThat(up.notes()).containsExactly("PROTECT_ARM");
        assertThat(up.updated().protectArmed()).isTrue();
        // 底线 = max(本金 0.35%, 最高净利 − 本金 1%, 最高净利 × 60%) ≈ max(3.5, 27.9 − 10.0, 16.7)
        assertThat(up.updated().protectFloor().doubleValue()).isBetween(17.5, 18.5);

        ExitDecision stillAbove = policy.evaluate(up.updated(), trading, book(102.4), neutral);
        assertThat(stillAbove.sell()).isFalse();

        ExitDecision below = policy.evaluate(stillAbove.updated(), trading, book(101.5), neutral);
        assertThat(below.sell()).isTrue();
        assertThat(below.reason()).isEqualTo("PROFIT_PROTECTION");
        assertThat(below.netPnl().signum()).isPositive();
    }

    @Test
    void gapThroughProtectionDoesNotSellAtLoss() {
        ExitDecision up = policy.evaluate(bought(), trading, book(103), neutral);
        ExitDecision gap = policy.evaluate(up.updated(), trading, book(99), neutral);
        assertThat(gap.sell()).isFalse();
        assertThat(gap.notes()).contains("PROTECTION_GAPPED");
    }

    @Test
    void largePeakLocksSixtyPercent() {
        // 最高净利约 57.8：底线 = max(57.8 − 10, 57.8 × 60%) ≈ 47.8，盈利 35 U 时已经卖出
        ExitDecision a = policy.evaluate(bought(), trading, book(106), neutral);
        assertThat(a.updated().protectFloor().doubleValue()).isBetween(47.0, 49.0);
        ExitDecision b = policy.evaluate(a.updated(), trading, book(104.5), neutral);
        assertThat(b.sell()).isTrue();
        assertThat(b.netPnl().doubleValue()).isGreaterThan(35.0);
    }

    @Test
    void floorOnlyMovesUp() {
        ExitDecision a = policy.evaluate(bought(), trading, book(106), neutral);
        ExitDecision b = policy.evaluate(a.updated(), trading, book(105.5), neutral);
        assertThat(b.updated().protectFloor()).isEqualByComparingTo(a.updated().protectFloor());
    }

    @Test
    void hardInvalidSellsEvenAtLossButOnlyAfterThirtyMinutes() {
        SymbolInfo halted = new SymbolInfo("ABCUSDT", "ABC", "USDT", false, "");
        // 维护或接口异常：第一次看到"不在交易"只记录，不卖，也不改持仓状态
        ExitDecision pending = policy.evaluate(bought(), halted, book(95), neutral);
        assertThat(pending.sell()).isFalse();
        assertThat(pending.notes()).contains("NOT_TRADING_PENDING");
        assertThat(policy.evaluate(bought(), halted, TestData.book("ABCUSDT", 95, 1, 1000, now.plusSeconds(1500)), neutral)
                .sell()).isFalse();
        // 恢复交易后重新计时
        policy.evaluate(bought(), trading, TestData.book("ABCUSDT", 95, 1, 1000, now.plusSeconds(1600)), neutral);
        assertThat(policy.evaluate(bought(), halted, TestData.book("ABCUSDT", 95, 1, 1000, now.plusSeconds(1900)), neutral)
                .sell()).isFalse();
        ExitDecision d = policy.evaluate(bought(), halted, TestData.book("ABCUSDT", 95, 1, 1000, now.plusSeconds(1900 + 1800)), neutral);
        assertThat(d.sell()).isTrue();
        assertThat(d.reason()).isEqualTo("HARD_INVALID_NOT_TRADING");
        assertThat(d.netPnl().signum()).isNegative();
    }

    @Test
    void liquidityHardInvalidNeedsTwoSeparateMonitorRounds() {
        Position p = bought();
        OrderBook thin = TestData.book("ABCUSDT", 95, 400, 1000, now);   // 价差 800bps
        ExitDecision first = policy.evaluate(p, trading, thin, neutral);
        assertThat(first.sell()).isFalse();
        assertThat(first.notes()).contains("LIQUIDITY_STRIKE_1");
        // 1 分钟后的快速确认不算第二轮
        assertThat(policy.evaluate(p, trading, TestData.book("ABCUSDT", 95, 400, 1000, now.plusSeconds(60)), neutral).sell())
                .isFalse();
        ExitDecision second = policy.evaluate(p, trading, TestData.book("ABCUSDT", 95, 400, 1000, now.plusSeconds(300)), neutral);
        assertThat(second.sell()).isTrue();
        assertThat(second.reason()).isEqualTo("HARD_INVALID_LIQUIDITY");
    }

    @Test
    void liquidityRecoveryResetsStrike() {
        Position p = bought();
        policy.evaluate(p, trading, TestData.book("ABCUSDT", 95, 400, 1000, now), neutral);
        policy.evaluate(p, trading, TestData.book("ABCUSDT", 95, 1, 1000, now.plusSeconds(300)), neutral);
        assertThat(policy.evaluate(p, trading, TestData.book("ABCUSDT", 95, 400, 1000, now.plusSeconds(600)), neutral).sell())
                .isFalse();
    }

    @Test
    void thesisDecayNeedsThreeConsecutiveWeakObservations() {
        Position p = bought();
        ExitDecision d1 = policy.evaluate(p, trading, book(101), weak);
        ExitDecision d2 = policy.evaluate(d1.updated(), trading, book(101), weak);
        assertThat(d2.sell()).isFalse();
        ExitDecision d3 = policy.evaluate(d2.updated(), trading, book(101), weak);
        assertThat(d3.sell()).isTrue();
        assertThat(d3.reason()).isEqualTo("THESIS_DECAY");
    }

    @Test
    void sameHourlyBarsCountOnlyOnce() {
        // 5 分钟轮次里同一份小时 K 线：只有第一次算有效观察
        ExitDecision d1 = policy.evaluate(bought(), trading, book(101), weak, true);
        ExitDecision d2 = policy.evaluate(d1.updated(), trading, book(101), weak, false);
        ExitDecision d3 = policy.evaluate(d2.updated(), trading, book(101), weak, false);
        assertThat(d3.sell()).isFalse();
        assertThat(d3.updated().weakStreak()).isEqualTo(1);
    }

    @Test
    void weakAndLosingEntersLossRecoveryInsteadOfSelling() {
        Position p = bought();
        ExitDecision d = null;
        for (int i = 0; i < 3; i++) {
            d = policy.evaluate(p, trading, book(97), weak);
            p = d.updated();
        }
        assertThat(d.sell()).isFalse();
        assertThat(d.notes()).contains("LOSS_RECOVERY");
        assertThat(d.updated().lossRecovery()).isTrue();
    }

    @Test
    void healthyObservationResetsWeakStreak() {
        ExitDecision d1 = policy.evaluate(bought(), trading, book(101), weak);
        ExitDecision d2 = policy.evaluate(d1.updated(), trading, book(101), neutral);
        assertThat(d2.updated().weakStreak()).isZero();
    }

    @Test
    void eightPercentReviewHoldsWhenStillStrongOtherwiseExits() {
        Position armedHigh = bought().withProtection(true, new BigDecimal("50"), new BigDecimal("85"));
        EarlySignal strong = signal(1, 2, 0.5, 0.1);
        assertThat(policy.evaluate(armedHigh, trading, book(109), strong).sell()).isFalse();
        EarlySignal fading = signal(-0.2, 2, -0.5, 0.1);
        ExitDecision d = policy.evaluate(armedHigh, trading, book(109), fading);
        assertThat(d.sell()).isTrue();
        assertThat(d.reason()).isEqualTo("TARGET_REVIEW_EXIT");
    }

    @Test
    void noFixedStopLoss() {
        ExitDecision d = policy.evaluate(bought(), trading, book(90), neutral);
        assertThat(d.sell()).isFalse();
    }

    @Test
    void degradedQuoteStillSellsWhenNetFallsBelowProtectionFloor() {
        ExitDecision up = policy.evaluate(bought(), trading, book(103), neutral);
        Position armed = up.updated();
        double floor = armed.protectFloor().doubleValue();
        // 最优买价 103：按 103 × 0.99 再扣 0.1% 手续费，净利约 17.7，低于底线约 18 → 卖
        ExitDecision d = policy.evaluateDegraded(armed, 103, now);
        assertThat(d.sell()).isTrue();
        assertThat(d.reason()).isEqualTo("PROFIT_PROTECTION");
        assertThat(d.notes()).contains("DEGRADED_QUOTE");
        assertThat(d.netPnl().doubleValue()).isLessThan(floor).isGreaterThan(0);
        // 最高净利不用降级价格更新
        assertThat(d.updated().peakNet()).isEqualByComparingTo(armed.peakNet());
    }

    @Test
    void degradedQuoteHoldsWithoutProfitAndArmsWhenHighEnough() {
        assertThat(policy.evaluateDegraded(bought(), 99, now).sell()).isFalse();
        ExitDecision arm = policy.evaluateDegraded(bought(), 104, now);
        assertThat(arm.sell()).isFalse();
        assertThat(arm.notes()).containsExactly("PROTECT_ARM");
        assertThat(arm.updated().protectArmed()).isTrue();
    }

    private static EarlySignal signal(double rel1h, double rel4h, double accel, double ret15m) {
        return new EarlySignal("ABCUSDT", 100, rel1h, rel4h, accel, 1, 1, ret15m, 1, List.of(), false, 0);
    }

    @Test
    void partialBookDoesNotTouchProtectionOrHealth() {
        ExitDecision armed = policy.evaluate(bought(), trading, book(106), neutral);
        // 买盘深度只有 1000，盘口不够卖完：只持有，不更新最高净利和保护底线
        Position p = armed.updated();
        ExitDecision d = policy.evaluate(p, trading, TestData.book("ABCUSDT", 104, 1, 1, now.plusSeconds(300)), neutral);
        assertThat(d.sell()).isFalse();
        assertThat(d.updated()).isEqualTo(p);
    }

    @Test
    void fastWatchPeakHintIsConvertedToFullDepthBasis() {
        // 买一只有 2 个，剩下 8 个要吃到 100：按最优买价算的净利比按全数量盘口算的多 (1010 − 1002) × 0.999 ≈ 7.99 U
        OrderBook thin = new OrderBook("ABCUSDT",
                List.of(new OrderBook.Level(new BigDecimal("101"), new BigDecimal("2")),
                        new OrderBook.Level(new BigDecimal("100"), new BigDecimal("100"))),
                List.of(new OrderBook.Level(new BigDecimal("101.1"), new BigDecimal("100"))), now);
        BigDecimal adjusted = policy.depthPeakHint(bought(), new BigDecimal("30"), thin);
        assertThat(adjusted.doubleValue()).isCloseTo(30 - 7.992, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(policy.depthPeakHint(bought(), null, thin)).isNull();
        assertThat(policy.depthPeakHint(bought(), new BigDecimal("30"), null)).isNull();
    }

    @Test
    void copiesKeepSeparateLiquidityStrikes() {
        ExitPolicy other = policy.copy();
        OrderBook wide = TestData.book("ABCUSDT", 100, 500, 1000, now); // 价差过大：流动性异常
        // 第一本账记第一次异常
        ExitDecision a1 = policy.evaluate(bought(), trading, wide, neutral);
        assertThat(a1.notes()).contains("LIQUIDITY_STRIKE_1");
        // 另一本账同一个持仓键：自己从第一次算起，不受影响
        ExitDecision b1 = other.evaluate(bought(), trading, wide, neutral);
        assertThat(b1.notes()).contains("LIQUIDITY_STRIKE_1");
    }
}
