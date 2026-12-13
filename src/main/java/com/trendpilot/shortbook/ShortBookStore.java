package com.trendpilot.shortbook;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.trendpilot.market.BybitClient.PerpInstrument;

/** 影子做空账本自己的表（short_book_*、unlock_event、unlock_index_cliff、perp_instrument），不读写任何其他账本。 */
@Component
public class ShortBookStore {

    public record Pos(long id, String book, String eventKey, String symbol, Long pairId, LocalDate entryDay, LocalDate exitDay,
                      double entryPrice, double notional, double qty, String openedAt, double fundingUsdt, int fundingCount,
                      long fundingUntilMs, Double maxHigh, Double markPrice, double markNet, String status, Double exitPrice,
                      String exitReason, Double pnlUsdt, String closedAt, String detail, String side) {
        public boolean open() {
            return "OPEN".equals(status);
        }

        /** K1 的 BTC 多头腿；其余都是空单。 */
        public boolean isLong() {
            return "LONG".equals(side);
        }
    }

    public record State(String book, String status, String startedAt, double navPeak, String stoppedAt, String note) {
        public boolean active() {
            return "ACTIVE".equals(status);
        }
    }

    public record Unlock(String slug, LocalDate unlockDay, String symbol, String perp, double tokens, double circBefore,
                         double frac, String fetchedDay) {
    }

    public record Instrument(String symbol, String base, long launchMs, String status, String fetchedAt) {
    }

    private final JdbcClient jdbc;

    public ShortBookStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- 账本状态

    public void ensureBooks(Instant now) {
        for (String b : ShortBookRules.BOOKS) {
            jdbc.sql("INSERT OR IGNORE INTO short_book_state(book, status, started_at, nav_peak) VALUES (:b, 'ACTIVE', :t, :c)")
                    .param("b", b).param("t", now.toString()).param("c", ShortBookRules.CAPITAL).update();
        }
    }

    public Optional<State> state(String book) {
        return jdbc.sql("SELECT book, status, started_at, nav_peak, stopped_at, note FROM short_book_state WHERE book = :b")
                .param("b", book)
                .query((rs, n) -> new State(rs.getString(1), rs.getString(2), rs.getString(3), rs.getDouble(4), rs.getString(5),
                        rs.getString(6)))
                .optional();
    }

    public void updatePeak(String book, double peak) {
        jdbc.sql("UPDATE short_book_state SET nav_peak = :p WHERE book = :b").param("p", peak).param("b", book).update();
    }

    public void stop(String book, Instant now, String note) {
        jdbc.sql("UPDATE short_book_state SET status = 'STOPPED', stopped_at = :t, note = :n WHERE book = :b AND status = 'ACTIVE'")
                .param("t", now.toString()).param("n", note).param("b", book).update();
    }

    // ---------- 仓位

    private static final String POS_COLS = """
            id, book, event_key, symbol, pair_id, entry_day, exit_day, entry_price, notional, qty, opened_at, funding_usdt,
            funding_count, funding_until_ms, max_high, mark_price, mark_net, status, exit_price, exit_reason, pnl_usdt, closed_at, detail,
            side
            """;

