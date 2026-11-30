package com.trendpilot.live;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import com.trendpilot.support.TestData;

/** 真钱门槛测试的公共工具：独立 SQLite（target/test-data 下）、固定时钟、常用配置。 */
final class LiveTestSupport {

    /** 固定时钟：所有测试都用这个时间，不依赖机器时间。 */
    static final Instant NOW = Instant.parse("2026-12-01T03:00:00Z");

    private LiveTestSupport() {
    }

    static JdbcClient db() {
        String url = "jdbc:sqlite:" + TestData.dataDir().resolve("live.db").toAbsolutePath();
        Flyway.configure().dataSource(url, null, null).outOfOrder(true).locations("classpath:db/migration").load().migrate();
        DriverManagerDataSource ds = new DriverManagerDataSource(url);
        ds.setDriverClassName("org.sqlite.JDBC");
        return JdbcClient.create(ds);
    }

    static LiveStore store() {
        return new LiveStore(db());
    }

    /** 启用的演练配置：白名单 BTCUSDT，策略 BTC-DAILY 资金 5,000 U，其余为默认值。 */
    static LiveProperties enabledDryRun() {
        return props(true, true, null, null);
    }

    static LiveProperties props(boolean enabled, boolean dryRun, String apiKey, String apiSecret) {
        return new LiveProperties(enabled, dryRun, null, List.of("BTCUSDT"), Map.of("BTC-DAILY", new BigDecimal("5000")),
                null, null, null, null, null, null, null, null, null, null, null, null, null, apiKey, apiSecret, null, null, null, null);
    }

    static OrderIntent buy(String signal, String qty, String price) {
        return new OrderIntent(signal, "BTC-DAILY", "BYBIT", "BTCUSDT", Side.BUY, new BigDecimal(qty), new BigDecimal(price),
                new BigDecimal(price), NOW.minusSeconds(5));
    }

    static BigDecimal d(String v) {
        return new BigDecimal(v);
    }
}
