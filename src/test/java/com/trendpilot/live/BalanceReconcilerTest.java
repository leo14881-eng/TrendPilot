package com.trendpilot.live;

import static com.trendpilot.live.LiveTestSupport.NOW;
import static com.trendpilot.live.LiveTestSupport.d;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.trendpilot.notify.Notifier;

class BalanceReconcilerTest {

    /** 可以改余额的假交易所。 */
    static final class FakeExchange implements ExchangeAccount {
        final Map<String, BigDecimal> balances = new HashMap<>();
        boolean down;

        @Override
        public Map<String, BigDecimal> balances() {
            if (down) throw new IllegalStateException("timeout");
            return Map.copyOf(balances);
        }

        @Override
        public String name() {
            return "假交易所";
        }
    }

    final LiveStore store = LiveTestSupport.store();
    final Notifier notifier = mock(Notifier.class);
    final KillSwitch kill = new KillSwitch(store, notifier, LiveProperties.defaults());
    final FakeExchange exchange = new FakeExchange();
    final Map<String, BigDecimal> prices = new HashMap<>(Map.of("BTCUSDT", d("90000")));
    final BalanceReconciler r;

    BalanceReconcilerTest() {
        LiveAccounts accounts = mock(LiveAccounts.class);
        when(accounts.account()).thenReturn(exchange);
        r = new BalanceReconciler(store, accounts, () -> prices, kill, notifier, LiveProperties.defaults(), "Asia/Ho_Chi_Minh");
        exchange.balances.put("USDT", d("3000"));
        exchange.balances.put("BTC", d("0.01"));
    }

    @Test
    void firstRunSetsBaselineAndMatchingBalancesPass() {
        assertThat(r.reconcile(NOW)).isEqualTo(BalanceReconciler.Result.OK);
        assertThat(r.reconcile(NOW.plusSeconds(86400))).isEqualTo(BalanceReconciler.Result.OK);
        assertThat(BalanceReconciler.lastOk(store)).isEqualTo(NOW.plusSeconds(86400));
        assertThat(kill.engaged()).isFalse();
    }

    @Test
    void smallDifferenceWithinOnePercentPasses() {
        r.reconcile(NOW);
        exchange.balances.put("USDT", d("2965")); // 差 35 U / 3,900 U = 0.9%
        assertThat(r.reconcile(NOW.plusSeconds(60))).isEqualTo(BalanceReconciler.Result.OK);
    }

    @Test
    void differenceOverOnePercentEngagesKillSwitchAndNotifies() {
        r.reconcile(NOW);
        exchange.balances.put("BTC", d("0.0095")); // 少 0.0005 BTC = 45 U / 3,900 U = 1.15%
        assertThat(r.reconcile(NOW.plusSeconds(60))).isEqualTo(BalanceReconciler.Result.MISMATCH);
        assertThat(kill.engaged()).isTrue();
        verify(notifier).send(startsWith("live:reconcile:"), contains("余额核对差额 45.00 U"));
    }

    @Test
    void missingBalanceOrPriceIsNotAPassButDoesNotStopEverything() {
        r.reconcile(NOW);
        exchange.down = true;
        assertThat(r.reconcile(NOW.plusSeconds(86400))).isEqualTo(BalanceReconciler.Result.MISSING_DATA);
        exchange.down = false;
        prices.clear();
        assertThat(r.reconcile(NOW.plusSeconds(86500))).isEqualTo(BalanceReconciler.Result.MISSING_DATA);
        assertThat(kill.engaged()).isFalse();
        assertThat(BalanceReconciler.lastOk(store)).isEqualTo(NOW); // 没有更新通过时间：下单前检查不开新仓
        verify(notifier, org.mockito.Mockito.atLeastOnce()).send(startsWith("live:reconcile-missing:"), contains("核对通过前不开新仓"));
    }

    @Test
    void confirmedResumeRebuildsTheBaseline() {
        r.reconcile(NOW);
        exchange.balances.put("USDT", d("1000")); // 用户把多余资金转出
        assertThat(r.reconcile(NOW.plusSeconds(60))).isEqualTo(BalanceReconciler.Result.MISMATCH);
        String code = kill.requestResume(1, NOW.plusSeconds(120));
        assertThat(kill.confirmResume(code, NOW.plusSeconds(180))).isTrue();
        assertThat(r.reconcile(NOW.plusSeconds(240))).isEqualTo(BalanceReconciler.Result.OK);
    }

    @Test
    void remindsToMoveFundsOutWhenExchangeHoldsMoreThanTheCap() {
        exchange.balances.put("USDT", d("4000")); // 4,000 + 0.01 × 90,000 = 4,900 U：未超过 5,000
        r.reconcile(NOW);
        verify(notifier, never()).send(startsWith("live:hold-cap:"), anyString());

        exchange.balances.put("USDT", d("6100")); // 7,000 U：超过 2,000 U
        r.reconcile(NOW.plusSeconds(60));
        verify(notifier).send(startsWith("live:hold-cap:"), contains("多出的约 2000.00 U 转到你自己掌握私钥的链上钱包"));
        verify(notifier).send(startsWith("live:hold-cap:"), contains("不会自动转账"));
    }

    @Test
    void holdCapIsConfigurable() {
        LiveProperties p = new LiveProperties(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, d("10000"), null, null, null, null, null, null, null);
        LiveAccounts accounts = mock(LiveAccounts.class);
        when(accounts.account()).thenReturn(exchange);
        exchange.balances.put("USDT", d("6100"));
        new BalanceReconciler(store, accounts, () -> prices, kill, notifier, p, "Asia/Ho_Chi_Minh").reconcile(NOW);
        verify(notifier, never()).send(startsWith("live:hold-cap:"), anyString());
    }
}
