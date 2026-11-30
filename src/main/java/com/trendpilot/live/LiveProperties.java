package com.trendpilot.live;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 真钱安全门槛的配置（docs/规则说明.md "真钱安全门槛（未启用）"）。
 * <ul>
 * <li>enabled 默认 false、dryRun 默认 true：两道开关都挡住真实下单；当前版本 CapitalAuthority 仍是 NONE_SHADOW_ONLY，
 *     即使两道开关都打开，下单类也拒绝发送（第三道）。</li>
 * <li>apiKey / apiSecret 只放在服务器本机 config/application-local.yml，不进代码仓库，不写日志。</li>
 * <li>resumeConfirm：/startlive 只记录恢复请求，把回复里的确认码填到这里并重启服务，kill switch 才会关闭。</li>
 * <li>maxExchangeHoldUsdt：交易所里最多存放的资金（用户 2026-12-01："不能把钱放太多在BYBIT等中心化交易所"），
 *     超过只发 Telegram 提醒转出，不自动转账（API 不开提币权限）。</li>
 * </ul>
 */
@ConfigurationProperties(prefix = "trendpilot.live")
public record LiveProperties(
        Boolean enabled,
        Boolean dryRun,
        String venue,
        List<String> allowedSymbols,
        Map<String, BigDecimal> strategyCapitalUsdt,
        BigDecimal maxOrderUsdt,
        Integer maxDailyOrders,
        BigDecimal maxDailyUsdt,
        Integer maxQuoteAgeSeconds,
        BigDecimal maxPriceDeviationPct,
        BigDecimal feeRate,
        BigDecimal drawdownHaltPct,
        BigDecimal drawdownKillPct,
        BigDecimal reconcileTolerancePct,
        Integer reconcileMaxAgeHours,
        Integer equityMaxAgeMinutes,
        BigDecimal maxExchangeHoldUsdt,
        Map<String, BigDecimal> simulatedBalances,
        String apiKey,
        String apiSecret,
        String apiBase,
        Integer recvWindowMs,
        String serverIp,
        String resumeConfirm) {

    public LiveProperties {
        enabled = enabled != null && enabled;
        dryRun = dryRun == null || dryRun;
        venue = blank(venue) ? "BYBIT" : venue;
        allowedSymbols = allowedSymbols == null ? List.of("BTCUSDT") : List.copyOf(allowedSymbols);
        strategyCapitalUsdt = strategyCapitalUsdt == null ? Map.of() : Map.copyOf(strategyCapitalUsdt);
        maxOrderUsdt = def(maxOrderUsdt, "1000");
        maxDailyOrders = maxDailyOrders == null ? 20 : maxDailyOrders;
        maxDailyUsdt = def(maxDailyUsdt, "5000");
        maxQuoteAgeSeconds = maxQuoteAgeSeconds == null ? 30 : maxQuoteAgeSeconds;
        maxPriceDeviationPct = def(maxPriceDeviationPct, "1");
        feeRate = def(feeRate, "0.001");
        drawdownHaltPct = def(drawdownHaltPct, "25");
        drawdownKillPct = def(drawdownKillPct, "35");
        reconcileTolerancePct = def(reconcileTolerancePct, "1");
        reconcileMaxAgeHours = reconcileMaxAgeHours == null ? 36 : reconcileMaxAgeHours;
        equityMaxAgeMinutes = equityMaxAgeMinutes == null ? 15 : equityMaxAgeMinutes;
        maxExchangeHoldUsdt = def(maxExchangeHoldUsdt, "5000");
        simulatedBalances = simulatedBalances == null ? Map.of("USDT", new BigDecimal("5000")) : Map.copyOf(simulatedBalances);
        apiBase = blank(apiBase) ? "https://api.bybit.com" : apiBase;
        recvWindowMs = recvWindowMs == null ? 5000 : recvWindowMs;
        serverIp = blank(serverIp) ? "202.182.114.123" : serverIp;
    }

    /** 全部默认值（未启用、演练模式）。 */
    public static LiveProperties defaults() {
        return new LiveProperties(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
    }

    /** 是否配置了 API Key（只看有没有，不读内容）。 */
    public boolean hasCredentials() {
        return !blank(apiKey) && !blank(apiSecret);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static BigDecimal def(BigDecimal v, String d) {
        return v == null ? new BigDecimal(d) : v;
    }

    /** 不把 Key 打进日志或异常信息。 */
    @Override
    public String toString() {
        return "LiveProperties[enabled=" + enabled + ", dryRun=" + dryRun + ", venue=" + venue + ", allowedSymbols=" + allowedSymbols
                + ", credentials=" + (hasCredentials() ? "configured" : "none") + "]";
    }
}
