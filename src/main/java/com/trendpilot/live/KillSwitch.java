package com.trendpilot.live;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.trendpilot.notify.Notifier;

/**
 * 一键停止全部真钱交易（实盘风控方案 1.5）。
 * <ul>
 * <li>状态存在数据库 live_state，重启后仍然有效；读不到状态时按"已打开"处理（数据缺失只能导致不动作）。</li>
 * <li>打开：Telegram /stoplive、账户回撤 35%、余额核对差额超过 1%、API Key 自检不通过。</li>
 * <li>恢复要两步：Telegram /startlive 只记录请求并给出确认码；把确认码填进服务器本地配置
 *     trendpilot.live.resume-confirm 并重启服务，启动时核对一致才关闭（防止误触）。确认码 7 天内有效、只能用一次。</li>
 * </ul>
 */
@Component
public class KillSwitch {

    private static final Logger log = LoggerFactory.getLogger(KillSwitch.class);
    static final String KEY = "kill-switch";
    static final String RESUME_KEY = "resume-request";
    static final Duration RESUME_VALID = Duration.ofDays(7);

    private final LiveStore store;
    private final Notifier notifier;
    private final LiveProperties props;
    private final SecureRandom random = new SecureRandom();

    public KillSwitch(LiveStore store, Notifier notifier, LiveProperties props) {
        this.store = store;
        this.notifier = notifier;
        this.props = props;
    }

    /** kill switch 是否打开；数据库读不到时返回 true。 */
    public boolean engaged() {
        try {
            return store.get(KEY).map(v -> v.startsWith("ON")).orElse(false);
        } catch (RuntimeException e) {
            log.warn("读取 kill switch 状态失败，按已打开处理：{}", e.toString());
            return true;
        }
    }

    /** 打开 kill switch 的原因（没打开时为空）。 */
    public String reason() {
        try {
            return store.get(KEY).filter(v -> v.startsWith("ON")).map(v -> v.substring(Math.min(3, v.length()))).orElse("");
        } catch (RuntimeException e) {
            return "状态读取失败";
        }
    }

    /** 打开 kill switch 并持久化；已经打开时只补一条记录。 */
    public synchronized void engage(String reason, Instant now) {
        boolean was = engaged();
        store.put(KEY, "ON " + reason, now);
        store.remove(RESUME_KEY); // 之前的恢复请求作废
        store.event(now, "KILL_ON", reason);
        if (!was) log.warn("真钱交易已停止（kill switch 打开）：{}", reason);
    }

    /** 打开 kill switch 并发 Telegram 通知。 */
    public void engageAndNotify(String eventKey, String reason, Instant now) {
        engage(reason, now);
        try {
            notifier.send(eventKey, "⛔ 真钱交易已停止（kill switch 打开）\n原因：" + reason
                    + "\n恢复：发 /startlive 拿确认码，再在服务器本地配置里确认。");
        } catch (RuntimeException e) {
            log.warn("kill switch 通知没有发出：{}", e.toString());
        }
    }

    /**
     * /startlive：只记录恢复请求，返回确认码。同一条 Telegram 消息重复处理时返回同一个确认码。
     *
     * @return 确认码；kill switch 没打开时返回 null
     */
    public synchronized String requestResume(long updateId, Instant now) {
        if (!engaged()) return null;
        var existing = store.get(RESUME_KEY).map(v -> v.split(" ", 3));
        if (existing.isPresent() && existing.get().length == 3 && existing.get()[0].equals(String.valueOf(updateId))) {
            return existing.get()[1];
        }
        String code = "R" + HexFormat.of().formatHex(bytes()).toUpperCase();
        store.put(RESUME_KEY, updateId + " " + code + " " + LiveStore.ts(now), now);
        store.event(now, "RESUME_REQUESTED", code);
        return code;
    }

    private byte[] bytes() {
        byte[] b = new byte[3];
        random.nextBytes(b);
        return b;
    }

    /**
     * 启动时核对本地配置里的确认码：kill switch 打开、有 7 天内的恢复请求、确认码一致，才关闭。
     *
     * @return 是否已恢复
     */
    public synchronized boolean confirmResume(String confirmCode, Instant now) {
        if (confirmCode == null || confirmCode.isBlank() || !engaged()) return false;
        var req = store.get(RESUME_KEY).map(v -> v.split(" ", 3)).filter(a -> a.length == 3);
        if (req.isEmpty()) {
            log.info("配置里有恢复确认码，但没有待确认的 /startlive 请求，kill switch 保持打开");
            return false;
        }
        String code = req.get()[1];
        Instant at = java.time.Instant.from(LiveStore.TS.parse(req.get()[2]));
        if (!code.equals(confirmCode.trim())) {
            log.warn("恢复确认码和 /startlive 请求不一致，kill switch 保持打开");
            return false;
        }
        if (Duration.between(at, now).compareTo(RESUME_VALID) > 0) {
            log.warn("恢复请求已超过 7 天，kill switch 保持打开，请重新发 /startlive");
            return false;
        }
        store.put(KEY, "OFF", now);
        store.remove(RESUME_KEY);
        store.remove(BalanceReconciler.BASELINE_KEY); // 用户确认过当前余额：下次核对按当时余额重新建立记账基准
        store.remove(BalanceReconciler.BASELINE_ORDER_KEY);
        store.remove(DrawdownBrake.KEY);              // 净值高点从恢复时的净值重新算，否则回撤停机后一恢复就会再停
        store.event(now, "KILL_OFF", "确认码 " + code);
        return true;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        Instant now = Instant.now();
        try {
            if (confirmResume(props.resumeConfirm(), now)) {
                notifier.send("live:resume:" + props.resumeConfirm().trim(), "✅ 已按服务器本地配置确认恢复，kill switch 已关闭。"
                        + (props.enabled() ? (props.dryRun() ? "当前为演练模式，只记录不下单。" : "") : "真钱交易仍未启用（live.enabled=false）。"));
            }
        } catch (RuntimeException e) {
            log.warn("核对恢复确认码失败，kill switch 保持原状：{}", e.toString());
        }
    }
}
