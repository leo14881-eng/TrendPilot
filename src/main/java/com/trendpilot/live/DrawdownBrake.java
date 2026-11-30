package com.trendpilot.live;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Instant;
import java.time.ZoneId;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.trendpilot.notify.Notifier;

/**
 * 账户级回撤刹车（实盘风控方案 1.2）：真钱账户从净值高点回撤 25% 停开新仓（持仓按原规则），回撤 35% 打开 kill switch 并通知。
 * 净值高点存在 live_state，重启后接着用。净值取不到时不更新，下单前检查因"净值数据过期"不开新仓。
 */
@Component
public class DrawdownBrake {

    static final String KEY = "equity";

    public enum Level {
        NORMAL, HALT_NEW, KILL
    }

    /** 净值记录：高点、最近一次、时间。 */
    public record Equity(BigDecimal peak, BigDecimal last, Instant at) {
        public BigDecimal drawdownPct() {
            if (peak.signum() <= 0) return BigDecimal.ZERO;
            return peak.subtract(last).divide(peak, MathContext.DECIMAL64).multiply(LiveOrderGuard.HUNDRED).max(BigDecimal.ZERO);
        }
    }

    private final LiveStore store;
    private final KillSwitch killSwitch;
    private final Notifier notifier;
    private final LiveProperties props;
    private final ZoneId zone;

    public DrawdownBrake(LiveStore store, KillSwitch killSwitch, Notifier notifier, LiveProperties props,
                         @Value("${trendpilot.zone:Asia/Ho_Chi_Minh}") String zone) {
        this.store = store;
        this.killSwitch = killSwitch;
        this.notifier = notifier;
        this.props = props;
        this.zone = ZoneId.of(zone);
    }

    static Equity read(LiveStore store) {
        try {
            return store.get(KEY).map(v -> v.split(" ")).filter(a -> a.length == 3)
                    .map(a -> new Equity(new BigDecimal(a[0]), new BigDecimal(a[1]), Instant.from(LiveStore.TS.parse(a[2]))))
                    .orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 记录一次净值，返回当前刹车级别。 */
    public Level update(BigDecimal equity, Instant now) {
        Equity old = read(store);
        BigDecimal peak = old == null ? equity : old.peak().max(equity);
        Equity e = new Equity(peak, equity, now);
        store.put(KEY, peak.toPlainString() + " " + equity.toPlainString() + " " + LiveStore.ts(now), now);
        BigDecimal dd = e.drawdownPct();
        String day = now.atZone(zone).toLocalDate().toString();
        String pct = dd.setScale(1, java.math.RoundingMode.HALF_UP).toPlainString();
        if (dd.compareTo(props.drawdownKillPct()) >= 0) {
            if (!killSwitch.engaged()) {
                killSwitch.engageAndNotify("live:dd-kill:" + day, "真钱账户从净值高点回撤 " + pct + "%（达到 "
                        + props.drawdownKillPct().toPlainString() + "% 全部暂停线）", now);
            }
            return Level.KILL;
        }
        if (dd.compareTo(props.drawdownHaltPct()) >= 0) {
            store.event(now, "DRAWDOWN_HALT", pct + "%");
            notifier.send("live:dd-halt:" + day, "⚠️ 真钱账户从净值高点回撤 " + pct + "%，已停开新仓（持仓按原规则管理）。回撤到 "
                    + props.drawdownKillPct().toPlainString() + "% 会停止全部真钱交易。");
            return Level.HALT_NEW;
        }
        return Level.NORMAL;
    }
}
