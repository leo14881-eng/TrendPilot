package com.trendpilot.live;

import static com.trendpilot.live.LiveTestSupport.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trendpilot.notify.Notifier;

class LiveApiKeyCheckTest {

    static final String IP = "202.182.114.123";

    static JsonNode info(String spot, String wallet, String contract, String ips, int readOnly) throws Exception {
        return new ObjectMapper().readTree("""
                {"readOnly":%d,"ips":%s,"permissions":{"ContractTrade":%s,"Spot":%s,"Wallet":%s,"Options":[],
                 "Derivatives":[],"CopyTrading":[],"BlockTrade":[],"Exchange":[],"NFT":[],"Affiliate":[]}}"""
                .formatted(readOnly, ips, contract, spot, wallet));
    }

    @Test
    void spotOnlyNoWithdrawBoundToServerIpPasses() throws Exception {
        assertThat(LiveApiKeyCheck.problems(info("[\"SpotTrade\"]", "[]", "[]", "[\"" + IP + "\"]", 0), IP)).isEmpty();
        assertThat(LiveApiKeyCheck.problems(info("[\"SpotTrade\"]", "[\"AccountTransfer\"]", "[]", "[\"" + IP + "\"]", 0), IP)).isEmpty();
    }

    @Test
    void withdrawOtherProductsOrMissingIpBindingFail() throws Exception {
        assertThat(LiveApiKeyCheck.problems(info("[\"SpotTrade\"]", "[\"Withdraw\"]", "[]", "[\"" + IP + "\"]", 0), IP))
                .contains("开了提币权限（必须关闭）");
        assertThat(LiveApiKeyCheck.problems(info("[\"SpotTrade\"]", "[]", "[\"Order\",\"Position\"]", "[\"" + IP + "\"]", 0), IP))
                .contains("开了现货以外的权限：ContractTrade");
        assertThat(LiveApiKeyCheck.problems(info("[\"SpotTrade\"]", "[]", "[]", "[\"*\"]", 0), IP)).contains("没有绑定 IP");
        assertThat(LiveApiKeyCheck.problems(info("[\"SpotTrade\"]", "[]", "[]", "[\"1.2.3.4\"]", 0), IP))
                .contains("绑定的 IP 不含服务器 " + IP);
        assertThat(LiveApiKeyCheck.problems(info("[]", "[]", "[]", "[\"" + IP + "\"]", 0), IP)).contains("没有开现货交易权限");
        assertThat(LiveApiKeyCheck.problems(new ObjectMapper().createObjectNode(), IP)).contains("取不到 API Key 权限");
    }

    @Test
    void skipsWithoutKeyAndSendsNoRequest() {
        LiveAccounts accounts = mock(LiveAccounts.class);
        LiveStore store = LiveTestSupport.store();
        KillSwitch k = new KillSwitch(store, mock(Notifier.class), LiveProperties.defaults());
        assertThat(new LiveApiKeyCheck(LiveProperties.defaults(), accounts, k, store).check(NOW)).isNull();
        verifyNoInteractions(accounts);
        assertThat(k.engaged()).isFalse();
    }

    @Test
    void badKeyEngagesKillSwitch() throws Exception {
        LiveProperties p = LiveTestSupport.props(false, true, "k", "s");
        LiveAccounts accounts = mock(LiveAccounts.class);
        BybitPrivateClient client = mock(BybitPrivateClient.class);
        when(accounts.bybit()).thenReturn(client);
        when(client.apiKeyInfo()).thenReturn(info("[\"SpotTrade\"]", "[\"Withdraw\"]", "[]", "[\"*\"]", 0));
        LiveStore store = LiveTestSupport.store();
        KillSwitch k = new KillSwitch(store, mock(Notifier.class), p);
        assertThat(new LiveApiKeyCheck(p, accounts, k, store).check(NOW)).hasSize(2);
        assertThat(k.engaged()).isTrue();
        assertThat(k.reason()).contains("提币");
    }
}
