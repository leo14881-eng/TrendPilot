package com.trendpilot.lpshadow;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 把每分钟的快照交给各池子的 {@link LpBook}，并把状态写回 lp_state。池子之间互不影响：一个池子出错只记 warn。
 * 重启后从 lp_state 恢复状态，从 lp_pool_snapshot 取最近一条快照作为"上一分钟"（中间停机的那段自然记为 gap）。
 */
final class LpEngine {

    private static final Logger log = LoggerFactory.getLogger(LpEngine.class);
    static final ObjectMapper JSON = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final LpStore store;
    private final long rebalanceGas;
    /** 一个池子一分钟的全部写库（开平仓、事件、状态）放进一个事务；null = 不用事务（只在部分测试里）。 */
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final java.time.ZoneId zone;
    /** Telegram 提醒（eventKey, text），稳定币池脱钩用。 */
    private final java.util.function.BiConsumer<String, String> alert;
    private final Map<String, LpBook> books = new LinkedHashMap<>();
    private final Map<String, Integer> errors = new HashMap<>();

    LpEngine(LpStore store) {
        this(store, LpBook.DEFAULT_REBALANCE_GAS);
    }

    LpEngine(LpStore store, long rebalanceGas) {
        this(store, rebalanceGas, null, java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
    }

    LpEngine(LpStore store, long rebalanceGas, org.springframework.transaction.support.TransactionTemplate tx, java.time.ZoneId zone) {
        this(store, rebalanceGas, tx, zone, (k, t) -> { });
    }

    LpEngine(LpStore store, long rebalanceGas, org.springframework.transaction.support.TransactionTemplate tx, java.time.ZoneId zone,
             java.util.function.BiConsumer<String, String> alert) {
        this.alert = alert;
        this.store = store;
        this.rebalanceGas = rebalanceGas;
        this.tx = tx;
        this.zone = zone;
    }

    /** 丢掉内存里的账本，下一分钟从数据库重新加载（历史修正之后用）。 */
    void reload() {
        books.clear();
    }

    Map<String, LpBook> books() {
        return books;
    }

    void onSnapshots(Map<String, PoolInfo> active, List<Snapshot> rows) {
        for (Snapshot s : rows) {
            PoolInfo info = active.get(s.pool());
            if (info == null) continue;
            try {
                LpBook book = books.computeIfAbsent(s.pool(), k -> load(info, s.ts()));
                if (tx == null) {
                    apply(book, s);
                } else {
                    tx.executeWithoutResult(st -> apply(book, s));   // 出错整体回滚，内存账本下一分钟从数据库重新加载
                }
                errors.remove(s.pool());
            } catch (RuntimeException e) {
                int n = errors.merge(s.pool(), 1, Integer::sum);
                if (n == 1 || n % 60 == 0) log.warn("LP 影子盘：池子 {} 计算出错（连续 {} 次），本分钟不动作：{}", s.pool(), n, e.toString());
                books.remove(s.pool());   // 下一分钟从数据库重新加载
            }
        }
    }

    private void apply(LpBook book, Snapshot s) {
        saveDayCloseIfNewDay(book, s.ts());
        book.onSnapshot(s);
        save(book, s.ts());
    }

    /** 新一天（越南日期）的第一条快照之前：把各策略停在前一天最后一分钟的状态存下来，日报只用它。 */
    private void saveDayCloseIfNewDay(LpBook book, long ts) {
        java.time.LocalDate today = java.time.Instant.ofEpochSecond(ts).atZone(zone).toLocalDate();
        Map<String, List<String[]>> byDay = new LinkedHashMap<>();
        for (PositionState st : book.snapshotStates()) {
            if (!st.started || st.lastTs <= 0) continue;
            java.time.LocalDate d = java.time.Instant.ofEpochSecond(st.lastTs).atZone(zone).toLocalDate();
            if (!d.isBefore(today)) continue;
            try {
                byDay.computeIfAbsent(d.toString(), k -> new ArrayList<>()).add(new String[] {st.strategy, st.pool, JSON.writeValueAsString(st)});
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }
        byDay.forEach(store::saveDayClose);
    }

    private LpBook load(PoolInfo info, long ts) {
        Map<String, PositionState> restored = new HashMap<>();
        store.states(info.key()).forEach((name, json) -> {
            try {
                restored.put(name, JSON.readValue(json, PositionState.class));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("状态无法解析：" + name, e);
            }
        });
        Snapshot prev = store.lastSnapshotBefore(info.key(), ts).orElse(null);
        return new LpBook(info, Strategy.forPool(info.key(), info.asset()), restored, prev, ledger(), rebalanceGas);
    }

    private void save(LpBook book, long ts) {
        List<String[]> rows = new ArrayList<>();
        for (PositionState st : book.snapshotStates()) {
            if (!st.started) continue;
            try {
                rows.add(new String[] {st.strategy, st.pool, JSON.writeValueAsString(st)});
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }
        store.saveStates(rows, ts);
    }

    private LpBook.Ledger ledger() {
        return new LpBook.Ledger() {
            @Override
            public long openPosition(String strategy, String pool, int tickLower, int tickUpper, double liquidity, long ts) {
                return store.openPosition(strategy, pool, tickLower, tickUpper, liquidity, ts);
            }

            @Override
            public void closePosition(long id, long ts) {
                store.closePosition(id, ts);
            }

            @Override
            public void alert(String eventKey, String text) {
                try {
                    alert.accept(eventKey, text);
                } catch (RuntimeException e) {
                    log.warn("LP 影子盘：提醒发送失败：{}", e.toString());
                }
            }

            @Override
            public void event(long ts, String strategy, String type, Map<String, Object> detail) {
                try {
                    store.event(ts, strategy, type, JSON.writeValueAsString(detail));
                } catch (JsonProcessingException e) {
                    store.event(ts, strategy, type, null);
                }
            }
        };
    }
}
