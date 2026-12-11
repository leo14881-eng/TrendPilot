package com.trendpilot.shortbook;

import java.util.List;

import com.trendpilot.market.BybitClient.FundingRate;
import com.trendpilot.market.BybitClient.PerpInstrument;
import com.trendpilot.market.Kline;

/** 影子做空账本用到的 Bybit USDT 永续公开行情（只读）。取不到时抛异常，调用方按"不动作"处理。 */
public interface PerpMarket {

    List<PerpInstrument> instruments();

    /** 日线，升序，含当天未收盘那根。 */
    List<Kline> dailyKlines(String symbol, int limit);

    /** [startMs, endMs] 内的资金费，升序。 */
    List<FundingRate> funding(String symbol, long startMs, long endMs);

    /** 全部 USDT 永续的 24h 成交额（U），只用来预筛 K1 的候选。 */
    default java.util.Map<String, Double> turnover24h() {
        throw new com.trendpilot.market.MarketDataException("turnover24h 未实现");
    }

    /** 小时线（升序），开盘时间不晚于 endMs。 */
    default List<Kline> hourlyKlines(String symbol, long endMs, int limit) {
        throw new com.trendpilot.market.MarketDataException("hourlyKlines 未实现");
    }
}
