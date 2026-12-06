package com.trendpilot.live;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.trendpilot.notify.Notifier;

/**
 * 每日余额核对（实盘风控方案 1.5）：交易所真实余额对比程序记账（记账基准 + 真钱成交），
 * 差额（按最新价折成 USDT）超过记账总值的 1% 就打开 kill switch 并通知。
 * <ul>
 * <li>记账基准：第一次核对时按交易所余额建立；kill switch 经用户确认恢复后重新建立。</li>
 * <li>余额或价格取不到：本次不算通过（不开新仓），不打开 kill switch，下次再核对。</li>
 * <li>交易所余额超过 trendpilot.live.max-exchange-hold-usdt（默认 5,000 U）时发 Telegram 提醒把多出的部分转到
 *     用户自己掌握私钥的链上钱包；只提醒，不自动转账（API 不开提币权限）。</li>
 * </ul>
 */
@Component
public class BalanceReconciler {

    private static final Logger log = LoggerFactory.getLogger(BalanceReconciler.class);
    static final String BASELINE_KEY = "baseline";
    static final String OK_KEY = "reconcile-ok";
    /** 记账基准建立时最大的下单记录 id：之前的真钱单已经反映在基准余额里，核对时不再重复计入。 */
    static final String BASELINE_ORDER_KEY = "baseline-order-id";

    public enum Result {
        OK, MISMATCH, MISSING_DATA
    }

    private final LiveStore store;
    private final LiveAccounts accounts;
    private final LivePrices prices;
    private final KillSwitch killSwitch;
    private final Notifier notifier;
    private final LiveProperties props;
    private final ZoneId zone;

    public BalanceReconciler(LiveStore store, LiveAccounts accounts, LivePrices prices, KillSwitch killSwitch, Notifier notifier,
                             LiveProperties props, @Value("${trendpilot.zone:Asia/Ho_Chi_Minh}") String zone) {
        this.store = store;
        this.accounts = accounts;
        this.prices = prices;
        this.killSwitch = killSwitch;
        this.notifier = notifier;
        this.props = props;
        this.zone = ZoneId.of(zone);
    }

    static Instant lastOk(LiveStore store) {
        try {
            return store.get(OK_KEY).map(v -> Instant.from(LiveStore.TS.parse(v))).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    public Result reconcile(Instant now) {
        String day = now.atZone(zone).toLocalDate().toString();
        Map<String, BigDecimal> actual;
        Map<String, BigDecimal> px;
        try {
            actual = accounts.account().balances();
            px = prices.last();
        } catch (RuntimeException e) {
            return missing("取余额或价格失败：" + e.getMessage(), day, now);
        }
        BigDecimal actualEquity = LiveValuation.equity(actual, px);
        if (actualEquity == null) return missing("有余额的币种取不到价格", day, now);

        int pending = store.pendingFills().size();
        if (pending > 0) return missing("有 " + pending + " 笔真钱单的成交结果还没确认", day, now);
        Map<String, BigDecimal> baseline = baseline();
        if (baseline == null) {
            store.put(BASELINE_KEY, encode(actual), now);
            store.put(BASELINE_ORDER_KEY, String.valueOf(store.maxOrderId()), now);
            store.event(now, "BASELINE", encode(actual));
            baseline = actual;
        }
        Map<String, BigDecimal> expected = new HashMap<>(baseline);
        store.netEffect("LIVE", baselineOrderId()).forEach((k, v) -> expected.merge(k, v, BigDecimal::add));

        Set<String> assets = new HashSet<>(expected.keySet());
        assets.addAll(actual.keySet());
        BigDecimal diff = BigDecimal.ZERO;
        for (String a : assets) {
            BigDecimal d = actual.getOrDefault(a, BigDecimal.ZERO).subtract(expected.getOrDefault(a, BigDecimal.ZERO)).abs();
            if (d.signum() == 0) continue;
            BigDecimal p = LiveValuation.price(a, px);
            if (p == null) return missing(a + " 取不到价格", day, now);
            diff = diff.add(d.multiply(p));
        }
        BigDecimal expectedEquity = LiveValuation.equity(expected, px);
        if (expectedEquity == null) return missing("记账币种取不到价格", day, now);
        BigDecimal pct = expectedEquity.signum() <= 0 ? (diff.signum() == 0 ? BigDecimal.ZERO : LiveOrderGuard.HUNDRED)
                : diff.divide(expectedEquity, MathContext.DECIMAL64).multiply(LiveOrderGuard.HUNDRED);

        holdCapReminder(actualEquity, day);
        if (pct.compareTo(props.reconcileTolerancePct()) > 0) {
            String why = "余额核对差额 " + LiveOrderGuard.money(diff) + " U（" + pct.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()
                    + "%），超过 " + props.reconcileTolerancePct().toPlainString() + "%（" + accounts.account().name() + "）";
            store.event(now, "RECONCILE_MISMATCH", why);
            // 已经停了就不再重复打开：重复打开会作废用户已经发起的 /startlive 恢复请求
            if (!killSwitch.engaged()) killSwitch.engageAndNotify("live:reconcile:" + day, why, now);
            return Result.MISMATCH;
        }
        store.put(OK_KEY, LiveStore.ts(now), now);
        store.event(now, "RECONCILE_OK", LiveOrderGuard.money(diff) + " U");
        return Result.OK;
    }

    /** 交易所余额超过存放上限：只提醒转出，不自动转账。 */
    void holdCapReminder(BigDecimal equity, String day) {
        BigDecimal cap = props.maxExchangeHoldUsdt();
        if (equity.compareTo(cap) <= 0) return;
        notifier.send("live:hold-cap:" + day, "💼 交易所（" + accounts.account().name() + "）里约有 " + LiveOrderGuard.money(equity)
                + " U，超过存放上限 " + LiveOrderGuard.money(cap) + " U。\n请把多出的约 " + LiveOrderGuard.money(equity.subtract(cap))
                + " U 转到你自己掌握私钥的链上钱包（交易所里只放策略当前要用的资金）。\n程序只提醒，不会自动转账（API 不开提币权限）。"
                + "\n转出后下次余额核对会因余额变化暂停真钱交易，发 /startlive 并在服务器确认恢复后，按当时余额重新记账。");
    }

    private Result missing(String why, String day, Instant now) {
        log.warn("余额核对没有完成（不算通过，不开新仓）：{}", why);
        store.event(now, "RECONCILE_MISSING", why);
        notifier.send("live:reconcile-missing:" + day, "⚠️ 今天的真钱余额核对没有完成：" + why + "。核对通过前不开新仓，稍后自动再试。");
        return Result.MISSING_DATA;
    }

    /** 旧版本建立的基准没有记 id：按 0 处理（计入全部真钱单，和以前一样）。 */
    private long baselineOrderId() {
        try {
            return store.get(BASELINE_ORDER_KEY).map(Long::parseLong).orElse(0L);
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    private Map<String, BigDecimal> baseline() {
        return store.get(BASELINE_KEY).map(BalanceReconciler::decode).orElse(null);
    }

    static String encode(Map<String, BigDecimal> m) {
        StringBuilder b = new StringBuilder();
        new TreeMap<>(m).forEach((k, v) -> b.append(b.isEmpty() ? "" : ";").append(k).append('=').append(v.toPlainString()));
        return b.toString();
    }

    static Map<String, BigDecimal> decode(String s) {
        Map<String, BigDecimal> m = new HashMap<>();
        if (s.isBlank()) return m;
        for (String part : s.split(";")) {
            String[] kv = part.split("=", 2);
            m.put(kv[0], new BigDecimal(kv[1]));
        }
        return m;
    }
}
