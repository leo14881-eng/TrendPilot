package com.trendpilot.shortbook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trendpilot.market.BybitClient.FundingRate;
import com.trendpilot.market.BybitClient.PerpInstrument;
import com.trendpilot.market.Kline;
import com.trendpilot.market.MarketDataException;
import com.trendpilot.shortbook.ShortBookStore.Pos;
import com.trendpilot.support.TestData;

/**
 * 影子做空账本线上运行路径（固定时钟，假行情）：U1 入场、按计划平仓、资金费逐期计入、爆仓线、数据缺失不开仓、
 * N3 入场、随机基准、净值回撤停开新仓。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
class ShortBookServiceTest {

    static final Path dataDir = TestData.dataDir();
    static final long D = 86_400_000L;
    static final LocalDate TODAY = LocalDate.parse("2026-12-10");
    /** 运行时刻：UTC 00:11。 */
    static final Instant RUN = Instant.parse("2026-12-10T00:11:00Z");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("trendpilot.data-dir", () -> dataDir.toString());
    }

    @Autowired ShortBookStore store;
    @Autowired JdbcClient jdbc;

    FakeMarket market;
    FakeUnlocks unlocks;
    ShortBookService service;
    List<String> alerts;

    @BeforeEach
    void reset() {
        for (String t : List.of("short_book_state", "short_book_position", "short_book_event", "short_book_equity", "unlock_event",
                "unlock_index_cliff", "perp_instrument", "short_book_source")) {
            jdbc.sql("DELETE FROM " + t).update();
        }
        market = new FakeMarket();
        unlocks = new FakeUnlocks();
        alerts = new ArrayList<>();
        service = new ShortBookService(store, market, unlocks, (k, t) -> alerts.add(t));
        // 老合约（上线一年多），给随机基准挑
        for (String s : List.of("AAAUSDT", "BBBUSDT", "CCCUSDT", "DDDUSDT", "EEEUSDT", "FFFUSDT")) {
            market.instrument(s, TODAY.minusDays(400));
            market.flat(s, TODAY.minusDays(60), TODAY.plusDays(40), 5.0);
        }
        market.instrument("BTCUSDT", TODAY.minusDays(2000));
        market.instrument("XYZUSDT", TODAY.minusDays(300));
    }

    /** 固定时钟运行一次；假行情只返回到这一刻为止的日线。 */
    ShortBookService.Outcome run(Instant now) {
        market.now = now.toEpochMilli();
        return service.run(now);
    }

    static long ms(LocalDate d) {
        return d.toEpochDay() * D;
    }

    /** 协议文件：解锁前流通 100,000,000，T 日 cliff 解锁 tokens 个。 */
    static JsonNode protocol(LocalDate unlockDay, double tokens) {
        ObjectMapper m = new ObjectMapper();
        var root = m.createObjectNode();
        var cat = root.putObject("documentedData").putArray("data").addObject();
        var pts = cat.putArray("data");
        for (LocalDate d = unlockDay.minusDays(30); !d.isAfter(unlockDay.plusDays(5)); d = d.plusDays(1)) {
            pts.addObject().put("timestamp", ms(d) / 1000).put("unlocked", d.isBefore(unlockDay) ? 100_000_000 : 100_000_000 + tokens);
        }
        var ev = root.putObject("metadata").putArray("events").addObject();
        ev.put("timestamp", ms(unlockDay) / 1000 + 3600).put("unlockType", "cliff");
        ev.putArray("noOfTokens").add(tokens);
        return root;
    }

    void xyzUnlock(LocalDate unlockDay, double tokens) {
        unlocks.entries.add(new UnlockSource.IndexEntry("xyz-protocol", "xyz", "XYZ", 100_000_000,
                List.of(new UnlockSource.IndexCliff(unlockDay, tokens))));
        unlocks.files.put("xyz-protocol", protocol(unlockDay, tokens));
    }

    @Test
    void u1OpensSevenDaysBeforeUnlockAtYesterdaysCloseWithARandomBaseline() {
        LocalDate unlock = TODAY.plusDays(6);
        xyzUnlock(unlock, 2_000_000);   // 2% 流通
        market.flat("XYZUSDT", TODAY.minusDays(20), TODAY, 10.0);
        var o = run(RUN);
        assertThat(o.problems()).isEmpty();
        assertThat(o.emissionsOk()).isTrue();
        List<Pos> u1 = store.positions(ShortBookRules.U1);
        assertThat(u1).hasSize(1);
        Pos p = u1.get(0);
        assertThat(p.symbol()).isEqualTo("XYZUSDT");
        assertThat(p.entryDay()).isEqualTo(TODAY.minusDays(1)).isEqualTo(unlock.minusDays(7));
        assertThat(p.exitDay()).isEqualTo(unlock);
        assertThat(p.entryPrice()).isEqualTo(10.0);
        assertThat(p.notional()).isEqualTo(1000.0);
        // 随机基准：同样持有期，挑一个老合约（不是 XYZ、不是 BTC）
        List<Pos> r = store.positions(ShortBookRules.U1_RANDOM);
        assertThat(r).hasSize(1);
        assertThat(r.get(0).pairId()).isEqualTo(p.id());
        assertThat(r.get(0).entryDay()).isEqualTo(p.entryDay());
        assertThat(r.get(0).exitDay()).isEqualTo(p.exitDay());
        assertThat(r.get(0).symbol()).isNotIn("XYZUSDT", "BTCUSDT");
        // 每日汇总：方向：空，列出未来 7 天符合条件的解锁
        ShortBookReport report = new ShortBookReport(store);
        assertThat(report.upcomingU1(RUN)).extracting(ShortBookStore.Unlock::perp).containsExactly("XYZUSDT");
        assertThat(String.join("\n", report.brief(RUN))).contains("方向：空").contains("XYZUSDT 12-16 2.0%")
                .contains("事后补加的假设");
        assertThat(String.join("\n", report.full(RUN))).contains("U1 XYZUSDT 开 2026-12-09");
        // 同一天再跑：不重复开仓
        run(RUN.plusSeconds(8 * 3600));
        assertThat(store.positions(ShortBookRules.U1)).hasSize(1);
        assertThat(store.positions(ShortBookRules.U1_RANDOM)).hasSize(1);
    }

    @Test
    void u1IgnoresUnlocksBelowOnePercentOrWithoutPerp() {
        xyzUnlock(TODAY.plusDays(6), 900_000);   // 0.9%：预筛过（≥0.5%），正式规则不过
        unlocks.entries.add(new UnlockSource.IndexEntry("nope", "nope", "NOPE", 1_000_000,
                List.of(new UnlockSource.IndexCliff(TODAY.plusDays(6), 500_000))));
        market.flat("XYZUSDT", TODAY.minusDays(20), TODAY, 10.0);
        run(RUN);
        assertThat(store.positions(ShortBookRules.U1)).isEmpty();
        assertThat(unlocks.protocolCalls).containsExactly("xyz-protocol");   // 没有永续的币不抓协议文件
    }

    @Test
    void missingUnlockDataMeansNoNewU1ButOpenPositionsStillClose() {
        LocalDate unlock = TODAY.plusDays(6);
        xyzUnlock(unlock, 2_000_000);
        market.flat("XYZUSDT", TODAY.minusDays(20), unlock.plusDays(2), 10.0);
        run(RUN);
        assertThat(store.positions(ShortBookRules.U1)).hasSize(1);
        // 之后 DefiLlama 一直取不到：新事件不开，旧仓位到解锁日收盘照常平
        unlocks.fail = true;
        unlocks.entries.add(new UnlockSource.IndexEntry("other", "other", "AAA", 100_000_000,
                List.of(new UnlockSource.IndexCliff(TODAY.plusDays(7), 5_000_000))));
        var o = run(RUN.plusSeconds(D / 1000));
        assertThat(o.emissionsOk()).isFalse();
        assertThat(store.positions(ShortBookRules.U1)).hasSize(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM short_book_event WHERE book = 'U1' AND type = 'NO_DATA'").query(Long.class).single())
                .isEqualTo(1);
        run(Instant.ofEpochMilli(ms(unlock.plusDays(1))).plusSeconds(660));
        Pos p = store.positions(ShortBookRules.U1).get(0);
        assertThat(p.status()).isEqualTo("CLOSED");
        assertThat(p.exitReason()).isEqualTo("PLANNED");
    }

    @Test
    void exitAtUnlockDayCloseWithFundingAccruedPerPeriod() {
        LocalDate unlock = TODAY.plusDays(6);
        xyzUnlock(unlock, 2_000_000);
        market.flat("XYZUSDT", TODAY.minusDays(20), TODAY, 10.0);
        // 持有期间每 8 小时一期资金费 +0.01%（空头收取）；价格跌到 9
        for (long t = ms(TODAY); t < ms(unlock.plusDays(3)); t += 8 * 3600_000L) market.funding("XYZUSDT", t, 0.0001);
        market.flat("XYZUSDT", TODAY, unlock.plusDays(2), 9.0);
        run(RUN);
        // 逐日运行到解锁日后一天
        for (int i = 1; i <= 7; i++) run(RUN.plusSeconds(i * D / 1000));
        Pos p = store.positions(ShortBookRules.U1).get(0);
        assertThat(p.status()).isEqualTo("CLOSED");
        assertThat(p.exitPrice()).isEqualTo(9.0);
        // [T−7 收盘, T 收盘) = 7 天 × 3 期 = 21 期
        assertThat(p.fundingCount()).isEqualTo(21);
        assertThat(p.fundingUsdt()).isCloseTo(21 * 0.0001 * 1000, within(1e-9));
        double expected = (-(9.0 / 10.0 - 1) + 21 * 0.0001 - ShortBookRules.COST) * 1000;
        assertThat(p.pnlUsdt()).isCloseTo(expected, within(1e-9));
        assertThat(jdbc.sql("SELECT COUNT(*) FROM short_book_event WHERE book = 'U1' AND type = 'FUNDING'").query(Long.class).single())
                .isGreaterThanOrEqualTo(7);
        // 随机基准同一天按同一规则平仓
        Pos r = store.positions(ShortBookRules.U1_RANDOM).get(0);
        assertThat(r.status()).isEqualTo("CLOSED");
        assertThat(r.pnlUsdt()).isCloseTo(-ShortBookRules.COST * 1000, within(1e-9));
    }

    @Test
    void negativeFundingIsPaidByTheShort() {
        LocalDate unlock = TODAY.plusDays(6);
        xyzUnlock(unlock, 2_000_000);
        market.flat("XYZUSDT", TODAY.minusDays(20), unlock.plusDays(2), 10.0);
        for (long t = ms(TODAY); t < ms(unlock.plusDays(3)); t += 8 * 3600_000L) market.funding("XYZUSDT", t, -0.0005);
        run(RUN);
        run(Instant.ofEpochMilli(ms(unlock.plusDays(1))).plusSeconds(660));
        Pos p = store.positions(ShortBookRules.U1).get(0);
        assertThat(p.fundingUsdt()).isCloseTo(-21 * 0.0005 * 1000, within(1e-9));
        assertThat(p.pnlUsdt()).isCloseTo((-21 * 0.0005 - ShortBookRules.COST) * 1000, within(1e-9));
    }

    @Test
    void priceDoublingIsBookedAsLiquidation() {
        LocalDate unlock = TODAY.plusDays(6);
        xyzUnlock(unlock, 2_000_000);
        market.flat("XYZUSDT", TODAY.minusDays(20), TODAY, 10.0);
        run(RUN);
        // 第二天盘中最高 20.5（收盘 12）：触及 1 倍空单爆仓线
        market.bar("XYZUSDT", TODAY, 10.0, 20.5, 9.5, 12.0);
        run(RUN.plusSeconds(D / 1000));
        Pos p = store.positions(ShortBookRules.U1).get(0);
        assertThat(p.status()).isEqualTo("CLOSED");
        assertThat(p.exitReason()).isEqualTo("LIQUIDATED");
        assertThat(p.pnlUsdt()).isEqualTo(-1000.0);
        assertThat(alerts).anyMatch(a -> a.contains("爆仓线"));
        // 涨到 1.9 倍不算
        assertThat(ShortBookRules.liquidated(10, 19.99)).isFalse();
        assertThat(ShortBookRules.liquidated(10, 20)).isTrue();
    }

    @Test
    void missingPricesLeavePositionsUntouched() {
        LocalDate unlock = TODAY.plusDays(6);
        xyzUnlock(unlock, 2_000_000);
        market.flat("XYZUSDT", TODAY.minusDays(20), TODAY, 10.0);
        run(RUN);
        market.down.add("XYZUSDT");
        var o = run(Instant.ofEpochMilli(ms(unlock.plusDays(1))).plusSeconds(660));
        assertThat(o.problems()).anyMatch(s -> s.contains("XYZUSDT"));
        assertThat(store.positions(ShortBookRules.U1).get(0).status()).isEqualTo("OPEN");
    }

    @Test
    void noInstrumentsMeansNoNewPositions() {
        xyzUnlock(TODAY.plusDays(6), 2_000_000);
        market.flat("XYZUSDT", TODAY.minusDays(20), TODAY, 10.0);
        market.instrumentsDown = true;
        var o = run(RUN);
        assertThat(o.instrumentsOk()).isFalse();
        assertThat(store.positions(ShortBookRules.U1)).isEmpty();
        assertThat(store.positions(ShortBookRules.N3)).isEmpty();
    }

    @Test
    void n3ShortsNewPerpAtDayOneCloseAndClosesAtDayThirty() {
        LocalDate first = TODAY.minusDays(2);
        market.instrument("NEWUSDT", first);
        market.flat("NEWUSDT", first, TODAY, 3.0);
        market.bar("NEWUSDT", first.plusDays(1), 3.0, 3.3, 2.4, 2.5);
        run(RUN);
        List<Pos> n3 = store.positions(ShortBookRules.N3);
        assertThat(n3).hasSize(1);
        Pos p = n3.get(0);
        assertThat(p.entryDay()).isEqualTo(first.plusDays(1));
        assertThat(p.entryPrice()).isEqualTo(2.5);
        assertThat(p.exitDay()).isEqualTo(first.plusDays(30));
        assertThat(p.detail()).contains("事后补加的假设");
        assertThat(store.positions(ShortBookRules.N3_RANDOM)).hasSize(1);
        // 一个月后按第 30 天收盘平仓
        market.flat("NEWUSDT", TODAY.plusDays(1), first.plusDays(32), 2.0);
        run(Instant.ofEpochMilli(ms(first.plusDays(31))).plusSeconds(660));
        p = store.positions(ShortBookRules.N3).get(0);
        assertThat(p.status()).isEqualTo("CLOSED");
        assertThat(p.pnlUsdt()).isCloseTo((-(2.0 / 2.5 - 1) - ShortBookRules.COST) * 1000, within(1e-9));
    }

    @Test
    void n3IgnoresOldPerpsAndBtcEth() {
        market.instrument("ETHFIUSDT", TODAY.minusDays(2));
        market.flat("ETHFIUSDT", TODAY.minusDays(2), TODAY, 3.0);
        run(RUN);
        assertThat(store.positions(ShortBookRules.N3)).isEmpty();
    }

    @Test
    void navDrawdownAboveQuarterStopsNewEntries() {
        LocalDate unlock = TODAY.plusDays(6);
        // 6 个币同一天解锁，开仓后全部翻倍：亏 6,000 U，净值回撤 30% > 25%
        for (String s : List.of("AAA", "BBB", "CCC", "DDD", "EEE", "FFF")) {
            unlocks.entries.add(new UnlockSource.IndexEntry(s.toLowerCase(), s.toLowerCase(), s, 100_000_000,
                    List.of(new UnlockSource.IndexCliff(unlock, 2_000_000))));
            unlocks.files.put(s.toLowerCase(), protocol(unlock, 2_000_000));
        }
        run(RUN);
        assertThat(store.positions(ShortBookRules.U1)).hasSize(6);
        for (String s : List.of("AAA", "BBB", "CCC", "DDD", "EEE", "FFF")) market.bar(s + "USDT", TODAY, 5.0, 10.5, 5.0, 9.0);
        // 第二天另有一个符合条件的解锁（今天 + 6），但账本已经回撤超 25%：不开
        xyzUnlock(TODAY.plusDays(7), 5_000_000);
        market.flat("XYZUSDT", TODAY.minusDays(20), TODAY.plusDays(1), 10.0);
        var o = run(RUN.plusSeconds(D / 1000));
        assertThat(o.emissionsOk()).isTrue();
        assertThat(store.state(ShortBookRules.U1).orElseThrow().status()).isEqualTo("STOPPED");
        assertThat(alerts).anyMatch(a -> a.contains("停开新仓"));
        assertThat(store.positions(ShortBookRules.U1)).hasSize(6).allMatch(p -> "LIQUIDATED".equals(p.exitReason()));
    }

    // ---------- K1 市场中性

    /** 60 个老合约，第 k 个的小时波动随 k 增大；BTC 周日收盘 50,000。 */
    void k1World(LocalDate entry) {
        for (int k = 1; k <= 60; k++) {
            String s = String.format("K%02dUSDT", k);
            market.instrument(s, entry.minusDays(400));
            market.turnover.put(s, 5_000_000.0 + k);
            market.hourly.put(s, new double[]{0.001 * k, 10.0, 5_000_000});
            market.flat(s, entry.minusDays(70), entry.plusDays(20), 10.0);
        }
        market.flat("BTCUSDT", entry.minusDays(10), entry.plusDays(20), 50_000);
    }

    @Test
    void k1OpensOnMondayLongBtcShortTheMostVolatileFifthAndARandomBaseline() {
        LocalDate entry = LocalDate.parse("2026-12-13");   // 周日
        k1World(entry);
        // 不是周一：不开
        run(Instant.parse("2026-12-12T00:11:00Z"));
        assertThat(store.positions(ShortBookRules.K1)).isEmpty();
        var o = run(Instant.parse("2026-12-14T00:11:00Z"));
        List<Pos> k1 = store.positions(ShortBookRules.K1);
        assertThat(k1).hasSize(13);
        Pos btc = k1.stream().filter(Pos::isLong).findFirst().orElseThrow();
        assertThat(btc.symbol()).isEqualTo("BTCUSDT");
        assertThat(btc.notional()).isEqualTo(6_000.0);   // 60 个币 → 空 12 个，单币上限 500U，多头腿跟着 6,000U
        assertThat(btc.exitDay()).isEqualTo(entry.plusDays(7));
        List<String> shorts = k1.stream().filter(p -> !p.isLong()).map(Pos::symbol).sorted().toList();
        List<String> expected = new ArrayList<>();
        for (int k = 49; k <= 60; k++) expected.add(String.format("K%02dUSDT", k));
        assertThat(shorts).isEqualTo(expected);
        assertThat(k1.stream().filter(p -> !p.isLong()).mapToDouble(Pos::notional).sum()).isCloseTo(6_000, within(1e-6));
        assertThat(store.positions(ShortBookRules.K1_RANDOM)).hasSize(13);
        assertThat(o.actions()).anyMatch(a -> a.startsWith("K1 开本周仓位"));
        // 同一天再跑一次：不重复开（期间 08:00 有一期 BTC 资金费 0.01%，多头付）
        market.funding("BTCUSDT", ShortBookRules.closeMs(entry) + 8 * 3_600_000L, 0.0001);
        run(Instant.parse("2026-12-14T08:11:00Z"));
        assertThat(store.positions(ShortBookRules.K1)).hasSize(13);

        // 一周后：空头的币跌 10%、BTC 不动、BTC 多头付一期 0.01% 资金费 → 按计划平仓并开下一周
        for (int k = 1; k <= 60; k++) market.bar(String.format("K%02dUSDT", k), entry.plusDays(7), 10, 10, 9, 9.0);
        run(Instant.parse("2026-12-21T00:11:00Z"));
        List<Pos> week1 = store.positions(ShortBookRules.K1).stream().filter(p -> p.entryDay().equals(entry)).toList();
        assertThat(week1).allMatch(p -> "PLANNED".equals(p.exitReason()));
        Pos btcClosed = week1.stream().filter(Pos::isLong).findFirst().orElseThrow();
        assertThat(btcClosed.pnlUsdt()).isCloseTo(-6_000 * ShortBookRules.COST - 0.6, within(1e-6));
        Pos sh = week1.stream().filter(p -> !p.isLong()).findFirst().orElseThrow();
        assertThat(sh.pnlUsdt()).isCloseTo(sh.notional() * (-(9.0 / sh.entryPrice() - 1) - ShortBookRules.COST), within(1e-6));
        assertThat(store.positions(ShortBookRules.K1).stream().filter(p -> p.entryDay().equals(entry.plusDays(7)))).hasSize(13);
    }

    @Test
    void k1ShortsStopAtPlus25PercentInsteadOfRidingToLiquidation() {
        LocalDate entry = LocalDate.parse("2026-12-13");
        k1World(entry);
        run(Instant.parse("2026-12-14T00:11:00Z"));
        Pos sh = store.positions(ShortBookRules.K1).stream().filter(p -> !p.isLong()).findFirst().orElseThrow();
        double e = sh.entryPrice();
        market.bar(sh.symbol(), entry.plusDays(2), e, e * 2.5, e, e * 2.2);   // 当天最高涨到 2.5 倍
        run(Instant.parse("2026-12-16T00:11:00Z"));
        Pos after = store.position(sh.id()).orElseThrow();
        assertThat(after.exitReason()).isEqualTo("STOPPED");
        assertThat(after.exitPrice()).isCloseTo(e * 1.25, within(1e-9));
        assertThat(after.pnlUsdt()).isCloseTo(sh.notional() * (-0.25 - ShortBookRules.COST), within(1e-6));
        // BTC 多头腿不受影响
        assertThat(store.positions(ShortBookRules.K1).stream().filter(Pos::isLong).allMatch(Pos::open)).isTrue();
    }

    @Test
    void k1GapAboveDoubleLosesOnlyThatCoinsMarginAndLeavesTheRestOpen() {
        LocalDate entry = LocalDate.parse("2026-12-13");
        k1World(entry);
        run(Instant.parse("2026-12-14T00:11:00Z"));
        Pos sh = store.positions(ShortBookRules.K1_STOP_ONLY).stream().filter(p -> !p.isLong()).findFirst().orElseThrow();
        double e = sh.entryPrice();
        market.bar(sh.symbol(), entry.plusDays(2), e * 3, e * 3.2, e * 2.9, e * 3.1);   // 一开盘就跳到 3 倍
        run(Instant.parse("2026-12-16T00:11:00Z"));
        Pos after = store.position(sh.id()).orElseThrow();
        assertThat(after.exitReason()).isEqualTo("LIQUIDATED");
        assertThat(after.pnlUsdt()).isGreaterThanOrEqualTo(-sh.notional() * (1 + 2 * ShortBookRules.COST) - 1e-6);
        assertThat(sh.notional()).isLessThanOrEqualTo(ShortBookRules.K1_MAX_SHORT_EACH);
        // 其余空单和 BTC 多头腿都不受影响
        assertThat(store.positions(ShortBookRules.K1_STOP_ONLY).stream().filter(p -> p.id() != sh.id()).allMatch(Pos::open)).isTrue();
    }

    @Test
    void k1BreakerClosesTheBookAtA4000LossAndPausesFourWeeks() {
        LocalDate entry = LocalDate.parse("2026-12-13");
        k1World(entry);
        run(Instant.parse("2026-12-14T00:11:00Z"));
        assertThat(store.positions(ShortBookRules.K1_STOP_ONLY)).hasSize(13);
        // BTC 腰斩（多头腿 6,000U −3,000）、空头的币从约 9.4 涨到 11.6（约 +23%，没到 25% 止损，12 × 500U 约 −1,350）→ 合计亏 > 4,000U
        market.flat("BTCUSDT", entry.plusDays(2), entry.plusDays(20), 25_000);
        for (int k = 1; k <= 60; k++) market.flat(String.format("K%02dUSDT", k), entry.plusDays(2), entry.plusDays(20), 11.6);
        Instant trip = Instant.parse("2026-12-16T00:11:00Z");
        var o = run(trip);
        assertThat(store.positions(ShortBookRules.K1_STOP_ONLY)).hasSize(13).allMatch(p -> "BREAKER".equals(p.exitReason()));
        assertThat(o.actions()).anyMatch(x -> x.contains("K1S") && x.contains("全部平仓"));
        assertThat(service.k1Paused(ShortBookRules.K1_STOP_ONLY, trip)).isTrue();
        // 下周一停着：K1S 不开新仓；账本仍是 ACTIVE（不是永久停）
        run(Instant.parse("2026-12-21T00:11:00Z"));
        assertThat(store.positions(ShortBookRules.K1_STOP_ONLY)).hasSize(13);
        assertThat(store.state(ShortBookRules.K1_STOP_ONLY).orElseThrow().status()).isEqualTo("ACTIVE");
        // 4 周后恢复
        assertThat(service.k1Paused(ShortBookRules.K1_STOP_ONLY, trip.plus(java.time.Duration.ofDays(28)))).isFalse();
        // 别的账本不受影响：U1 / N3 状态不变
        assertThat(store.state(ShortBookRules.U1).orElseThrow().status()).isEqualTo("ACTIVE");
    }

    @Test
    void k1AltSeasonGateClosesEverythingAndBlocksNewWeeks() {
        LocalDate entry = LocalDate.parse("2026-12-13");
        k1World(entry);
        run(Instant.parse("2026-12-14T00:11:00Z"));
        assertThat(store.positions(ShortBookRules.K1)).hasSize(13);
        // 之后山寨普涨：60 个币 12-15 收盘全部站上 50 日线 → 12-16 开关打开，K1 / K1R 全部按 12-15 收盘平仓
        for (int k = 1; k <= 60; k++) market.flat(String.format("K%02dUSDT", k), entry.plusDays(1), entry.plusDays(20), 11.0);
        var o = run(Instant.parse("2026-12-16T00:11:00Z"));
        assertThat(store.positions(ShortBookRules.K1)).allMatch(p -> "GATE".equals(p.exitReason()));
        assertThat(store.positions(ShortBookRules.K1_RANDOM)).allMatch(p -> !p.open());
        assertThat(o.actions()).anyMatch(a -> a.contains("山寨季开关平仓"));
        // K1S 没有开关：照常持有
        assertThat(store.positions(ShortBookRules.K1_STOP_ONLY)).hasSize(13).allMatch(Pos::open);
        // 下周一开关仍然打开：K1 不开新仓，K1S 照常平掉旧仓、开新一周
        run(Instant.parse("2026-12-21T00:11:00Z"));
        assertThat(store.positions(ShortBookRules.K1)).hasSize(13);
        assertThat(store.positions(ShortBookRules.K1_STOP_ONLY)).hasSize(26);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM short_book_event WHERE book = 'K1' AND type = 'GATE'").query(Long.class).single()).isEqualTo(3);
    }

    @Test
    void k1SkipsTheWeekWhenThePoolIsTooThin() {
        LocalDate entry = LocalDate.parse("2026-12-13");
        k1World(entry);
        for (int k = 1; k <= 20; k++) market.hourly.remove(String.format("K%02dUSDT", k));   // 只剩 40 个有小时线
        var o = run(Instant.parse("2026-12-14T00:11:00Z"));
        assertThat(store.positions(ShortBookRules.K1)).isEmpty();
        assertThat(o.problems()).anyMatch(p -> p.contains("可做池只有 40"));
    }

    @Test
    void longLegMathAndLiquidationOnlyForShorts() {
        assertThat(ShortBookRules.longNet(100, 110, -0.001)).isCloseTo(0.1 - 0.001 - ShortBookRules.COST, within(1e-12));
        assertThat(ShortBookRules.longNet(100, 1, 0)).isEqualTo(-0.99 - ShortBookRules.COST);
        assertThat(ShortBookRules.k1EntryDayFor(LocalDate.parse("2026-12-14"))).isEqualTo(LocalDate.parse("2026-12-13"));
        assertThat(ShortBookRules.k1EntryDayFor(LocalDate.parse("2026-12-15"))).isNull();
        List<Double> c = new ArrayList<>();
        for (int i = 0; i < 200; i++) c.add(i % 2 == 0 ? 101.0 : 99.0);
        assertThat(ShortBookRules.hourlyVol(c, 168)).isGreaterThan(1.9);
        assertThat(ShortBookRules.hourlyVol(c.subList(0, 50), 168)).isNaN();
    }

    // ---------- 假数据源

    static final class FakeMarket implements PerpMarket {
        final List<PerpInstrument> instruments = new ArrayList<>();
        final Map<String, Map<Long, Kline>> bars = new HashMap<>();
        final Map<String, List<FundingRate>> funding = new HashMap<>();
        final java.util.Set<String> down = new java.util.HashSet<>();
        boolean instrumentsDown;
        long now = Long.MAX_VALUE;

        void instrument(String symbol, LocalDate launch) {
            instruments.add(new PerpInstrument(symbol, symbol.replace("USDT", ""), "USDT", "LinearPerpetual", "Trading", ms(launch)));
        }

        void bar(String symbol, LocalDate day, double o, double h, double l, double c) {
            bars.computeIfAbsent(symbol, k -> new java.util.TreeMap<>()).put(ms(day), new Kline(ms(day), o, h, l, c, 1000, ms(day) + D - 1));
        }

        void flat(String symbol, LocalDate from, LocalDate to, double px) {
            for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) bar(symbol, d, px, px, px, px);
        }

        void funding(String symbol, long t, double rate) {
            funding.computeIfAbsent(symbol, k -> new ArrayList<>()).add(new FundingRate(t, rate));
        }

        @Override
        public List<PerpInstrument> instruments() {
            if (instrumentsDown) throw new MarketDataException("down");
            return instruments;
        }

        @Override
        public List<Kline> dailyKlines(String symbol, int limit) {
            if (down.contains(symbol)) throw new MarketDataException("down " + symbol);
            List<Kline> all = new ArrayList<>(bars.getOrDefault(symbol, Map.of()).values().stream()
                    .filter(k -> k.openTime() <= now).toList());
            return all.subList(Math.max(0, all.size() - limit), all.size());
        }

        final Map<String, Double> turnover = new HashMap<>();
        /** 合约 → 小时收益振幅（每小时 ±amp 交替），价格围绕 px。 */
        final Map<String, double[]> hourly = new HashMap<>();

        @Override
        public Map<String, Double> turnover24h() {
            return turnover;
        }

        @Override
        public List<Kline> hourlyKlines(String symbol, long endMs, int limit) {
            double[] h = hourly.get(symbol);
            if (h == null) return List.of();
            List<Kline> out = new ArrayList<>();
            long end = Math.min(endMs, now) / 3_600_000L * 3_600_000L;
            for (int i = limit - 1; i >= 0; i--) {
                long t = end - i * 3_600_000L;
                double c = h[1] * (1 + (Math.floorMod(t / 3_600_000L, 2) == 0 ? h[0] : -h[0]));
                out.add(new Kline(t, c, c, c, c, h[2] / 24, t + 3_599_999L));
            }
            return out;
        }

        @Override
        public List<FundingRate> funding(String symbol, long startMs, long endMs) {
            if (down.contains(symbol)) throw new MarketDataException("down " + symbol);
            return funding.getOrDefault(symbol, List.of()).stream()
                    .filter(f -> f.timeMs() >= startMs && f.timeMs() <= endMs && f.timeMs() <= now).toList();
        }
    }

    static final class FakeUnlocks implements UnlockSource {
        final List<IndexEntry> entries = new ArrayList<>();
        final Map<String, JsonNode> files = new HashMap<>();
        final List<String> protocolCalls = new ArrayList<>();
        boolean fail;

        @Override
        public List<IndexEntry> index(LocalDate from, LocalDate to) {
            if (fail) throw new ShortBookDataException("down");
            return entries;
        }

        @Override
        public JsonNode protocol(String slug) {
            if (fail) throw new ShortBookDataException("down");
            protocolCalls.add(slug);
            JsonNode n = files.get(slug);
            if (n == null) throw new ShortBookDataException("404", null, true);
            return n;
        }
    }

    @Test
    void retiredBookOpensNothingNewButClosesWhatItHoldsOnSchedule() {
        LocalDate first = TODAY.minusDays(2);
        market.instrument("NEWUSDT", first);
        market.flat("NEWUSDT", first, TODAY.plusDays(40), 3.0);
        run(RUN);
        assertThat(store.positions(ShortBookRules.N3)).hasSize(1);
        service.setRetired("N3=用户决定");
        LocalDate next = TODAY.plusDays(1);
        market.instrument("NEW2USDT", first.plusDays(1));
        market.flat("NEW2USDT", first.plusDays(1), TODAY.plusDays(1), 3.0);
        run(Instant.ofEpochMilli(ms(next)).plusSeconds(660));
        assertThat(store.positions(ShortBookRules.N3)).hasSize(1);
        assertThat(store.positions(ShortBookRules.N3_RANDOM)).hasSize(1);
        assertThat(store.state(ShortBookRules.N3).orElseThrow().active()).isFalse();
        assertThat(store.state(ShortBookRules.N3).orElseThrow().note()).contains("用户停用").contains("用户决定");
        assertThat(store.state(ShortBookRules.U1).orElseThrow().active()).isTrue();
        run(Instant.ofEpochMilli(ms(first.plusDays(31))).plusSeconds(660));
        assertThat(store.positions(ShortBookRules.N3).get(0).status()).isEqualTo("CLOSED");
    }
}
