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

    /** @return 这条记录的 id（调用方 LiveOrderService.submit 是 synchronized 的，按信号取最新一条即可） */
    public long recordOrder(OrderIntent o, String mode, GuardDecision d, Instant now) {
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
        return jdbc.sql("SELECT MAX(id) FROM live_dry_run_order WHERE signal_id = :s").param("s", String.valueOf(o.signalId()))
                .query(Long.class).single();
    }

    /** 交易所明确拒绝了这笔单（retCode ≠ 0）：不算已接受，不计入持仓、额度和余额核对。 */
    public void markSendFailed(long id, String error) {
        jdbc.sql("UPDATE live_dry_run_order SET decision = 'SEND_FAILED', send_error = :e WHERE id = :id")
                .param("e", error).param("id", id).update();
    }

    /** 已发出、成交结果还没确认（包括发送时网络出错、不知道交易所收没收到）。 */
    public void markPending(long id, String error) {
        jdbc.sql("UPDATE live_dry_run_order SET fill_status = 'PENDING', send_error = :e WHERE id = :id")
                .param("e", error).param("id", id).update();
    }

    /** 交易所回报的最终成交（数量、成交额、各币种手续费）。 */
    public void recordFill(long id, String status, BigDecimal qty, BigDecimal usdt, Map<String, BigDecimal> fees) {
        jdbc.sql("UPDATE live_dry_run_order SET fill_status = :st, filled_qty = :q, filled_usdt = :u, fees = :f WHERE id = :id")
                .param("st", status).param("q", qty.doubleValue()).param("u", usdt.doubleValue())
                .param("f", BalanceReconciler.encode(fees)).param("id", id).update();
    }

    /** 成交结果未确认的真钱单。 */
    public record PendingOrder(long id, String signalId, Instant createdAt) {
    }

    public List<PendingOrder> pendingFills() {
        return jdbc.sql("SELECT id, signal_id, created_at FROM live_dry_run_order WHERE mode = 'LIVE' AND fill_status = 'PENDING' ORDER BY id")
                .query((rs, i) -> new PendingOrder(rs.getLong(1), rs.getString(2), Instant.from(TS.parse(rs.getString(3))))).list();
    }

    /** 当前最大的下单记录 id（记账基准建立时记下，之前的单已经反映在基准余额里）。 */
    public long maxOrderId() {
        return jdbc.sql("SELECT COALESCE(MAX(id), 0) FROM live_dry_run_order").query(Long.class).single();
    }

    public boolean alreadyAccepted(String signalId) {
        if (signalId == null) return false;
        return jdbc.sql("SELECT COUNT(*) FROM live_dry_run_order WHERE signal_id = :s AND decision = 'ACCEPTED'")
                .param("s", signalId).query(Integer.class).single() > 0;
    }

    /** 策略当前持仓金额（按成本：已接受的买入 − 卖出，不低于 0）。 */
    public BigDecimal strategyExposure(String strategy, String mode) {
        Double v = jdbc.sql("""
                SELECT COALESCE(SUM(CASE side WHEN 'BUY' THEN COALESCE(filled_usdt, notional_usdt)
                                         ELSE -COALESCE(filled_usdt, notional_usdt) END), 0)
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
        return netEffect(mode, 0);
    }

    /**
     * 某个模式下 id &gt; afterId 的已接受单对余额的影响（币种 → 数量变化）。
     * 演练单按计划数量算；真钱单按交易所回报的实际成交和手续费算（成交结果未确认的不计入，余额核对会先等它们确认）。
     */
    public Map<String, BigDecimal> netEffect(String mode, long afterId) {
        Map<String, BigDecimal> m = new HashMap<>();
        boolean live = "LIVE".equals(mode);
        jdbc.sql("""
                SELECT symbol, side, qty, notional_usdt, fill_status, filled_qty, filled_usdt, fees FROM live_dry_run_order
                WHERE mode = :m AND decision = 'ACCEPTED' AND id > :after
                """)
                .param("m", mode).param("after", afterId)
                .query((rs, i) -> {
                    if (live && (rs.getString("fill_status") == null || "PENDING".equals(rs.getString("fill_status")))) return null;
                    String sym = rs.getString("symbol");
                    String base = sym.endsWith("USDT") ? sym.substring(0, sym.length() - 4) : sym;
                    BigDecimal q = BigDecimal.valueOf(rs.getDouble(live ? "filled_qty" : "qty"));
                    BigDecimal n = BigDecimal.valueOf(rs.getDouble(live ? "filled_usdt" : "notional_usdt"));
                    boolean buy = "BUY".equals(rs.getString("side"));
                    m.merge("USDT", buy ? n.negate() : n, BigDecimal::add);
                    m.merge(base, buy ? q : q.negate(), BigDecimal::add);
                    String fees = rs.getString("fees");
                    if (live && fees != null) BalanceReconciler.decode(fees).forEach((c, f) -> m.merge(c, f.negate(), BigDecimal::add));
                    return null;
                }).list();
        return m;
    }

    public int orderCount() {
        return jdbc.sql("SELECT COUNT(*) FROM live_dry_run_order").query(Integer.class).single();
    }
}
