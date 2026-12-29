package com.trendpilot.lpshadow;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** LP 影子盘的表（lp_*），不读写任何其他账本的表。 */
@Component
public class LpStore {

    private final JdbcClient jdbc;
    private final JdbcTemplate template;

    public LpStore(JdbcClient jdbc, JdbcTemplate template) {
        this.jdbc = jdbc;
        this.template = template;
    }

    // ---------- 池子 ----------

    public void savePool(String key, String chain, int fee, PoolInfo info, String status, String note, Instant now) {
        savePool(key, chain, fee, info, status, note, now, null, null, null);
    }

    /** asset 为空时沿用 info 的（再没有就 ETH）；tvl / volume 只在规模检查时写，其他时候保留原值。 */
    public void savePool(String key, String chain, int fee, PoolInfo info, String status, String note, Instant now, String asset,
                         Double tvlUsd, Double volume24hUsd) {
        String a = asset != null ? asset : info != null ? info.asset() : LpShadowProperties.Pool.ETH;
        jdbc.sql("""
                INSERT INTO lp_pool(pool, chain, fee, address, token0, token1, dec0, dec1, weth_is_token0, tick_spacing, status, note, checked_at,
                    asset, tvl_usd, volume24h_usd)
                VALUES (:k, :c, :f, :a, :t0, :t1, :d0, :d1, :w, :ts, :s, :n, :now, :asset, :tvl, :vol)
                ON CONFLICT(pool) DO UPDATE SET chain = excluded.chain, fee = excluded.fee, address = excluded.address,
                    token0 = excluded.token0, token1 = excluded.token1, dec0 = excluded.dec0, dec1 = excluded.dec1,
                    weth_is_token0 = excluded.weth_is_token0, tick_spacing = excluded.tick_spacing, status = excluded.status,
                    note = excluded.note, checked_at = excluded.checked_at, asset = excluded.asset,
                    tvl_usd = COALESCE(excluded.tvl_usd, lp_pool.tvl_usd), volume24h_usd = COALESCE(excluded.volume24h_usd, lp_pool.volume24h_usd)
                """).param("k", key).param("c", chain).param("f", fee)
                .param("a", info == null ? null : info.address()).param("t0", info == null ? null : info.token0())
                .param("t1", info == null ? null : info.token1()).param("d0", info == null ? null : info.dec0())
                .param("d1", info == null ? null : info.dec1())
                .param("w", info == null ? null : info.wethIsToken0() ? 1 : 0)
                .param("ts", info == null ? null : info.tickSpacing()).param("s", status).param("n", note)
                .param("now", now.toString()).param("asset", a).param("tvl", tvlUsd).param("vol", volume24hUsd).update();
    }

    /** 这个池子是否已经有策略状态（已经开始运行；开始后不再做规模检查，60 天计时不受重启影响）。 */
    public boolean hasStates(String pool) {
        return jdbc.sql("SELECT COUNT(*) FROM lp_state WHERE pool = :p").param("p", pool).query(Long.class).single() > 0;
    }

    /** 停用一个池子（已出结论）：只改状态和说明，历史保留；从没登记过的不处理。 */
    public void retirePool(String key, String note, Instant now) {
        jdbc.sql("UPDATE lp_pool SET status = 'RETIRED', note = :n, checked_at = :t WHERE pool = :k AND status != 'RETIRED'")
                .param("n", note).param("t", now.toString()).param("k", key).update();
    }

    /** 解析过地址的全部池子（包括已停用的），修正历史手续费用。 */
    List<PoolInfo> resolvedPools() {
        return pools("address IS NOT NULL");
    }

    public List<PoolInfo> activePools() {
        return pools("status = 'ACTIVE'");
    }

    private List<PoolInfo> pools(String where) {
        return jdbc.sql("""
                SELECT pool, chain, fee, address, token0, token1, dec0, dec1, weth_is_token0, tick_spacing, asset
                FROM lp_pool WHERE %s ORDER BY pool
                """.formatted(where)).query((rs, n) -> new PoolInfo(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getInt(7), rs.getInt(8), rs.getInt(9) == 1, rs.getInt(10), rs.getString(11))).list();
    }

    // ---------- 快照 ----------

