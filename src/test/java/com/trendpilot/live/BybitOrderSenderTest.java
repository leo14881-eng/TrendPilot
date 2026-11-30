package com.trendpilot.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/** 证明：默认配置（以及当前版本的任何配置）下，下单类不会发出 HTTP 请求。 */
class BybitOrderSenderTest {

    static LiveProperties fromApplicationYml() throws Exception {
        var env = new StandardEnvironment();
        new YamlPropertySourceLoader().load("app", new ClassPathResource("application.yml"))
                .forEach(ps -> env.getPropertySources().addLast(ps));
        return Binder.get(env).bind("trendpilot.live", LiveProperties.class).get();
    }

    @Test
    void applicationYmlDefaultsAreOffAndDryRun() throws Exception {
        LiveProperties p = fromApplicationYml();
        assertThat(p.enabled()).isFalse();
        assertThat(p.dryRun()).isTrue();
        assertThat(p.hasCredentials()).isFalse();
        assertThat(p.allowedSymbols()).containsExactly("BTCUSDT");
        assertThat(p.maxExchangeHoldUsdt()).isEqualByComparingTo("5000");
        assertThat(p.maxQuoteAgeSeconds()).isEqualTo(30);
        assertThat(p.drawdownHaltPct()).isEqualByComparingTo("25");
        assertThat(p.drawdownKillPct()).isEqualByComparingTo("35");
        assertThat(p.reconcileTolerancePct()).isEqualByComparingTo("1");
        assertThat(p.serverIp()).isEqualTo("202.182.114.123");
        assertThat(LiveProperties.defaults().enabled()).isFalse();
        assertThat(LiveProperties.defaults().dryRun()).isTrue();
    }

    static void assertNoRequest(LiveProperties p) {
        RestClient.Builder b = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(b).build(); // 没有设置任何期望：发出请求就会失败
        BybitOrderSender sender = new BybitOrderSender(p, b);
        assertThat(sender.allowed()).isFalse();
        assertThatThrownBy(() -> sender.send(new BybitOrderRequest("/v5/order/create", "{}", Map.of())))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("真实下单未开放");
        server.verify();
    }

    @Test
    void defaultConfigNeverSends() throws Exception {
        assertNoRequest(fromApplicationYml());
        assertNoRequest(LiveProperties.defaults());
    }

    @Test
    void enabledButDryRunNeverSends() {
        assertNoRequest(LiveTestSupport.props(true, true, "k", "s"));
    }

    @Test
    void bothSwitchesFlippedStillBlockedByShadowOnlyCapitalAuthority() {
        assertNoRequest(LiveTestSupport.props(true, false, "k", "s"));
        assertNoRequest(LiveTestSupport.props(true, false, null, null));
    }

    @Test
    void propertiesNeverPrintTheKey() {
        assertThat(LiveTestSupport.props(true, true, "MYKEY", "MYSECRET").toString())
                .doesNotContain("MYKEY").doesNotContain("MYSECRET").contains("credentials=configured");
    }
}
