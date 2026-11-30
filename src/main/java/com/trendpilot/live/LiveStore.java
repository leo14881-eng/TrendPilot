package com.trendpilot.live;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 真钱门槛自己的表（live_state、live_event、live_dry_run_order），不读写任何影子账本。 */
@Repository
public class LiveStore {

    static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final JdbcClient jdbc;

    public LiveStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 固定宽度的 UTC 时间，按字符串比较即按时间比较。 */
    static String ts(Instant t) {
        return TS.format(t);
    }

    public Optional<String> get(String key) {
        return jdbc.sql("SELECT value FROM live_state WHERE key = :k").param("k", key).query(String.class).optional();
    }

    public void put(String key, String value, Instant now) {
        jdbc.sql("INSERT OR REPLACE INTO live_state(key, value, updated_at) VALUES (:k, :v, :t)")
                .param("k", key).param("v", value).param("t", ts(now)).update();
    }

    public void remove(String key) {
        jdbc.sql("DELETE FROM live_state WHERE key = :k").param("k", key).update();
    }

    public void event(Instant at, String kind, String detail) {
        jdbc.sql("INSERT INTO live_event(at, kind, detail) VALUES (:a, :k, :d)")
                .param("a", ts(at)).param("k", kind).param("d", detail).update();
    }

    public List<String> eventKinds() {
        return jdbc.sql("SELECT kind FROM live_event ORDER BY id").query(String.class).list();
    }

    public void recordOrder(OrderIntent o, String mode, GuardDecision d, Instant now) {
        BigDecimal n = o.notional();
        jdbc.sql("""
                INSERT INTO live_dry_run_order(signal_id, strategy, venue, symbol, side, qty, price, notional_usdt,
                    market_last, market_at, mode, decision, reasons, created_at)
                VALUES (:sig, :st, :v, :sym, :side, :q, :p, :n, :ml, :ma, :mode, :dec, :rs, :t)
                """)
                .param("sig", String.valueOf(o.signalId()))
                .param("st", String.valueOf(o.strategy()))
                .param("v", String.valueOf(o.venue()))
                .param("sym", String.valueOf(o.symbol()))
                .param("side", String.valueOf(o.side()))
                .param("q", o.qty() == null ? null : o.qty().doubleValue())
                .param("p", o.price() == null ? null : o.price().doubleValue())
                .param("n", n == null ? null : n.doubleValue())
                .param("ml", o.marketLast() == null ? null : o.marketLast().doubleValue())
                .param("ma", o.marketAt() == null ? null : ts(o.marketAt()))
                .param("mode", mode)
                .param("dec", d.accepted() ? "ACCEPTED" : "REJECTED")
                .param("rs", d.reasonText())
                .param("t", ts(now))
                .update();
    }

    public boolean alreadyAccepted(String signalId) {
        if (signalId == null) return false;
        return jdbc.sql("SELECT COUNT(*) FROM live_dry_run_order WHERE signal_id = :s AND decision = 'ACCEPTED'")
                .param("s", signalId).query(Integer.class).single() > 0;
    }

    /** 策略当前持仓金额（按成本：已接受的买入 − 卖出，不低于 0）。 */
    public BigDecimal strategyExposure(String strategy, String mode) {
        Double v = jdbc.sql("""
                SELECT COALESCE(SUM(CASE side WHEN 'BUY' THEN notional_usdt ELSE -notional_usdt END), 0)
                FROM live_dry_run_order WHERE strategy = :s AND mode = :m AND decision = 'ACCEPTED'
                """).param("s", strategy).param("m", mode).query(Double.class).single();
        return BigDecimal.valueOf(Math.max(0, v));
    }

    public record Daily(int orders, BigDecimal usdt) {
    }

    /** 从 since 起已接受的单数和金额。 */
    public Daily daily(Instant since) {
        return jdbc.sql("""
                SELECT COUNT(*) AS n, COALESCE(SUM(notional_usdt), 0) AS u
                FROM live_dry_run_order WHERE decision = 'ACCEPTED' AND created_at >= :t
                """).param("t", ts(since))
                .query((rs, i) -> new Daily(rs.getInt("n"), BigDecimal.valueOf(rs.getDouble("u")))).single();
    }

    /** 演练模式下已接受的单对余额的影响（交易所里没有真的成交，检查余额时要扣掉）。 */
    public Map<String, BigDecimal> dryRunNetEffect() {
        return netEffect("DRY_RUN");
    }

    /** 某个模式下已接受的单对余额的影响（币种 → 数量变化）。 */
    public Map<String, BigDecimal> netEffect(String mode) {
        Map<String, BigDecimal> m = new HashMap<>();
        jdbc.sql("SELECT symbol, side, qty, notional_usdt FROM live_dry_run_order WHERE mode = :m AND decision = 'ACCEPTED'")
                .param("m", mode)
                .query((rs, i) -> {
                    String sym = rs.getString("symbol");
                    String base = sym.endsWith("USDT") ? sym.substring(0, sym.length() - 4) : sym;
                    BigDecimal q = BigDecimal.valueOf(rs.getDouble("qty"));
                    BigDecimal n = BigDecimal.valueOf(rs.getDouble("notional_usdt"));
                    boolean buy = "BUY".equals(rs.getString("side"));
                    m.merge("USDT", buy ? n.negate() : n, BigDecimal::add);
                    m.merge(base, buy ? q : q.negate(), BigDecimal::add);
                    return null;
                }).list();
        return m;
    }

    public int orderCount() {
        return jdbc.sql("SELECT COUNT(*) FROM live_dry_run_order").query(Integer.class).single();
    }
}