    /** 一分钟的快照一次写入（一个批量语句，只占用数据库连接很短时间）。 */
    public void insertSnapshots(List<Snapshot> rows) {
        if (rows.isEmpty()) return;
        List<Object[]> args = rows.stream().map(s -> new Object[] {s.ts(), s.pool(), str(s.sqrtPriceX96()), s.tick(),
                str(s.liquidity()), str(s.fg0()), str(s.fg1()), str(s.gasPriceWei()), s.perpMark(), s.fundingRate(), s.status(),
                s.note(), str(s.l1FeeWei()), s.l1Source(), s.gasTokenUsd()}).toList();
        template.batchUpdate("""
                INSERT OR IGNORE INTO lp_pool_snapshot(ts, pool, sqrt_price_x96, tick, liquidity, fg0, fg1, gas_price_wei,
                    perp_mark, funding_rate, status, note, l1_fee_wei, l1_source, gas_token_usd)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, args);
    }

    /** [fromTs, toTs) 内某池子的快照，按时间升序。 */
    public List<Snapshot> snapshots(String pool, long fromTs, long toTs) {
        return jdbc.sql("""
                SELECT ts, pool, sqrt_price_x96, tick, liquidity, fg0, fg1, gas_price_wei, perp_mark, funding_rate, status, note,
                    l1_fee_wei, l1_source, gas_token_usd
                FROM lp_pool_snapshot WHERE pool = :p AND ts >= :a AND ts < :b ORDER BY ts
                """).param("p", pool).param("a", fromTs).param("b", toTs)
                .query((rs, n) -> {
                    Object tick = rs.getObject(4);
                    return new Snapshot(rs.getLong(1), rs.getString(2), big(rs.getString(3)),
                            tick == null ? null : ((Number) tick).intValue(), big(rs.getString(5)), big(rs.getString(6)),
                            big(rs.getString(7)), big(rs.getString(8)), dbl(rs.getObject(9)), dbl(rs.getObject(10)),
                            rs.getString(11), rs.getString(12), big(rs.getString(13)), rs.getString(14), dbl(rs.getObject(15)));
                })
                .list();
    }

    /** [fromTs, toTs) 内每个池子 OK 快照数（池子数据齐全）和 OK 且有永续报价的快照数。 */
    public Map<String, long[]> okCounts(long fromTs, long toTs) {
        Map<String, long[]> out = new TreeMap<>();
        jdbc.sql("""
                SELECT pool, SUM(status = 'OK'), SUM(status = 'OK' AND perp_mark IS NOT NULL AND funding_rate IS NOT NULL)
                FROM lp_pool_snapshot WHERE ts >= :a AND ts < :b GROUP BY pool
                """).param("a", fromTs).param("b", toTs)
                .query(rs -> {
                    out.put(rs.getString(1), new long[] {rs.getLong(2), rs.getLong(3)});
                });
        return out;
    }

    /** 删除 ts 之前的原始快照（日报汇总之后调用，保留最近 90 天）。 */
    public int pruneSnapshots(long beforeTs) {
        return jdbc.sql("DELETE FROM lp_pool_snapshot WHERE ts < :t").param("t", beforeTs).update();
    }

    // ---------- TVL ----------

    public boolean hasTvl(String pool, long hourTs) {
        return jdbc.sql("SELECT COUNT(*) FROM lp_pool_tvl WHERE pool = :p AND ts = :t").param("p", pool).param("t", hourTs)
                .query(Long.class).single() > 0;
    }

    public void insertTvl(String pool, long hourTs, BigInteger bal0, BigInteger bal1, BigInteger sqrtPriceX96, BigInteger liquidity,
                          double tvlUsdc, double m) {
        jdbc.sql("""
                INSERT OR IGNORE INTO lp_pool_tvl(ts, pool, bal0, bal1, sqrt_price_x96, liquidity, tvl_usdc, m)
                VALUES (:t, :p, :b0, :b1, :sp, :l, :tvl, :m)
                """).param("t", hourTs).param("p", pool).param("b0", bal0.toString()).param("b1", bal1.toString())
                .param("sp", sqrtPriceX96.toString()).param("l", liquidity.toString()).param("tvl", tvlUsdc).param("m", m).update();
    }

    /** [fromTs, toTs) 内每个池子的平均 m、平均 TVL 和样本数。 */
    public Map<String, double[]> mAvg(long fromTs, long toTs) {
        Map<String, double[]> out = new TreeMap<>();
        jdbc.sql("SELECT pool, AVG(m), AVG(tvl_usdc), COUNT(*) FROM lp_pool_tvl WHERE ts >= :a AND ts < :b GROUP BY pool")
                .param("a", fromTs).param("b", toTs)
                .query(rs -> {
                    out.put(rs.getString(1), new double[] {rs.getDouble(2), rs.getDouble(3), rs.getLong(4)});
                });
        return out;
    }

    // ---------- 账本 ----------

    public long openPosition(String strategy, String pool, int tickLower, int tickUpper, double liquidity, long ts) {
        return jdbc.sql("""
                INSERT INTO lp_position(strategy, pool, tick_lower, tick_upper, liquidity, opened_ts)
                VALUES (:s, :p, :tl, :tu, :l, :ts) RETURNING id
                """).param("s", strategy).param("p", pool).param("tl", tickLower).param("tu", tickUpper).param("l", liquidity)
                .param("ts", ts).query(Long.class).single();
    }

    public void closePosition(long id, long ts) {
        jdbc.sql("UPDATE lp_position SET closed_ts = :ts WHERE id = :id AND closed_ts IS NULL").param("ts", ts).param("id", id).update();
    }

    public void event(long ts, String strategy, String type, String detailJson) {
        jdbc.sql("INSERT INTO lp_event(ts, strategy, type, detail_json) VALUES (:ts, :s, :t, :d)")
                .param("ts", ts).param("s", strategy).param("t", type).param("d", detailJson).update();
    }

    /** 一个池子全部策略的最新状态一次写入。 */
    public void saveStates(List<String[]> strategyPoolJson, long ts) {
        if (strategyPoolJson.isEmpty()) return;
        List<Object[]> args = strategyPoolJson.stream().map(r -> new Object[] {r[0], r[1], r[2], ts}).toList();
        template.batchUpdate("""
                INSERT INTO lp_state(strategy, pool, state_json, updated_ts) VALUES (?, ?, ?, ?)
                ON CONFLICT(strategy) DO UPDATE SET pool = excluded.pool, state_json = excluded.state_json, updated_ts = excluded.updated_ts
                """, args);
    }

    /** 某天（越南日期）最后一分钟的状态；同一天已有就不覆盖。 */
    public void saveDayClose(String date, List<String[]> strategyPoolJson) {
        if (strategyPoolJson.isEmpty()) return;
        List<Object[]> args = strategyPoolJson.stream().map(r -> new Object[] {date, r[0], r[1], r[2]}).toList();
        template.batchUpdate("INSERT OR IGNORE INTO lp_day_close(date, strategy, pool, state_json) VALUES (?, ?, ?, ?)", args);
    }

    /** strategy → 某天最后一分钟的 state_json。 */
    public Map<String, String> dayClose(String date) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        jdbc.sql("SELECT strategy, state_json FROM lp_day_close WHERE date = :d").param("d", date).query(rs -> {
            out.put(rs.getString(1), rs.getString(2));
        });
        return out;
    }

    /** strategy → state_json。 */
    public Map<String, String> states(String pool) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        jdbc.sql("SELECT strategy, state_json FROM lp_state WHERE pool = :p ORDER BY strategy").param("p", pool)
                .query(rs -> {
                    out.put(rs.getString(1), rs.getString(2));
                });
        return out;
    }

    public Map<String, String> allStates() {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        jdbc.sql("SELECT strategy, state_json FROM lp_state ORDER BY strategy").query(rs -> {
            out.put(rs.getString(1), rs.getString(2));
        });
        return out;
    }

    /** 某池子在 ts 之前最近的一条快照（重启后作为"上一分钟"）。 */
    public java.util.Optional<Snapshot> lastSnapshotBefore(String pool, long ts) {
        List<Long> t = jdbc.sql("SELECT MAX(ts) FROM lp_pool_snapshot WHERE pool = :p AND ts < :t").param("p", pool).param("t", ts)
                .query(Long.class).list();
        if (t.isEmpty() || t.getFirst() == null) return java.util.Optional.empty();
        return snapshots(pool, t.getFirst(), t.getFirst() + 1).stream().findFirst();
    }

    // ---------- 异常手续费修正（LpFeeRepair）----------

    record PositionRow(String strategy, int tickLower, int tickUpper, double liquidity, long openedTs, Long closedTs) {
    }

    List<PositionRow> positions(String pool) {
        return jdbc.sql("SELECT strategy, tick_lower, tick_upper, liquidity, opened_ts, closed_ts FROM lp_position WHERE pool = :p ORDER BY id")
                .param("p", pool).query((rs, n) -> {
                    long closedTs = rs.getLong(6);
                    Long closed = rs.wasNull() ? null : closedTs;   // wasNull 只看最近读的一列，必须紧跟着判断
                    return new PositionRow(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getDouble(4), rs.getLong(5), closed);
                }).list();
    }

    boolean hasEvent(String strategy, String type) {
        return jdbc.sql("SELECT COUNT(*) FROM lp_event WHERE strategy = :s AND type = :t").param("s", strategy).param("t", type)
                .query(Long.class).single() > 0;
    }

    java.util.Set<Long> eventTimes(String strategy, String type) {
        return new java.util.HashSet<>(jdbc.sql("SELECT ts FROM lp_event WHERE strategy = :s AND type = :t").param("s", strategy)
                .param("t", type).query(Long.class).list());
    }

    /** 某策略每天日末状态：日期 → state_json。 */
    Map<String, String> dayCloses(String strategy) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        jdbc.sql("SELECT date, state_json FROM lp_day_close WHERE strategy = :s ORDER BY date").param("s", strategy).query(rs -> {
            out.put(rs.getString(1), rs.getString(2));
        });
        return out;
    }

    void replaceDayClose(String date, String strategy, String json) {
        jdbc.sql("UPDATE lp_day_close SET state_json = :j WHERE date = :d AND strategy = :s").param("j", json).param("d", date)
                .param("s", strategy).update();
    }

    List<String> dailyDates(String strategy) {
        return jdbc.sql("SELECT date FROM lp_daily WHERE strategy = :s ORDER BY date").param("s", strategy).query(String.class).list();
    }

    void reduceDaily(String date, String strategy, double fees) {
        jdbc.sql("UPDATE lp_daily SET value = value - :f, fees = fees - :f WHERE date = :d AND strategy = :s").param("f", fees)
                .param("d", date).param("s", strategy).update();
    }

    // ---------- 报告 ----------

    public boolean hasDaily(String date) {
        return jdbc.sql("SELECT COUNT(*) FROM lp_daily WHERE date = :d").param("d", date).query(Long.class).single() > 0;
    }

    public void saveDaily(String date, String strategy, double value, double fees, double il, double gas, double swap, double hedge,
                          double funding, double coverage) {
        jdbc.sql("""
                INSERT OR REPLACE INTO lp_daily(date, strategy, value, fees, il, gas_cost, swap_cost, hedge_pnl, funding, coverage)
                VALUES (:d, :s, :v, :f, :il, :g, :sw, :h, :fu, :c)
                """).param("d", date).param("s", strategy).param("v", value).param("f", fees).param("il", il).param("g", gas)
                .param("sw", swap).param("h", hedge).param("fu", funding).param("c", coverage).update();
    }

    /** strategy → 每天日末价值（按日期升序）。 */
    public Map<String, double[]> dailyValues() {
        return dailySeries("value");
    }

    public Map<String, double[]> dailyCoverage() {
        return dailySeries("coverage");
    }

    private Map<String, double[]> dailySeries(String column) {
        Map<String, List<Double>> tmp = new java.util.LinkedHashMap<>();
        jdbc.sql("SELECT strategy, " + column + " FROM lp_daily ORDER BY strategy, date").query(rs -> {
            tmp.computeIfAbsent(rs.getString(1), k -> new java.util.ArrayList<>()).add(rs.getDouble(2));
        });
        Map<String, double[]> out = new java.util.LinkedHashMap<>();
        tmp.forEach((k, v) -> out.put(k, v.stream().mapToDouble(Double::doubleValue).toArray()));
        return out;
    }

    /** [fromTs, toTs) 内各类事件的条数。 */
    public Map<String, Long> eventCounts(long fromTs, long toTs) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.sql("SELECT type, COUNT(*) FROM lp_event WHERE ts >= :a AND ts < :b AND type NOT LIKE '%_REPORT' GROUP BY type")
                .param("a", fromTs).param("b", toTs)
                .query(rs -> {
                    out.put(rs.getString(1), rs.getLong(2));
                });
        return out;
    }

    /** strategy → 爆仓风险事件数（LIQ_RISK + LIQUIDATION，全部历史）。 */
    public Map<String, Integer> riskEventCounts() {
        Map<String, Integer> out = new TreeMap<>();
        jdbc.sql("SELECT strategy, COUNT(*) FROM lp_event WHERE type IN ('LIQ_RISK', 'LIQUIDATION') GROUP BY strategy")
                .query(rs -> {
                    out.put(rs.getString(1), rs.getInt(2));
                });
        return out;
    }

    public boolean hasWeekly(String date) {
        return jdbc.sql("SELECT COUNT(*) FROM lp_event WHERE type = 'WEEKLY_REPORT' AND strategy = :d").param("d", date)
                .query(Long.class).single() > 0;
    }

    public void markWeekly(String date, long ts) {
        event(ts, date, "WEEKLY_REPORT", null);
    }

    static String str(BigInteger v) {
        return v == null ? null : v.toString();
    }

    static BigInteger big(String s) {
        return s == null ? null : new BigInteger(s);
    }

    static Double dbl(Object o) {
        return o == null ? null : ((Number) o).doubleValue();
    }
}
