package com.trendpilot.job;

import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.trendpilot.notify.Notifier;
import com.trendpilot.portfolio.ShadowBook;

/**
 * V2 停开新仓（用户 2026-12-29）：不买新币、不加仓，已有持仓照原规则卖出。只挡 V2，不影响 V1 观察和其他账本。
 * <ul>
 * <li><b>回撤</b>：V2 净值（资金 = 硬顶 20,000 U + 已实现 + 未实现，从账本第一条权益记录算起）从高点回撤超过 25% 就停，
 *     口径和影子变体的 25% 停开新仓、状态摘要的"净值最大回撤%"一致。停了以后不自动恢复（记在 app_state）；</li>
 * <li><b>用户停用</b>：{@code trendpilot.v2-entries.stopped-note} 写了原因就停。</li>
 * </ul>
 * 净值读不出来的那一轮也不买（数据缺失只能导致不动作），但不记成停开。
 */
@Component
public class V2EntryStop {

    private static final Logger log = LoggerFactory.getLogger(V2EntryStop.class);

    /** 回撤触发后的记录：时间|原因。要恢复开仓需要人工删除这一条。 */
    static final String DD_KEY = "v2:entry-stop-dd";
    /** 当前状态的说明（状态摘要读取）；空 = 正常开仓。 */
    public static final String STATUS_KEY = "v2:entry-stop";
    static final double MAX_NAV_DD = com.trendpilot.variant.AutoPromoter.MAX_NAV_DD;

    private final JdbcClient jdbc;
    private final AppState state;
    private final Notifier notifier;
    private final ShadowBook book;
    private final String stoppedNote;

    public V2EntryStop(JdbcClient jdbc, AppState state, Notifier notifier, ShadowBook book,
                       @Value("${trendpilot.v2-entries.stopped-note:}") String stoppedNote) {
        this.jdbc = jdbc;
        this.state = state;
        this.notifier = notifier;
        this.book = book;
        this.stoppedNote = stoppedNote == null ? "" : stoppedNote.trim();
    }

    /** 每轮 Discovery 买入前调用：返回停开新仓的原因；空 = 可以开仓。 */
    public Optional<String> check(Instant now) {
        try {
            String dd = state.get(DD_KEY).filter(s -> !s.isBlank()).orElse(null);
            if (dd == null) {
                double x = drawdown();
                if (x > MAX_NAV_DD) {
                    String why = String.format(Locale.ROOT, "净值回撤 %.1f%% 超过 25%% 上限", x * 100);
                    dd = now + "|" + why;
                    state.put(DD_KEY, dd);
                    log.warn("V2 {}，停开新仓", why);
                    notifier.send("v2:entry-stop", "🛑 V2 停开新仓：" + why + "。现有持仓按原规则卖出（影子，不涉及真钱）。");
                }
            }
            StringBuilder why = new StringBuilder();
            if (dd != null) why.append(dd.substring(dd.indexOf('|') + 1));
            if (!stoppedNote.isEmpty()) why.append(why.isEmpty() ? "" : "；").append(stoppedNote);
            state.put(STATUS_KEY, why.toString());
            return why.isEmpty() ? Optional.empty() : Optional.of(why.toString());
        } catch (RuntimeException e) {
            log.warn("V2 净值回撤算不出来，本轮不开新仓：{}", e.toString());
            return Optional.of("净值回撤暂时算不出来");
        }
    }

    /** 当前净值离高点的回撤（0～1）。 */
    double drawdown() {
        double cap = book.capital();
        double cur = book.realizedPnl() + book.unrealizedPnl();
        double base = jdbc.sql("SELECT realized + unrealized FROM equity_curve WHERE book = 'V2' ORDER BY at, id LIMIT 1")
                .query(Double.class).optional().orElse(0.0);
        double max = jdbc.sql("SELECT IFNULL(MAX(realized + unrealized), :b) FROM equity_curve WHERE book = 'V2'")
                .param("b", base).query(Double.class).single();
        double peak = cap + Math.max(0, Math.max(max, cur) - base);
        return (peak - (cap + cur - base)) / peak;
    }
}
