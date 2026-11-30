package com.trendpilot.live;

import java.math.BigDecimal;
import java.util.Map;

/** 没有 API Key 时用的模拟交易所账户：余额固定为配置 trendpilot.live.simulated-balances，不发任何请求。 */
public class SimulatedExchange implements ExchangeAccount {

    private final Map<String, BigDecimal> balances;

    public SimulatedExchange(Map<String, BigDecimal> balances) {
        this.balances = Map.copyOf(balances);
    }

    @Override
    public Map<String, BigDecimal> balances() {
        return balances;
    }

    @Override
    public String name() {
        return "模拟账户";
    }
}
