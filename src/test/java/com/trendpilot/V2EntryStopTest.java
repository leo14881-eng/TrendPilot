package com.trendpilot;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.trendpilot.job.AppState;
import com.trendpilot.job.DiscoveryJob;
import com.trendpilot.job.V2EntryStop;
import com.trendpilot.market.Markets;
import com.trendpilot.market.Venue;
import com.trendpilot.notify.Notifier;
import com.trendpilot.portfolio.ObservationBook;
import com.trendpilot.portfolio.ShadowBook;
import com.trendpilot.research.CoinGeckoClient;
import com.trendpilot.research.ResearchService;
import com.trendpilot.support.FakeMarket;
import com.trendpilot.support.TestData;

/** V2 净值回撤超过 25% 或用户停用时不开新仓；V1 观察不受影响；触发后不自动恢复。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
class V2EntryStopTest {

    static final Path dataDir = TestData.dataDir();
    static final Instant T0 = Instant.parse("2026-10-14T10:17:00Z");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("trendpilot.data-dir", () -> dataDir.toString());
        r.add("trendpilot.telegram.bot-token", () -> "");
        r.add("trendpilot.telegram.chat-id", () -> "");
    }

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        FakeMarket fakeMarket() {
            return new FakeMarket();
        }

        @Bean
        FakeMarket bybitMarket() {
            return new FakeMarket(Venue.BYBIT);
        }
    }

    @Autowired FakeMarket market;
    @Autowired Markets markets;
    @Autowired DiscoveryJob discovery;
    @Autowired V2EntryStop stop;
    @Autowired ShadowBook book;
    @Autowired ObservationBook v1;
    @Autowired AppState state;
    @Autowired Notifier notifier;
    @Autowired ResearchService research;
    @Autowired JdbcClient jdbc;

    @BeforeEach
    void reset() {
        market.reset();
        markets.invalidate();
        for (String t : List.of("position", "shadow_event", "early_seen", "app_state", "v1_position", "equity_curve", "notification_outbox")) {
            jdbc.sql("DELETE FROM " + t).update();
        }
        Instant fresh = Instant.parse("2026-12-31T00:00:00Z");
        research.saveIdentity(Venue.BINANCE, List.of(new CoinGeckoClient.ExchangeTicker("ABC", "USDT", "abc-coin"),
                new CoinGeckoClient.ExchangeTicker("STKX", "USDT", "stkx-coin")), fresh);
        research.saveCategory("tokenized-stock", List.of("stkx-coin"), fresh);
        market.put("BTCUSDT", 1.0, TestData.flatQuarters(T0, 60000), TestData.book("BTCUSDT", 60000, 1, 100, T0));
        market.put("ABCUSDT", 5.0, TestData.strongQuarters(T0), TestData.book("ABCUSDT", 104, 2, 100, T0));
        for (String s : new String[]{"AAAUSDT", "BBXUSDT", "CCCUSDT"}) market.put(s, 2.0, TestData.flatQuarters(T0, 10), null);
    }

    private void equity(String at, double total) {
        jdbc.sql("INSERT INTO equity_curve(book, at, realized, unrealized) VALUES ('V2', :a, :r, 0)").param("a", at).param("r", total).update();
    }

    @Test
    void belowTheLimitV2BuysAsBefore() {
        // 高点 +4,000（净值 24,000），现在 0（20,000）：回撤 16.7%
        equity("2026-10-12T00:00:00Z", 0);
        equity("2026-10-13T00:00:00Z", 4000);
        assertThat(discovery.runOnce(T0).entries()).containsExactly("BUY:ABCUSDT");
        assertThat(state.get(V2EntryStop.STATUS_KEY)).contains("");
    }

    @Test
    void drawdownAboveAQuarterStopsV2OnlyAndStays() {
        // 高点 +7,000（净值 27,000），现在 0（20,000）：回撤 25.9%
        equity("2026-10-12T00:00:00Z", 0);
        equity("2026-10-13T00:00:00Z", 7000);
        DiscoveryJob.Report r = discovery.runOnce(T0);
        assertThat(r.entries()).isEmpty();
        assertThat(book.positions()).isEmpty();
        assertThat(r.v1Entries()).isNotEmpty();
        assertThat(v1.positions()).isNotEmpty();
        assertThat(state.get(V2EntryStop.STATUS_KEY).orElseThrow()).contains("25.9%").contains("25%");
        // 净值回来了也不自动恢复
        jdbc.sql("DELETE FROM equity_curve").update();
        assertThat(stop.check(T0.plusSeconds(3600))).isPresent();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM notification_outbox WHERE event_key = 'v2:entry-stop'").query(Integer.class).single())
                .isLessThanOrEqualTo(1);
    }

    @Test
    void userStopNoteStopsEntriesWithoutAnyDrawdown() {
        V2EntryStop user = new V2EntryStop(jdbc, state, notifier, book, "用户停用");
        assertThat(user.check(T0)).contains("用户停用");
        assertThat(stop.check(T0)).isEmpty();   // 去掉配置就恢复（没有触发过回撤）
    }

    @Test
    void unreadableEquityMeansNoEntryThisRound() {
        jdbc.sql("ALTER TABLE equity_curve RENAME TO equity_curve_x").update();
        try {
            assertThat(stop.check(T0)).isPresent();
        } finally {
            jdbc.sql("ALTER TABLE equity_curve_x RENAME TO equity_curve").update();
        }
        assertThat(stop.check(T0)).isEmpty();
    }
}
