package com.trendpilot.live;

import static com.trendpilot.live.LiveTestSupport.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.ObjectMapper;

class BybitPrivateClientTest {

    static final LiveProperties P = LiveTestSupport.props(true, true, "key123", "secret123");

    @Test
    void signatureMatchesBybitV5Recipe() {
        // HMAC_SHA256("secret123", "1700000000000" + "key123" + "5000" + "accountType=UNIFIED")，用 Python hmac 独立算出
        assertThat(BybitSigner.sign("secret123", 1_700_000_000_000L, "key123", 5000, "accountType=UNIFIED"))
                .isEqualTo("27f133eed625ddd7d5bafcfe3b64f7b8748355cc09d08ec4f279b658dc3ab964");
    }

    @Test
    void readsWalletBalanceWithSignedGet() {
        RestClient.Builder b = RestClient.builder().baseUrl("https://api.bybit.com");
        MockRestServiceServer server = MockRestServiceServer.bindTo(b).build();
        server.expect(requestTo("https://api.bybit.com/v5/account/wallet-balance?accountType=UNIFIED"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-BAPI-API-KEY", "key123"))
                .andExpect(header("X-BAPI-TIMESTAMP", "1700000000000"))
                .andExpect(header("X-BAPI-SIGN", "27f133eed625ddd7d5bafcfe3b64f7b8748355cc09d08ec4f279b658dc3ab964"))
                .andRespond(withSuccess("""
                        {"retCode":0,"retMsg":"OK","result":{"list":[{"coin":[
                          {"coin":"USDT","walletBalance":"1234.5"},{"coin":"BTC","walletBalance":"0.01"}]}]}}""",
                        MediaType.APPLICATION_JSON));
        var c = new BybitPrivateClient(P, b.build(), new ObjectMapper(), () -> 1_700_000_000_000L);
        assertThat(c.balances()).containsEntry("USDT", new BigDecimal("1234.5")).containsEntry("BTC", new BigDecimal("0.01"));
        server.verify();
    }

    @Test
    void errorResponseIsMissingDataNotZero() {
        RestClient.Builder b = RestClient.builder().baseUrl("https://api.bybit.com");
        MockRestServiceServer server = MockRestServiceServer.bindTo(b).build();
        server.expect(requestTo("https://api.bybit.com/v5/account/wallet-balance?accountType=UNIFIED"))
                .andRespond(withSuccess("{\"retCode\":10003,\"retMsg\":\"API key is invalid.\"}", MediaType.APPLICATION_JSON));
        var c = new BybitPrivateClient(P, b.build(), new ObjectMapper(), () -> 1L);
        assertThatThrownBy(c::balances).hasMessageContaining("retCode=10003");
    }

    @Test
    void buildsSignedSpotLimitIocOrderWithoutSendingIt() {
        RestClient.Builder b = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(b).build(); // 没有期望：构造时发请求就会失败
        var c = new BybitPrivateClient(P, b.build(), new ObjectMapper(), () -> 1_700_000_000_000L);
        BybitOrderRequest req = c.buildOrder(LiveTestSupport.buy("btc-daily:2026-12-01:1", "0.0100", "90000.00"));
        assertThat(req.path()).isEqualTo("/v5/order/create");
        assertThat(req.body()).isEqualTo("{\"category\":\"spot\",\"symbol\":\"BTCUSDT\",\"side\":\"Buy\",\"orderType\":\"Limit\","
                + "\"timeInForce\":\"IOC\",\"qty\":\"0.01\",\"price\":\"90000\",\"orderLinkId\":\"btc-daily-2026-12-01-1\"}");
        assertThat(req.headers().get("X-BAPI-SIGN"))
                .isEqualTo(BybitSigner.sign("secret123", 1_700_000_000_000L, "key123", 5000, req.body()));
        assertThat(req.toString()).doesNotContain("key123").doesNotContain(req.headers().get("X-BAPI-SIGN"));
        server.verify();
        assertThat(NOW).isNotNull();
    }

    @Test
    void cannotBeCreatedWithoutKey() {
        assertThatThrownBy(() -> new BybitPrivateClient(LiveProperties.defaults(), RestClient.create(), new ObjectMapper(), () -> 1L))
                .hasMessageContaining("没有配置 API Key");
    }

    @Test
    void orderLinkIdIsBoundedTo36Chars() {
        assertThat(BybitPrivateClient.orderLinkId("x".repeat(50))).hasSize(36);
    }
}
