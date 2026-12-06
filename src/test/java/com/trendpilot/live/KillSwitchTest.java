package com.trendpilot.live;

import static com.trendpilot.live.LiveTestSupport.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import com.trendpilot.notify.Notifier;

class KillSwitchTest {

    @Test
    void engagedStateSurvivesRestart() {
        LiveStore store = LiveTestSupport.store();
        KillSwitch k = new KillSwitch(store, mock(Notifier.class), LiveProperties.defaults());
        assertThat(k.engaged()).isFalse();
        k.engage("Telegram /stoplive", NOW);
        // "重启"：新的实例读同一个数据库
        KillSwitch after = new KillSwitch(store, mock(Notifier.class), LiveProperties.defaults());
        assertThat(after.engaged()).isTrue();
        assertThat(after.reason()).isEqualTo("Telegram /stoplive");
        assertThat(store.eventKinds()).containsExactly("KILL_ON");
    }

    @Test
    void unreadableStateCountsAsEngaged() {
        LiveStore broken = mock(LiveStore.class);
        when(broken.get(anyString())).thenThrow(new IllegalStateException("database is locked"));
        assertThat(new KillSwitch(broken, mock(Notifier.class), LiveProperties.defaults()).engaged()).isTrue();
    }

    @Test
    void startLiveOnlyRecordsARequestAndConfigConfirmationResumes() {
        LiveStore store = LiveTestSupport.store();
        KillSwitch k = new KillSwitch(store, mock(Notifier.class), LiveProperties.defaults());
        assertThat(k.requestResume(1, NOW)).isNull(); // 没打开时不需要恢复
        k.engage("test", NOW);
        String code = k.requestResume(7, NOW);
        assertThat(code).matches("R[0-9A-F]{6}");
        assertThat(k.requestResume(7, NOW)).isEqualTo(code); // 同一条消息重复处理，确认码不变
        assertThat(k.engaged()).isTrue();                     // 只记录请求，没有恢复

        assertThat(k.confirmResume("", NOW)).isFalse();
        assertThat(k.confirmResume("RWRONG", NOW)).isFalse();
        assertThat(k.engaged()).isTrue();
        assertThat(k.confirmResume(code, NOW.plusSeconds(60))).isTrue();
        assertThat(k.engaged()).isFalse();
        // 确认码只能用一次：再停一次后旧确认码无效
        k.engage("again", NOW.plusSeconds(120));
        assertThat(k.confirmResume(code, NOW.plusSeconds(180))).isFalse();
        assertThat(k.engaged()).isTrue();
    }

    @Test
    void expiredResumeRequestDoesNotResume() {
        LiveStore store = LiveTestSupport.store();
        KillSwitch k = new KillSwitch(store, mock(Notifier.class), LiveProperties.defaults());
        k.engage("test", NOW);
        String code = k.requestResume(1, NOW);
        assertThat(k.confirmResume(code, NOW.plus(Duration.ofDays(8)))).isFalse();
        assertThat(k.engaged()).isTrue();
    }

    @Test
    void stopAfterResumeRequestCancelsTheRequest() {
        LiveStore store = LiveTestSupport.store();
        KillSwitch k = new KillSwitch(store, mock(Notifier.class), LiveProperties.defaults());
        k.engage("test", NOW);
        String code = k.requestResume(1, NOW);
        k.engage("Telegram /stoplive", NOW.plusSeconds(5));
        assertThat(k.confirmResume(code, NOW.plusSeconds(10))).isFalse();
    }

    @Test
    void engageAndNotifySendsTelegram() {
        Notifier n = mock(Notifier.class);
        KillSwitch k = new KillSwitch(LiveTestSupport.store(), n, LiveProperties.defaults());
        k.engageAndNotify("live:x", "回撤 36%", NOW);
        assertThat(k.engaged()).isTrue();
        verify(n).send(eq("live:x"), contains("回撤 36%"));
    }

    @Test
    void resumeResetsTheEquityPeakSoADrawdownStopDoesNotRetriggerAtOnce() {
        LiveStore store = LiveTestSupport.store();
        Notifier n = mock(Notifier.class);
        LiveProperties p = LiveTestSupport.enabledDryRun();
        KillSwitch k = new KillSwitch(store, n, p);
        DrawdownBrake brake = new DrawdownBrake(store, k, n, p, "Asia/Ho_Chi_Minh");
        brake.update(new java.math.BigDecimal("10000"), NOW);
        assertThat(brake.update(new java.math.BigDecimal("6000"), NOW.plusSeconds(300))).isEqualTo(DrawdownBrake.Level.KILL);
        String code = k.requestResume(1, NOW.plusSeconds(400));
        assertThat(k.confirmResume(code, NOW.plusSeconds(500))).isTrue();
        assertThat(brake.update(new java.math.BigDecimal("6000"), NOW.plusSeconds(600))).isEqualTo(DrawdownBrake.Level.NORMAL);
        assertThat(k.engaged()).isFalse();
    }
}
