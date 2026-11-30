package com.trendpilot.live;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 一笔"本来要下的单"。
 *
 * @param signalId   信号 ID：幂等键，同一信号只接受一次
 * @param strategy   策略名（对应 trendpilot.live.strategy-capital-usdt 里的一项）
 * @param venue      交易所（目前只允许 BYBIT）
 * @param symbol     交易对，例如 BTCUSDT
 * @param qty        基础币数量
 * @param price      计划限价
 * @param marketLast 下单时的最新成交价
 * @param marketAt   最新成交价的时间
 */
public record OrderIntent(String signalId, String strategy, String venue, String symbol, Side side, BigDecimal qty,
                          BigDecimal price, BigDecimal marketLast, Instant marketAt) {

    /** 金额（USDT）；数量或价格缺失时为 null。 */
    public BigDecimal notional() {
        return qty == null || price == null ? null : qty.multiply(price);
    }

    /** 基础币，例如 BTCUSDT → BTC。 */
    public String baseAsset() {
        return symbol != null && symbol.endsWith("USDT") ? symbol.substring(0, symbol.length() - 4) : null;
    }
}
