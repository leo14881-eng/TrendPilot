package com.trendpilot.live;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 真钱下单入口：先做下单前检查，再把"本来要下的单"和检查结果写进 live_dry_run_order。
 * <ul>
 * <li>live.enabled=false（默认）：什么都不做，返回"未启用"。</li>
 * <li>live.enabled=true 且 live.dry-run=true（默认）：演练模式，只记录，不调用交易所下单接口。</li>
 * <li>只有 {@link BybitOrderSender#allowed()} 为真（两道开关 + CapitalAuthority 放开 + 有 Key，当前版本不会）才是 LIVE 并真正发送；
 *     否则一律按演练记录。</li>
 * </ul>
 * 和影子盘完全分开：不读写任何影子账本，目前也没有影子策略调用它。
 */
@Service
public class LiveOrderService {

    private static final Logger log = LoggerFactory.getLogger(LiveOrderService.class);

    private final LiveProperties props;
    private final LiveOrderGuard guard;
    private final LiveStore store;
    private final KillSwitch killSwitch;
    private final LiveAccounts accounts;
    private final BybitOrderSender sender;
    private final ZoneId zone;

    public LiveOrderService(LiveProperties props, LiveStore store, KillSwitch killSwitch, LiveAccounts accounts,
                            BybitOrderSender sender, @Value("${trendpilot.zone:Asia/Ho_Chi_Minh}") String zone) {
        this.props = props;
        this.guard = new LiveOrderGuard(props);
        this.store = store;
        this.killSwitch = killSwitch;
        this.accounts = accounts;
        this.sender = sender;
        this.zone = ZoneId.of(zone);
    }

    public enum Outcome {
        DISABLED, REJECTED, DRY_RUN_RECORDED, SENT
    }

    public record Result(Outcome outcome, GuardDecision decision) {
    }

    public synchronized Result submit(OrderIntent o, Instant now) {
        if (!props.enabled()) return new Result(Outcome.DISABLED, new GuardDecision(false, java.util.List.of("真钱交易未启用")));
        String mode = sender.allowed() ? "LIVE" : "DRY_RUN";
        GuardDecision d = guard.check(o, context(o, mode, now), now);
        store.recordOrder(o, mode, d, now);
        if (!d.accepted()) {
            log.info("真钱下单检查未通过（{}）{} {}：{}", mode, o.strategy(), o.symbol(), d.reasonText());
            return new Result(Outcome.REJECTED, d);
        }
        if (!"LIVE".equals(mode)) {
            return new Result(Outcome.DRY_RUN_RECORDED, d);
        }
        BybitPrivateClient client = accounts.bybit();
        sender.send(client.buildOrder(o));
        return new Result(Outcome.SENT, d);
    }

    /** 组装检查需要的账户情况；任何一项取不到就留空（检查会因此拒绝）。 */
    GuardContext context(OrderIntent o, String mode, Instant now) {
        boolean kill = killSwitch.engaged();
        boolean dup = false;
        BigDecimal exposure = null;
        Integer dailyOrders = null;
        BigDecimal dailyUsdt = null;
        try {
            dup = store.alreadyAccepted(o.signalId());
            exposure = o.strategy() == null ? null : store.strategyExposure(o.strategy(), mode);
            LiveStore.Daily daily = store.daily(now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant());
            dailyOrders = daily.orders();
            dailyUsdt = daily.usdt();
        } catch (RuntimeException e) {
            log.warn("读取真钱下单记录失败：{}", e.toString());
            kill = true;
        }
        Map<String, BigDecimal> balances = null;
        try {
            balances = new HashMap<>(accounts.account().balances());
            if ("DRY_RUN".equals(mode)) {
                // 演练的单没有真的成交：检查余额时扣掉演练已占用的部分
                Map<String, BigDecimal> b = balances;
                store.dryRunNetEffect().forEach((k, v) -> b.merge(k, v, BigDecimal::add));
            }
        } catch (RuntimeException e) {
            log.warn("取交易所余额失败，本次不下单：{}", e.toString());
            balances = null;
        }
        DrawdownBrake.Equity eq = DrawdownBrake.read(store);
        Instant reconcileOk = BalanceReconciler.lastOk(store);
        return new GuardContext(kill, dup, exposure, dailyOrders, dailyUsdt, balances,
                eq == null ? null : eq.drawdownPct(), eq == null ? null : eq.at(), reconcileOk);
    }
}
