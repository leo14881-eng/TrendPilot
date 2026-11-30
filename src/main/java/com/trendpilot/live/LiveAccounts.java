package com.trendpilot.live;

import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 当前用哪个交易所账户：配置了 API Key 用 Bybit 只读客户端，否则用模拟账户（不发任何请求）。
 */
@Component
public class LiveAccounts {

    private final LiveProperties props;
    private final RestClient.Builder builder;
    private final ObjectMapper json;
    private volatile ExchangeAccount account;

    public LiveAccounts(LiveProperties props, RestClient.Builder builder, ObjectMapper json) {
        this.props = props;
        this.builder = builder;
        this.json = json;
    }

    public ExchangeAccount account() {
        ExchangeAccount a = account;
        if (a == null) {
            a = props.hasCredentials() ? bybit() : new SimulatedExchange(props.simulatedBalances());
            account = a;
        }
        return a;
    }

    /** Bybit 私有接口客户端；没有 API Key 时返回 null。 */
    public BybitPrivateClient bybit() {
        if (!props.hasCredentials()) return null;
        if (account instanceof BybitPrivateClient c) return c;
        var f = com.trendpilot.health.ApiStatsConfig.requestFactory(10_000, 20_000);
        return new BybitPrivateClient(props, builder.clone().requestFactory(f).baseUrl(props.apiBase()).build(), json,
                System::currentTimeMillis);
    }
}
