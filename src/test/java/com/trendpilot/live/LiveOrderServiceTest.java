package com.trendpilot.live;

import static com.trendpilot.live.LiveTestSupport.NOW;
import static com.trendpilot.live.LiveTestSupport.buy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.trendpilot.notify.Notifier;

/** 下单入口：默认配置什么都不做；演练模式只记录；任何配置下都不会走到真实下单。 */
class LiveOrderServiceTest {

    record Fixture(LiveOrderService service, LiveStore store, KillSwitch kill, BybitOrderSender sender) {
    }

    static Fixture fixture(LiveProperties p) {
        LiveStore store = LiveTestSupport.store();
        KillSwitch kill = new KillSwitch(store, mock(Notifier.class), p);
        BybitOrderSender sender = org.mockito.Mockito.spy(new BybitOrderSender(p, RestClient.builder()));
        LiveAccounts accounts = org.mockito.Mockito.mock(LiveAccounts.class);
        org.mockito.Mockito.when(accounts.account()).thenReturn(new SimulatedExchange(p.simulatedBalances()));
        LiveOrderService s = new LiveOrderService(p, store, kill, accounts, sender, "Asia/Ho_Chi_Minh");
        // 演练时的账户情况：净值新鲜、余额核对刚通过
        store.put(DrawdownBrake.KEY, "5000 5000 " + LiveStore.ts(NOW.minusSeconds(60)), NOW);
        store.put(BalanceReconciler.OK_KEY, LiveStore.ts(NOW.minusSeconds(60)), NOW);
        return new Fixture(s, store, kill, sender);
    }

    @Test
    void defaultConfigDoesNothing() {
        Fixture f = fixture(LiveProperties.defaults());
        var r = f.service().submit(buy("s1", "0.01", "90000"), NOW);
        assertThat(r.outcome()).isEqualTo(LiveOrderService.Outcome.DISABLED);
        assertThat(f.store().orderCount()).isZero();
        verify(f.sender(), never()).send(any());
    }

    @Test
    void dryRunRecordsAcceptedOrderWithoutCallingExchange() {
        Fixture f = fixture(LiveTestSupport.enabledDryRun());
        var r = f.service().submit(buy("s1", "0.01", "90000"), NOW);
        assertThat(r.outcome()).as(r.decision().reasonText()).isEqualTo(LiveOrderService.Outcome.DRY_RUN_RECORDED);
        assertThat(f.store().orderCount()).isEqualTo(1);
        assertThat(f.store().alreadyAccepted("s1")).isTrue();
        assertThat(f.store().strategyExposure("BTC-DAILY", "DRY_RUN")).isEqualByComparingTo("900");
        verify(f.sender(), never()).send(any());
    }

    @Test
    void sameSignalTwiceIsRecordedButRejected() {
        Fixture f = fixture(LiveTestSupport.enabledDryRun());
        f.service().submit(buy("s1", "0.01", "90000"), NOW);
        var again = f.service().submit(buy("s1", "0.01", "90000"), NOW.plusSeconds(1));
        assertThat(again.outcome()).isEqualTo(LiveOrderService.Outcome.REJECTED);
        assertThat(again.decision().reasonText()).contains("同一信号已经下过单");
        assertThat(f.store().orderCount()).isEqualTo(2);
        assertThat(f.store().daily(NOW.minusSeconds(3600)).orders()).isEqualTo(1);
    }

    @Test
    void dryRunOrdersUseUpTheSimulatedBalance() {
        Fixture f = fixture(LiveTestSupport.enabledDryRun()); // 模拟余额 5,000 U
        for (int i = 0; i < 5; i++) f.service().submit(buy("s" + i, "0.01", "90000"), NOW.plusSeconds(i)); // 每笔 900 U
        var r = f.service().submit(buy("s9", "0.01", "90000"), NOW.plusSeconds(9));
        assertThat(r.decision().reasonText()).contains("USDT 余额不足");
    }

    @Test
    void killSwitchRejectsAndIsLogged() {
        Fixture f = fixture(LiveTestSupport.enabledDryRun());
        f.kill().engage("test", NOW);
        var r = f.service().submit(buy("s1", "0.01", "90000"), NOW);
        assertThat(r.outcome()).isEqualTo(LiveOrderService.Outcome.REJECTED);
        assertThat(r.decision().reasonText()).contains("kill switch");
        assertThat(f.store().orderCount()).isEqualTo(1);
    }

    @Test
    void missingEquityAndReconcileBlockNewBuys() {
        Fixture f = fixture(LiveTestSupport.enabledDryRun());
        f.store().remove(DrawdownBrake.KEY);
        f.store().remove(BalanceReconciler.OK_KEY);
        var r = f.service().submit(buy("s1", "0.01", "90000"), NOW);
        assertThat(r.decision().reasons()).contains("账户净值数据缺失或过期，不开新仓", "最近 36 小时没有通过的余额核对，不开新仓");
    }

    @Test
    void evenWithBothSwitchesFlippedAndAKeyNothingIsSentInThisRelease() {
        // enabled=true、dry-run=false、有 Key：CapitalAuthority 仍是 NONE_SHADOW_ONLY，按演练记录，不调用下单
        Fixture f = fixture(LiveTestSupport.props(true, false, "k", "s"));
        assertThat(f.sender().allowed()).isFalse();
        var r = f.service().submit(buy("s1", "0.01", "90000"), NOW);
        assertThat(r.outcome()).as(r.decision().reasonText()).isEqualTo(LiveOrderService.Outcome.DRY_RUN_RECORDED);
        assertThat(f.store().netEffect("LIVE")).isEmpty();
        assertThat(f.store().netEffect("DRY_RUN")).containsKey("BTC");
        verify(f.sender(), never()).send(any());
    }

    @Test
    void dailyStatsCountOnlyAcceptedOrdersOfToday() {
        Fixture f = fixture(LiveTestSupport.enabledDryRun());
        f.service().submit(buy("s1", "0.01", "90000"), NOW);
        assertThat(f.store().daily(NOW.minusSeconds(10)).usdt()).isEqualByComparingTo(new BigDecimal("900"));
        assertThat(f.store().daily(NOW.plusSeconds(10)).orders()).isZero();
    }
}
