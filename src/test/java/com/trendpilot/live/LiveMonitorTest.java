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
                mock(BalanceReconciler.class), mock(LiveStore.class));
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
                new BalanceReconciler(store, accounts, prices, k, n, p, "Asia/Ho_Chi_Minh"), store);
        assertThat(m.checkEquity(NOW)).isEqualTo(DrawdownBrake.Level.NORMAL);
        assertThat(BalanceReconciler.lastOk(store)).isEqualTo(NOW);
        assertThat(DrawdownBrake.read(store).last()).isEqualByComparingTo("3900");
    }
}