    private static Pos pos(java.sql.ResultSet rs) throws java.sql.SQLException {
        long pair = rs.getLong(5);
        Long pairId = rs.wasNull() ? null : pair;
        double mh = rs.getDouble(15);
        Double maxHigh = rs.wasNull() ? null : mh;
        double mp = rs.getDouble(16);
        Double mark = rs.wasNull() ? null : mp;
        double xp = rs.getDouble(19);
        Double exit = rs.wasNull() ? null : xp;
        double pn = rs.getDouble(21);
        Double pnl = rs.wasNull() ? null : pn;
        return new Pos(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), pairId, LocalDate.parse(rs.getString(6)),
                LocalDate.parse(rs.getString(7)), rs.getDouble(8), rs.getDouble(9), rs.getDouble(10), rs.getString(11),
                rs.getDouble(12), rs.getInt(13), rs.getLong(14), maxHigh, mark, rs.getDouble(17), rs.getString(18), exit,
                rs.getString(20), pnl, rs.getString(22), rs.getString(23), rs.getString(24));
    }

    public List<Pos> open() {
        return jdbc.sql("SELECT " + POS_COLS + " FROM short_book_position WHERE status = 'OPEN' ORDER BY id")
                .query((rs, n) -> pos(rs)).list();
    }

    public List<Pos> positions(String book) {
        return jdbc.sql("SELECT " + POS_COLS + " FROM short_book_position WHERE book = :b ORDER BY id")
                .param("b", book).query((rs, n) -> pos(rs)).list();
    }

    public Optional<Pos> position(long id) {
        return jdbc.sql("SELECT " + POS_COLS + " FROM short_book_position WHERE id = :id").param("id", id)
                .query((rs, n) -> pos(rs)).optional();
    }

    public boolean exists(String book, String eventKey) {
        return jdbc.sql("SELECT COUNT(*) FROM short_book_position WHERE book = :b AND event_key = :k")
                .param("b", book).param("k", eventKey).query(Long.class).single() > 0;
    }

    @Transactional
    public long openPosition(String book, String eventKey, String symbol, Long pairId, LocalDate entryDay, LocalDate exitDay,
                             double entryPrice, Instant now, String detail) {
        return openPosition(book, eventKey, symbol, pairId, entryDay, exitDay, entryPrice, ShortBookRules.NOTIONAL, "SHORT", now, detail);
    }

    @Transactional
    public long openPosition(String book, String eventKey, String symbol, Long pairId, LocalDate entryDay, LocalDate exitDay,
                             double entryPrice, double notional, String side, Instant now, String detail) {
        jdbc.sql("""
                INSERT INTO short_book_position(book, event_key, symbol, pair_id, entry_day, exit_day, entry_price, notional, qty,
                    opened_at, funding_until_ms, status, mark_price, mark_net, marked_at, detail, side)
                VALUES (:b, :k, :s, :p, :ed, :xd, :px, :n, :q, :t, :fu, 'OPEN', :px, :mn, :t, :d, :side)
                """).param("side", side).param("b", book).param("k", eventKey).param("s", symbol).param("p", pairId)
                .param("ed", entryDay.toString()).param("xd", exitDay.toString()).param("px", entryPrice).param("n", notional)
                .param("q", notional / entryPrice).param("t", now.toString()).param("fu", ShortBookRules.closeMs(entryDay))
                .param("mn", -ShortBookRules.COST * notional).param("d", detail).update();
        long id = jdbc.sql("SELECT last_insert_rowid()").query(Long.class).single();
        event(book, now, "OPEN", symbol, notional, String.format(java.util.Locale.ROOT, "%s 开%s %.8g（%s 收盘），计划 %s 收盘平仓；%s",
                eventKey, "LONG".equals(side) ? "多" : "空", entryPrice, entryDay, exitDay, detail == null ? "" : detail));
        return id;
    }

    public void addFunding(Pos p, double usdt, int count, long untilMs, Instant now) {
        jdbc.sql("""
                UPDATE short_book_position SET funding_usdt = funding_usdt + :u, funding_count = funding_count + :c,
                    funding_until_ms = :until WHERE id = :id
                """).param("u", usdt).param("c", count).param("until", untilMs).param("id", p.id()).update();
        if (count > 0) event(p.book(), now, "FUNDING", p.symbol(), usdt, count + " 期，计到 " + Instant.ofEpochMilli(untilMs));
    }

    public void mark(long id, Double maxHigh, double price, double net, Instant now) {
        jdbc.sql("UPDATE short_book_position SET max_high = :h, mark_price = :p, mark_net = :n, marked_at = :t WHERE id = :id")
                .param("h", maxHigh).param("p", price).param("n", net).param("t", now.toString()).param("id", id).update();
    }

    public void close(Pos p, double exitPrice, String reason, double pnl, Instant now, String note) {
        jdbc.sql("""
                UPDATE short_book_position SET status = 'CLOSED', exit_price = :x, exit_reason = :r, pnl_usdt = :pnl, closed_at = :t,
                    mark_price = :x, mark_net = 0, marked_at = :t, detail = COALESCE(detail, '') || :note
                WHERE id = :id AND status = 'OPEN'
                """).param("x", exitPrice).param("r", reason).param("pnl", pnl).param("t", now.toString())
                .param("note", note == null ? "" : "；" + note).param("id", p.id()).update();
        event(p.book(), now, "LIQUIDATED".equals(reason) ? "LIQUIDATION" : "CLOSE", p.symbol(), pnl,
                String.format(java.util.Locale.ROOT, "%s 平仓 %.8g，盈亏 %.2f U%s", p.eventKey(), exitPrice, pnl,
                        note == null ? "" : "（" + note + "）"));
    }

    public double realized(String book) {
        return jdbc.sql("SELECT IFNULL(SUM(pnl_usdt), 0) FROM short_book_position WHERE book = :b AND status = 'CLOSED'")
                .param("b", book).query(Double.class).single();
    }

    public double unrealized(String book) {
        return jdbc.sql("SELECT IFNULL(SUM(mark_net), 0) FROM short_book_position WHERE book = :b AND status = 'OPEN'")
                .param("b", book).query(Double.class).single();
    }

    public void equity(String book, Instant now) {
        jdbc.sql("INSERT INTO short_book_equity(book, at, realized, unrealized) VALUES (:b, :t, :r, :u)")
                .param("b", book).param("t", now.toString()).param("r", realized(book)).param("u", unrealized(book)).update();
    }

    public void event(String book, Instant now, String type, String symbol, Double amount, String detail) {
        jdbc.sql("INSERT INTO short_book_event(book, at, type, symbol, amount, detail) VALUES (:b, :t, :ty, :s, :a, :d)")
                .param("b", book).param("t", now.toString()).param("ty", type).param("s", symbol).param("a", amount)
                .param("d", detail).update();
    }

    /** 当天（UTC）最近一条这类事件的金额字段（K1 山寨季开关存宽度）；没有返回 null。 */
    public Double eventAmountToday(String book, String type, LocalDate today) {
        return jdbc.sql("SELECT amount FROM short_book_event WHERE book = :b AND type = :t AND at >= :d ORDER BY id DESC LIMIT 1")
                .param("b", book).param("t", type).param("d", today.toString()).query(Double.class).optional().orElse(null);
    }

    /** 这个账本最近一条这类事件的金额字段（K1 熔断存恢复时刻的毫秒数）；没有返回 null。 */
    public Double lastEventAmount(String book, String type) {
        return jdbc.sql("SELECT amount FROM short_book_event WHERE book = :b AND type = :t ORDER BY id DESC LIMIT 1")
                .param("b", book).param("t", type).query(Double.class).optional().orElse(null);
    }

    /** 同一类事件当天（UTC）是否已经记过（缺数据之类只记一次）。 */
    public boolean eventToday(String book, String type, LocalDate today) {
        return jdbc.sql("SELECT COUNT(*) FROM short_book_event WHERE book = :b AND type = :t AND at >= :d")
                .param("b", book).param("t", type).param("d", today.toString()).query(Long.class).single() > 0;
    }

    // ---------- 数据源

    public Optional<String> okDay(String source) {
        return jdbc.sql("SELECT ok_day FROM short_book_source WHERE source = :s AND ok_day IS NOT NULL").param("s", source)
                .query(String.class).optional();
    }

    public int triesToday(String source, LocalDate today) {
        return jdbc.sql("SELECT CASE WHEN tries_day = :d THEN tries ELSE 0 END FROM short_book_source WHERE source = :s")
                .param("d", today.toString()).param("s", source).query(Integer.class).optional().orElse(0);
    }

    public void sourceTried(String source, LocalDate today, boolean ok, Instant now, String error) {
        jdbc.sql("INSERT OR IGNORE INTO short_book_source(source, tries) VALUES (:s, 0)").param("s", source).update();
        jdbc.sql("""
                UPDATE short_book_source SET tries = CASE WHEN tries_day = :d THEN tries + 1 ELSE 1 END, tries_day = :d,
                    ok_day = CASE WHEN :ok THEN :d ELSE ok_day END, ok_at = CASE WHEN :ok THEN :t ELSE ok_at END,
                    last_error = :e WHERE source = :s
                """).param("d", today.toString()).param("ok", ok).param("t", now.toString())
                .param("e", error == null ? null : error.length() > 300 ? error.substring(0, 300) : error).param("s", source).update();
    }

    @Transactional
    public void replaceInstruments(Collection<PerpInstrument> list, Instant now) {
        jdbc.sql("DELETE FROM perp_instrument").update();
        for (PerpInstrument i : list) {
            jdbc.sql("INSERT OR REPLACE INTO perp_instrument(symbol, base, launch_ms, status, fetched_at) VALUES (:s, :b, :l, :st, :t)")
                    .param("s", i.symbol()).param("b", i.baseCoin()).param("l", i.launchTimeMs()).param("st", i.status())
                    .param("t", now.toString()).update();
        }
    }

    public List<Instrument> instruments() {
        return jdbc.sql("SELECT symbol, base, launch_ms, status, fetched_at FROM perp_instrument ORDER BY symbol")
                .query((rs, n) -> new Instrument(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4), rs.getString(5)))
                .list();
    }

    public void upsertUnlock(Unlock u, Instant now) {
        jdbc.sql("""
                INSERT OR REPLACE INTO unlock_event(slug, unlock_day, symbol, perp, tokens, circ_before, frac, fetched_day, fetched_at)
                VALUES (:slug, :d, :s, :p, :t, :c, :f, :fd, :at)
                """).param("slug", u.slug()).param("d", u.unlockDay().toString()).param("s", u.symbol()).param("p", u.perp())
                .param("t", u.tokens()).param("c", u.circBefore()).param("f", u.frac()).param("fd", u.fetchedDay())
                .param("at", now.toString()).update();
    }

    public boolean protocolFetchedOn(String slug, LocalDate day) {
        return jdbc.sql("SELECT COUNT(*) FROM unlock_event WHERE slug = :s AND fetched_day = :d")
                .param("s", slug).param("d", day.toString()).query(Long.class).single() > 0;
    }

    /** 某个协议今天的数据已经写过：先删掉这个协议旧的未来事件（排期可能改了），再写新的。 */
    public void clearFutureUnlocks(String slug, LocalDate from) {
        jdbc.sql("DELETE FROM unlock_event WHERE slug = :s AND unlock_day >= :d").param("s", slug).param("d", from.toString()).update();
    }

    public List<Unlock> unlocks(LocalDate from, LocalDate to) {
        return jdbc.sql("""
                SELECT slug, unlock_day, symbol, perp, tokens, circ_before, frac, fetched_day FROM unlock_event
                WHERE unlock_day >= :a AND unlock_day <= :b ORDER BY unlock_day, perp, slug
                """).param("a", from.toString()).param("b", to.toString())
                .query((rs, n) -> new Unlock(rs.getString(1), LocalDate.parse(rs.getString(2)), rs.getString(3), rs.getString(4),
                        rs.getDouble(5), rs.getDouble(6), rs.getDouble(7), rs.getString(8)))
                .list();
    }

    @Transactional
    public void replaceIndexCliffs(List<String[]> rows) {
        jdbc.sql("DELETE FROM unlock_index_cliff").update();
        for (String[] r : rows) {
            jdbc.sql("INSERT OR REPLACE INTO unlock_index_cliff(symbol, day, frac) VALUES (:s, :d, :f)")
                    .param("s", r[0]).param("d", r[1]).param("f", Double.parseDouble(r[2])).update();
        }
    }

    /** [from, to] 内有 ≥ 1% 解锁的代币符号。 */
    public java.util.Set<String> symbolsWithBigUnlock(LocalDate from, LocalDate to) {
        return new java.util.HashSet<>(jdbc.sql("SELECT DISTINCT symbol FROM unlock_index_cliff WHERE day >= :a AND day <= :b AND frac >= :f")
                .param("a", from.toString()).param("b", to.toString()).param("f", ShortBookRules.MIN_UNLOCK_FRAC)
                .query(String.class).list());
    }
}
