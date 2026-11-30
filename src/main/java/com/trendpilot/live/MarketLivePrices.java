package com.trendpilot.live;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.trendpilot.market.Markets;
import com.trendpilot.market.Ticker24h;
import com.trendpilot.market.Venue;
import com.trendpilot.market.VenueMarket;

/** 用现有的 Bybit 公开行情缓存取最新价（一次批量请求，和影子盘共用缓存，不额外增加请求）。 */
@Component
public class MarketLivePrices implements LivePrices {

    private final ObjectProvider<Markets> markets;

    public MarketLivePrices(ObjectProvider<Markets> markets) {
        this.markets = markets;
    }

    @Override
    public Map<String, BigDecimal> last() {
        Markets m = markets.getIfAvailable();
        VenueMarket v = m == null ? null : m.get(Venue.BYBIT);
        Map<String, BigDecimal> out = new HashMap<>();
        if (v == null) return out;
        for (Ticker24h t : v.tickers().tickers24h()) {
            if (t.lastPrice() > 0) out.put(t.symbol(), BigDecimal.valueOf(t.lastPrice()));
        }
        return out;
    }
}
