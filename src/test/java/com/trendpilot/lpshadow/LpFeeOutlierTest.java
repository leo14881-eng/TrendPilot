package com.trendpilot.lpshadow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.trendpilot.support.TestData;

/**
 * 手续费异常值：价格在一分钟内冲出正常流动性再拉回来时 feeGrowthGlobal 暴增，这一分钟不计费；
 * 拦截上线之前已经多记的从账本里减掉，结果和当时就有拦截完全一样。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
class LpFeeOutlierTest {

    static final Path dataDir = TestData.dataDir();
    static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    static final PoolInfo STB = LpBtcStableTest.STB;
    static final PoolInfo ETH = LpMathTest.W0;
    static final String S = "base-stb-001-b05-U-c30";
    /** 越南时间 23:57，第 4 分钟起是新的一天。 */
    static final long T0 = Instant.parse("2026-12-22T16:57:00Z").getEpochSecond();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("trendpilot.data-dir", () -> dataDir.toString());
    }

    @Autowired LpStore store;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager tm;

    @BeforeEach
    void clean() {
        for (String t : List.of("lp_pool", "lp_pool_snapshot", "lp_state", "lp_day_close", "lp_position", "lp_event", "lp_daily")) {
            jdbc.sql("DELETE FROM " + t).update();
        }
    }

    /** 每单位流动性的手续费（√P ≈ 1 时等于费率 × 价格路程）。 */
    static BigInteger fg(double perLiquidity) {
        return new BigDecimal(perLiquidity).multiply(new BigDecimal(LpBookTest.Q128)).toBigInteger();
    }

    static Snapshot stb(long ts, double fg0, double fg1) {
        BigInteger sqrt = LpBtcStableTest.sqrtX96(STB, 1.0);
        return new Snapshot(ts, STB.key(), sqrt, LpMath.tickAtRawPrice(Math.pow(LpMath.sqrtRaw(sqrt), 2)),
                BigInteger.valueOf(1_200_000_000_000_000L), fg(fg0), fg(fg1), BigInteger.valueOf(10_000_000), null, null,
                Snapshot.OK, null, LpBookTest.L1_WEI, "test", 1500.0);
    }

    /** 正常每分钟 2 tick 的来回；第 3 分钟 token1 方向每单位流动性多了 0.0163（价格被推到几万倍再拉回）。 */
    static List<Snapshot> minutes(int n) {
        List<Snapshot> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            boolean after = i >= 3;
            out.add(stb(T0 + 60L * i, i * 1e-8 + (after ? 7.5e-5 : 0), i * 1e-8 + (after ? 0.0163 : 0)));
        }
        return out;
    }

    @Test
    void impliedPathComesFromFeeGrowthAloneAndSeparatesNormalMinutesFromSpikes() {
        List<Snapshot> m = minutes(5);
        // 1e-8 ÷ 0.0001 = 1e-4 的 √P 路程 = 2 tick
        assertThat(LpBook.impliedPathTicks(STB, m.get(0), m.get(1))).isCloseTo(2, within(0.01));
        assertThat(LpBook.feeOutlier(STB, m.get(1), m.get(2))).isFalse();
        assertThat(LpBook.impliedPathTicks(STB, m.get(2), m.get(3))).isGreaterThan(3_000_000);
        assertThat(LpBook.feeOutlier(STB, m.get(2), m.get(3))).isTrue();
        // ETH 池暴跌时一分钟来回几千 tick 是正常成交，不拦；几万 tick 才拦
        double s = LpMath.sqrtRaw(LpBookTest.sqrtX96(3000));
        Snapshot a = LpBookTest.snap(0, 3000, BigInteger.TEN.pow(18), BigInteger.ZERO, BigInteger.ZERO);
        for (double ticks : new double[] {5_000, 31_000}) {
            Snapshot b = LpBookTest.snap(60, 3000, BigInteger.TEN.pow(18), fg(ticks / 2 * LpMath.LN_TICK * ETH.feeRate() / s), BigInteger.ZERO);
            assertThat(LpBook.impliedPathTicks(ETH, a, b)).isCloseTo(ticks, within(1.0));
            assertThat(LpBook.feeOutlier(ETH, a, b)).isEqualTo(ticks > 20_000);
        }
    }

    @Test
    void outlierMinuteEarnsNothingAndIsReportedOnce() {
        List<String> alerts = new ArrayList<>();
        LpBookTest.FakeLedger ledger = new LpBookTest.FakeLedger() {
            @Override
            public void alert(String key, String text) {
                alerts.add(text);
            }
        };
        LpBook book = new LpBook(STB, Strategy.forPool(STB.key(), "STABLE"), Map.of(), null, ledger);
        List<Snapshot> m = minutes(5);
        m.subList(0, 3).forEach(book::onSnapshot);
        double before = book.states.get(S).fees;
        assertThat(before).isPositive();
        book.onSnapshot(m.get(3));
        assertThat(book.states.get(S).fees).isEqualTo(before);
        assertThat(ledger.events).filteredOn(e -> e.startsWith("FEE_OUTLIER")).containsExactly("FEE_OUTLIER base-stb-001");
        assertThat(alerts).singleElement().asString().contains("base-stb-001").contains("不计手续费");
        book.onSnapshot(m.get(4));   // 下一分钟恢复正常计费
        assertThat(book.states.get(S).fees).isCloseTo(before * 1.5, within(1e-9));
    }

    /** 模拟拦截上线前的账本：正常分钟照算，异常分钟把当时多记的手续费加回去，写进状态、日末存档和日报表。 */
    private Map<String, Double> bookedWithoutFilter(LpEngine engine, List<Snapshot> m) {
        Map<String, Double> excess = new HashMap<>();
        for (int i = 0; i < m.size(); i++) {
            store.insertSnapshots(List.of(m.get(i)));
            engine.onSnapshots(Map.of(STB.key(), STB), List.of(m.get(i)));
            if (i == 2) {   // 异常分钟之前持有的仓位
                for (LpStore.PositionRow p : store.positions(STB.key())) {
                    excess.put(p.strategy(), LpBook.feeUsdc(STB, m.get(2), m.get(3), p.tickLower(), p.tickUpper(), p.liquidity()));
                }
            }
            if (i == 3) {
                excess.forEach((name, x) -> {
                    PositionState st = engine.books().get(STB.key()).states.get(name);
                    st.fees += x;
                    st.lastValue += x;
                });
            }
        }
        jdbc.sql("DELETE FROM lp_event WHERE type = 'FEE_OUTLIER'").update();   // 当时没有拦截，也就没有这条记录
        return excess;
    }

    @Test
    void repairRemovesOnlyTheExcessFromStateDayCloseAndDailyAndRunsOnce() throws Exception {
        store.savePool(STB.key(), STB.chain(), STB.fee(), STB, "RETIRED", null, Instant.ofEpochSecond(T0));   // 停用的池子也要修
        LpEngine engine = new LpEngine(store, LpBook.DEFAULT_REBALANCE_GAS, new TransactionTemplate(tm), ZONE);
        // 第 3 分钟越南时间正好是 0 点：异常落在 12-23；12-22 的日末存档不该动
        List<Snapshot> m = minutes(8);
        Map<String, Double> excess = bookedWithoutFilter(engine, m);
        double x = excess.get(S);
        assertThat(x).isGreaterThan(10_000);
        PositionState dirty = LpEngine.JSON.readValue(store.states(STB.key()).get(S), PositionState.class);
        assertThat(dirty.fees).isGreaterThan(10_000);
        store.saveDayClose("2026-12-23", List.<String[]>of(new String[] {S, STB.key(), store.states(STB.key()).get(S)}));
        String close22 = store.dayClose("2026-12-22").get(S);
        assertThat(close22).isNotNull();
        store.saveDaily("2026-12-22", S, 10_001, 1, 0, 0, 0, 0, 0, 1);
        store.saveDaily("2026-12-23", S, dirty.lastValue, dirty.fees, 0, 0, 0, 0, 0, 1);

        LpFeeRepair repair = new LpFeeRepair(store, new TransactionTemplate(tm), ZONE);
        assertThat(repair.run(T0 + 480)).isTrue();

        // 和"当时就有拦截"的账本一致
        LpBook clean = new LpBook(STB, Strategy.forPool(STB.key(), "STABLE"), Map.of(), null, new LpBookTest.FakeLedger());
        m.forEach(clean::onSnapshot);
        for (Strategy s : clean.strategies) {
            PositionState st = LpEngine.JSON.readValue(store.states(STB.key()).get(s.name()), PositionState.class);
            assertThat(st.fees).as(s.name()).isCloseTo(clean.states.get(s.name()).fees, within(1e-6));
            assertThat(st.lastValue).as(s.name()).isCloseTo(clean.states.get(s.name()).lastValue, within(1e-6));
        }
        assertThat(store.dayClose("2026-12-22").get(S)).isEqualTo(close22);
        assertThat(LpEngine.JSON.readValue(store.dayClose("2026-12-23").get(S), PositionState.class).fees)
                .isCloseTo(clean.states.get(S).fees, within(1e-6));
        assertThat(store.dailyValues().get(S)[0]).isEqualTo(10_001);
        assertThat(store.dailyValues().get(S)[1]).isCloseTo(clean.states.get(S).lastValue, within(1e-6));

        // 只做一次
        String after = store.states(STB.key()).get(S);
        assertThat(repair.run(T0 + 540)).isFalse();
        assertThat(store.states(STB.key()).get(S)).isEqualTo(after);
    }

    @Test
    void repairDoesNotTouchMinutesTheFilterAlreadyHandled() {
        store.savePool(STB.key(), STB.chain(), STB.fee(), STB, "ACTIVE", null, Instant.ofEpochSecond(T0));
        LpEngine engine = new LpEngine(store, LpBook.DEFAULT_REBALANCE_GAS, new TransactionTemplate(tm), ZONE);
        for (Snapshot s : minutes(6)) {
            store.insertSnapshots(List.of(s));
            engine.onSnapshots(Map.of(STB.key(), STB), List.of(s));
        }
        Map<String, String> before = store.states(STB.key());
        assertThat(new LpFeeRepair(store, new TransactionTemplate(tm), ZONE).run(T0 + 360)).isFalse();
        assertThat(store.states(STB.key())).isEqualTo(before);
    }
}
