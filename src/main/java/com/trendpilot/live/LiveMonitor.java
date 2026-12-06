package com.trendpilot.live;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 真钱账户的定时检查（live.enabled=false 时什么都不做，不发任何请求）：
 * 每 5 分钟记录净值、判断回撤刹车；每天越南 08:05 余额核对（启动后第一次检查时如果 24 小时内没核对过也会补一次）。
 */
@Component
public class LiveMonitor {

    private static final Logger log = LoggerFactory.getLogger(LiveMonitor.class);

    private final LiveProperties props;
    private final LiveAccounts accounts;
    private final LivePrices prices;
    private final DrawdownBrake brake;
    private final BalanceReconciler reconciler;
    private final LiveStore store;
    private final KillSwitch killSwitch;
    private final LiveOrderService orders;

    public LiveMonitor(LiveProperties props, LiveAccounts accounts, LivePrices prices, DrawdownBrake brake,
                       BalanceReconciler reconciler, LiveStore store, KillSwitch killSwitch, LiveOrderService orders) {
        this.killSwitch = killSwitch;
        this.orders = orders;
        this.props = props;
        this.accounts = accounts;
        this.prices = prices;
        this.brake = brake;
        this.reconciler = reconciler;
        this.store = store;
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 120_000)
    public void every5Minutes() {
        if (!props.enabled()) return;
        Instant now = Instant.now();
        try {
            orders.resolvePendingFills(now);
        } catch (RuntimeException e) {
            log.warn("补查真钱单成交失败：{}", e.toString());
        }
        checkEquity(now);
    }

    @Scheduled(cron = "0 5 8 * * *", zone = "${trendpilot.zone}")
    public void daily() {
        if (!props.enabled()) return;
        reconciler.reconcile(Instant.now());
    }

    /** 记录一次净值；取不到时不更新（净值过期后下单前检查不开新仓）。 */
    DrawdownBrake.Level checkEquity(Instant now) {
        try {
            BigDecimal eq = LiveValuation.equity(accounts.account().balances(), prices.last());
            Instant ok = BalanceReconciler.lastOk(store);
            // 24 小时内没核对通过就补一次；已经停机（kill switch 打开）时不每 5 分钟重跑，每天 08:05 照常核对
            if ((ok == null || Duration.between(ok, now).compareTo(Duration.ofHours(24)) > 0) && !killSwitch.engaged()) {
                reconciler.reconcile(now);
            }
            if (eq == null) {
                log.warn("真钱账户净值取不到（有余额的币种缺价格），本次不更新");
                return null;
            }
            return brake.update(eq, now);
        } catch (RuntimeException e) {
            log.warn("真钱账户净值检查没有完成：{}", e.toString());
            return null;
        }
    }
}
