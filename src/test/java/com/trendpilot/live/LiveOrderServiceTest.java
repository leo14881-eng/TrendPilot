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

    record Fixture(LiveOrderService service, LiveStore store, KillSwitch kill, BybitOrderSender sender, LiveAccounts accounts) {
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
        return new Fixture(s, store, kill, sender, accounts);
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

    /** 模拟"三道锁都放开"的真钱路径：发送器放行但不真发请求，查询走假的交易所接口。 */
    static Fixture liveFixture(String createResponse, org.springframework.web.client.RestClient.Builder bybit) {
        LiveProperties p = LiveTestSupport.props(true, false, "k", "s");
        Fixture f = fixture(p);
        org.mockito.Mockito.doReturn(true).when(f.sender()).allowed();
        org.mockito.Mockito.doReturn(createResponse).when(f.sender()).send(any());
        BybitPrivateClient client = new BybitPrivateClient(p, bybit.build(), new com.fasterxml.jackson.databind.ObjectMapper(), () -> 1L);
        org.mockito.Mockito.when(f.accounts().bybit()).thenReturn(client);
        return f;
    }

    @Test
    void liveOrderRejectedByExchangeIsNotCountedAsAccepted() {
        Fixture f = liveFixture("{\"retCode\":170131,\"retMsg\":\"Insufficient balance.\"}", RestClient.builder());
        var r = f.service().submit(buy("s1", "0.01", "90000"), NOW);
        assertThat(r.outcome()).isEqualTo(LiveOrderService.Outcome.SEND_FAILED);
        assertThat(f.store().alreadyAccepted("s1")).isFalse();
        assertThat(f.store().strategyExposure("BTC-DAILY", "LIVE")).isEqualByComparingTo("0");
        assertThat(f.store().daily(NOW.minusSeconds(10)).orders()).isZero();
    }

    @Test
    void liveOrderIsBookedByActualFillNotByPlan() {
        RestClient.Builder b = RestClient.builder().baseUrl("https://api.bybit.com");
        org.springframework.test.web.client.MockRestServiceServer server =
                org.springframework.test.web.client.MockRestServiceServer.bindTo(b).build();
        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                        "https://api.bybit.com/v5/order/history?category=spot&orderLinkId=s1"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess("""
                        {"retCode":0,"retMsg":"OK","result":{"list":[{"orderStatus":"PartiallyFilledCanceled",
                          "cumExecQty":"0.004","cumExecValue":"360","cumFeeDetail":{"BTC":"0.000004"}}]}}""",
                        org.springframework.http.MediaType.APPLICATION_JSON));
        Fixture f = liveFixture("{\"retCode\":0,\"retMsg\":\"OK\",\"result\":{}}", b);
        var r = f.service().submit(buy("s1", "0.01", "90000"), NOW);
        assertThat(r.outcome()).isEqualTo(LiveOrderService.Outcome.SENT);
        assertThat(f.store().pendingFills()).isEmpty();
        assertThat(f.store().strategyExposure("BTC-DAILY", "LIVE")).isEqualByComparingTo("360");
        var net = f.store().netEffect("LIVE");
        assertThat(net.get("USDT")).isEqualByComparingTo("-360");
        assertThat(net.get("BTC")).isEqualByComparingTo("0.003996");
        server.verify();
    }

    @Test
    void unknownSendResultStaysPendingUntilTheExchangeConfirms() {
        RestClient.Builder b = RestClient.builder().baseUrl("https://api.bybit.com");
        org.springframework.test.web.client.MockRestServiceServer server =
                org.springframework.test.web.client.MockRestServiceServer.bindTo(b).build();
        server.expect(org.springframework.test.web.client.ExpectedCount.times(2),
                        org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                        "https://api.bybit.com/v5/order/history?category=spot&orderLinkId=s1"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(
                        "{\"retCode\":0,\"retMsg\":\"OK\",\"result\":{\"list\":[]}}",
                        org.springframework.http.MediaType.APPLICATION_JSON));
        Fixture f = liveFixture("<html>gateway timeout</html>", b);
        var r = f.service().submit(buy("s1", "0.01", "90000"), NOW);
        assertThat(r.outcome()).isEqualTo(LiveOrderService.Outcome.SENT);
        assertThat(f.store().pendingFills()).hasSize(1);
        f.service().resolvePendingFills(NOW.plusSeconds(60));       // 交易所还查不到：继续等
        assertThat(f.store().pendingFills()).hasSize(1);
        f.service().resolvePendingFills(NOW.plusSeconds(11 * 60));  // 10 分钟后仍查不到：按没成交
        assertThat(f.store().pendingFills()).isEmpty();
        assertThat(f.store().netEffect("LIVE").values()).allMatch(v -> v.signum() == 0);
    }
}
