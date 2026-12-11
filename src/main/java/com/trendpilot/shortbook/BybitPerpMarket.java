package com.trendpilot.shortbook;

import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.trendpilot.market.BybitClient;
import com.trendpilot.market.BybitClient.FundingRate;
import com.trendpilot.market.BybitClient.PerpInstrument;
import com.trendpilot.market.Kline;
import com.trendpilot.market.MarketDataException;

/** 复用现有 Bybit 客户端和它的统一限速器（相邻请求 ≥ 100 毫秒、429 / 10006 暂停）；Bybit 未启用时一律按缺数据处理。 */
@Component
public class BybitPerpMarket implements PerpMarket {

    private final ObjectProvider<BybitClient> bybit;

    public BybitPerpMarket(ObjectProvider<BybitClient> bybit) {
        this.bybit = bybit;
    }

    private BybitClient client() {
        BybitClient c = bybit.getIfAvailable();
        if (c == null) throw new MarketDataException("Bybit 行情未启用");
        return c;
    }

    @Override
    public List<PerpInstrument> instruments() {
        return client().linearInstruments();
    }

    @Override
    public List<Kline> dailyKlines(String symbol, int limit) {
        return client().linearDailyKlines(symbol, limit);
    }

    @Override
    public List<FundingRate> funding(String symbol, long startMs, long endMs) {
        return client().fundingHistory(symbol, startMs, endMs);
    }

    @Override
    public java.util.Map<String, Double> turnover24h() {
        return client().linearTurnover24h();
    }

    @Override
    public List<Kline> hourlyKlines(String symbol, long endMs, int limit) {
        return client().linearHourlyKlines(symbol, endMs, limit);
    }
}
