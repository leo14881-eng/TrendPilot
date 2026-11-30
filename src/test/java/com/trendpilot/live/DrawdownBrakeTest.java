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

import org.junit.jupiter.api.Test;

import com.trendpilot.notify.Notifier;

class DrawdownBrakeTest {

    @Test
    void haltsNewBuysAt25AndStopsEverythingAt35() {
        LiveStore store = LiveTestSupport.store();
        Notifier n = mock(Notifier.class);
        KillSwitch k = new KillSwitch(store, n, LiveProperties.defaults());
        DrawdownBrake b = new DrawdownBrake(store, k, n, LiveProperties.defaults(), "Asia/Ho_Chi_Minh");

        assertThat(b.update(d("10000"), NOW)).isEqualTo(DrawdownBrake.Level.NORMAL);
        assertThat(b.update(d("8000"), NOW.plusSeconds(300))).isEqualTo(DrawdownBrake.Level.NORMAL); // 回撤 20%
        verify(n, never()).send(anyString(), anyString());

        assertThat(b.update(d("7400"), NOW.plusSeconds(600))).isEqualTo(DrawdownBrake.Level.HALT_NEW); // 26%
        verify(n).send(startsWith("live:dd-halt:"), contains("已停开新仓"));
        assertThat(k.engaged()).isFalse();
        assertThat(DrawdownBrake.read(store).drawdownPct()).isEqualByComparingTo("26");

        assertThat(b.update(d("6400"), NOW.plusSeconds(900))).isEqualTo(DrawdownBrake.Level.KILL); // 36%
        assertThat(k.engaged()).isTrue();
        verify(n).send(startsWith("live:dd-kill:"), contains("回撤 36.0%"));
    }

    @Test
    void peakSurvivesRestartAndOnlyRises() {
        LiveStore store = LiveTestSupport.store();
        Notifier n = mock(Notifier.class);
        KillSwitch k = new KillSwitch(store, n, LiveProperties.defaults());
        new DrawdownBrake(store, k, n, LiveProperties.defaults(), "Asia/Ho_Chi_Minh").update(d("12000"), NOW);
        DrawdownBrake restarted = new DrawdownBrake(store, k, n, LiveProperties.defaults(), "Asia/Ho_Chi_Minh");
        restarted.update(d("9000"), NOW.plusSeconds(300));
        DrawdownBrake.Equity e = DrawdownBrake.read(store);
        assertThat(e.peak()).isEqualByComparingTo("12000");
        assertThat(e.drawdownPct()).isEqualByComparingTo("25");
    }
}
