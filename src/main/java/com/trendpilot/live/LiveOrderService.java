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
        DISABLED, REJECTED, DRY_RUN_RECORDED, SENT, SEND_FAILED
    }

    public record Result(Outcome outcome, GuardDecision decision) {
    }

    public synchronized Result submit(OrderIntent o, Instant now) {
        if (!props.enabled()) return new Result(Outcome.DISABLED, new GuardDecision(false, java.util.List.of("真钱交易未启用")));
        String mode = sender.allowed() ? "LIVE" : "DRY_RUN";
        GuardDecision d = guard.check(o, context(o, mode, now), now);
        long id = store.recordOrder(o, mode, d, now);
        if (!d.accepted()) {
            log.info("真钱下单检查未通过（{}）{} {}：{}", mode, o.strategy(), o.symbol(), d.reasonText());
            return new Result(Outcome.REJECTED, d);
        }
        if (!"LIVE".equals(mode)) {
            return new Result(Outcome.DRY_RUN_RECORDED, d);
        }
        BybitPrivateClient client = accounts.bybit();
        try {
            client.ensureAccepted(sender.send(client.buildOrder(o)));
        } catch (IllegalStateException e) {
            // 交易所明确拒绝（retCode ≠ 0）或发送前就被挡住：没有下出去，不计入持仓、额度和余额核对
            store.markSendFailed(id, e.getMessage());
            log.warn("真钱下单没有成功 {} {}：{}", o.strategy(), o.symbol(), e.getMessage());
            return new Result(Outcome.SEND_FAILED, d);
        } catch (RuntimeException e) {
            // 网络出错或返回看不懂：不知道交易所收没收到，记为"成交结果未确认"，确认前余额核对不通过（不开新仓）
            store.markPending(id, e.toString());
            log.warn("真钱下单结果未知 {} {}，等成交确认：{}", o.strategy(), o.symbol(), e.toString());
            return new Result(Outcome.SENT, d);
        }
        store.markPending(id, null);
        resolvePending(client, new LiveStore.PendingOrder(id, o.signalId(), now), now);
        return new Result(Outcome.SENT, d);
    }

    /** 交易所查不到一笔已发出的单超过这么久，按没成交处理。 */
    static final java.time.Duration NOT_FOUND_AFTER = java.time.Duration.ofMinutes(10);

    /** 补查成交结果未确认的真钱单（LiveMonitor 每 5 分钟调用）。查不到或还没到最终状态就留到下次。 */
    public synchronized void resolvePendingFills(Instant now) {
        BybitPrivateClient client = accounts.bybit();
        if (client == null) return;
        for (LiveStore.PendingOrder p : store.pendingFills()) resolvePending(client, p, now);
    }

    private void resolvePending(BybitPrivateClient client, LiveStore.PendingOrder p, Instant now) {
        try {
            BybitPrivateClient.OrderFill f = client.orderFill(p.signalId());
            if (f == null) {
                if (java.time.Duration.between(p.createdAt(), now).compareTo(NOT_FOUND_AFTER) > 0) {
                    store.recordFill(p.id(), "NOT_FOUND", BigDecimal.ZERO, BigDecimal.ZERO, Map.of());
                    log.warn("真钱单 {} 在交易所查不到，按没成交记账", p.signalId());
                }
                return;
            }
            if (BybitPrivateClient.FINAL_STATUS.contains(f.status())) {
                store.recordFill(p.id(), f.status(), f.qty(), f.usdt(), f.fees());
            }
        } catch (RuntimeException e) {
            log.warn("查询真钱单 {} 的成交失败，下次再查：{}", p.signalId(), e.toString());
        }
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
