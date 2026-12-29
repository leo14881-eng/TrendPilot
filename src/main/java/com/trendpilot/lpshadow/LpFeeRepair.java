package com.trendpilot.lpshadow;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.core.JsonProcessingException;

/**
 * 一次性修正：上线异常值拦截（{@link LpBook#feeOutlier}）之前已经记进账本的异常手续费。
 * 从原始快照重新找出异常分钟，按当时持有的仓位（lp_position）算出每个策略多记了多少，从 lp_state、lp_day_close、lp_daily 里减掉。
 * 手续费单独累计、不复投，所以直接减就等于当时没记。拦截上线后记过 FEE_OUTLIER 的分钟本来就没计费，不再减。
 * 每个池子一个事务，完成后写 FEE_REPAIR 事件，以后不再重复。
 */
final class LpFeeRepair {

    private static final Logger log = LoggerFactory.getLogger(LpFeeRepair.class);
    static final String DONE = "FEE_REPAIR";
    private static final long DAY = 86_400;

    private final LpStore store;
    private final TransactionTemplate tx;
    private final ZoneId zone;

    LpFeeRepair(LpStore store, TransactionTemplate tx, ZoneId zone) {
        this.store = store;
        this.tx = tx;
        this.zone = zone;
    }

    /** 处理 nowTs 之前的快照。@return 有没有改动账本 */
    boolean run(long nowTs) {
        boolean changed = false;
        for (PoolInfo pool : store.resolvedPools()) {
            if (store.hasEvent(pool.key(), DONE)) continue;
            changed |= Boolean.TRUE.equals(tx.execute(s -> repair(pool, nowTs)));
        }
        return changed;
    }

    private boolean repair(PoolInfo pool, long nowTs) {
        List<LpStore.PositionRow> positions = store.positions(pool.key());
        if (positions.isEmpty()) return false;   // 还没开始运行：没有历史，也不用留标记
        Set<Long> handled = store.eventTimes(pool.key(), LpBook.FEE_OUTLIER);
        long from = positions.stream().mapToLong(LpStore.PositionRow::openedTs).min().getAsLong();
        List<Long> minutes = new ArrayList<>();
        Map<String, TreeMap<Long, Double>> excess = new LinkedHashMap<>();   // 策略 → 分钟 → 多记的手续费
        Snapshot prev = null;
        for (long t = from; t < nowTs; t += DAY) {
            for (Snapshot cur : store.snapshots(pool.key(), t, Math.min(t + DAY, nowTs))) {
                if (prev != null && prev.ok() && cur.ok() && cur.ts() - prev.ts() == 60 && !handled.contains(cur.ts())
                        && LpBook.feeOutlier(pool, prev, cur)) {
                    minutes.add(cur.ts());
                    collect(pool, positions, prev, cur, excess);
                }
                prev = cur;
            }
        }
        double total = 0;
        for (Map.Entry<String, TreeMap<Long, Double>> e : excess.entrySet()) total += subtract(pool, e.getKey(), e.getValue());
        store.event(nowTs, pool.key(), DONE, json(Map.of("minutes", minutes, "removedFees", total)));
        if (!minutes.isEmpty()) log.info("LP 影子盘：{} 修正 {} 个异常分钟，去掉多记的手续费合计 {} U", pool.key(), minutes.size(), Math.round(total));
        return !excess.isEmpty();
    }

    private static void collect(PoolInfo pool, List<LpStore.PositionRow> positions, Snapshot a, Snapshot b,
                                Map<String, TreeMap<Long, Double>> excess) {
        for (LpStore.PositionRow p : positions) {
            if (p.openedTs() > a.ts() || (p.closedTs() != null && p.closedTs() < b.ts())) continue;   // 这一分钟里持有的那一段
            if (p.strategy().contains("-H-") && !b.perpOk()) continue;                                  // 当时就没计费
            double fee = LpBook.feeUsdc(pool, a, b, p.tickLower(), p.tickUpper(), p.liquidity());
            if (fee > 0) excess.computeIfAbsent(p.strategy(), k -> new TreeMap<>()).merge(b.ts(), fee, Double::sum);
        }
    }

    private double subtract(PoolInfo pool, String strategy, TreeMap<Long, Double> ex) {
        String cur = store.states(pool.key()).get(strategy);
        if (cur != null) {
            PositionState st = parse(cur);
            store.saveStates(List.<String[]>of(new String[] {strategy, pool.key(), json(reduce(st, ex))}), st.lastTs);
        }
        store.dayCloses(strategy).forEach((date, js) -> {
            PositionState st = parse(js);
            if (upTo(ex, st.lastTs) > 0) store.replaceDayClose(date, strategy, json(reduce(st, ex)));
        });
        for (String date : store.dailyDates(strategy)) {
            double x = upTo(ex, LocalDate.parse(date).plusDays(1).atStartOfDay(zone).toEpochSecond() - 1);
            if (x > 0) store.reduceDaily(date, strategy, x);
        }
        return upTo(ex, Long.MAX_VALUE);
    }

    private static PositionState reduce(PositionState st, TreeMap<Long, Double> ex) {
        double x = upTo(ex, st.lastTs);
        st.fees -= x;
        st.lastValue -= x;
        return st;
    }

    private static double upTo(TreeMap<Long, Double> ex, long ts) {
        return ex.headMap(ts, true).values().stream().mapToDouble(Double::doubleValue).sum();
    }

    private static PositionState parse(String js) {
        try {
            return LpEngine.JSON.readValue(js, PositionState.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("状态无法解析", e);
        }
    }

    private static String json(Object o) {
        try {
            return LpEngine.JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
