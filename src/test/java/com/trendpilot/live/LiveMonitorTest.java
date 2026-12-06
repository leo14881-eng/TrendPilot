package com.trendpilot.live;

import static com.trendpilot.live.LiveTestSupport.NOW;
import static com.trendpilot.live.LiveTestSupport.d;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.trendpilot.notify.Notifier;

class LiveMonitorTest {

    @Test
    void disabledMonitorTouchesNothing() {
        LiveAccounts accounts = mock(LiveAccounts.class);
        LivePrices prices = mock(LivePrices.class);
        LiveMonitor m = new LiveMonitor(LiveProperties.defaults(), accounts, prices, mock(DrawdownBrake.class),
                mock(BalanceReconciler.class), mock(LiveStore.class), mock(KillSwitch.class), mock(LiveOrderService.class));
        m.every5Minutes();
        m.daily();
        verifyNoInteractions(accounts, prices);
    }

    @Test
    void equityCheckReconcilesFirstAndRecordsEquity() {
        LiveProperties p = LiveTestSupport.enabledDryRun();
        LiveStore store = LiveTestSupport.store();
        Notifier n = mock(Notifier.class);
        KillSwitch k = new KillSwitch(store, n, p);
        LiveAccounts accounts = mock(LiveAccounts.class);
        when(accounts.account()).thenReturn(new SimulatedExchange(Map.of("USDT", d("3000"), "BTC", d("0.01"))));
        LivePrices prices = () -> Map.of("BTCUSDT", d("90000"));
        LiveMonitor m = new LiveMonitor(p, accounts, prices, new DrawdownBrake(store, k, n, p, "Asia/Ho_Chi_Minh"),
                new BalanceReconciler(store, accounts, prices, k, n, p, "Asia/Ho_Chi_Minh"), store, k, mock(LiveOrderService.class));
        assertThat(m.checkEquity(NOW)).isEqualTo(DrawdownBrake.Level.NORMAL);
        assertThat(BalanceReconciler.lastOk(store)).isEqualTo(NOW);
        assertThat(DrawdownBrake.read(store).last()).isEqualByComparingTo("3900");
    }

    @Test
    void whileStoppedTheFiveMinuteCheckDoesNotReRunReconcile() {
        LiveProperties p = LiveTestSupport.enabledDryRun();
        LiveStore store = LiveTestSupport.store();
        KillSwitch k = new KillSwitch(store, mock(Notifier.class), p);
        k.engage("test", NOW);
        LiveAccounts accounts = mock(LiveAccounts.class);
        when(accounts.account()).thenReturn(new SimulatedExchange(Map.of("USDT", d("3000"))));
        BalanceReconciler rec = mock(BalanceReconciler.class);
        LiveMonitor m = new LiveMonitor(p, accounts, () -> Map.of("BTCUSDT", d("90000")),
                new DrawdownBrake(store, k, mock(Notifier.class), p, "Asia/Ho_Chi_Minh"), rec, store, k, mock(LiveOrderService.class));
        m.checkEquity(NOW);
        org.mockito.Mockito.verifyNoInteractions(rec);
    }
}
