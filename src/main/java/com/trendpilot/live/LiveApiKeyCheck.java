package com.trendpilot.live;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 启动自检（实盘风控方案 1.4）：配置了 API Key 时，用只读接口查它的权限，要求
 * 只开现货交易、不开提币、不开合约/期权/理财等其他权限、绑定服务器 IP。不满足就打开 kill switch 并通知。
 * 没有配置 Key 时跳过，不发任何请求。
 */
@Component
public class LiveApiKeyCheck {

    private static final Logger log = LoggerFactory.getLogger(LiveApiKeyCheck.class);
    /** 允许有内容的权限组：现货交易；钱包组只允许内部划转，不能有提币。 */
    static final Set<String> ALLOWED_GROUPS = Set.of("Spot", "Wallet");

    private final LiveProperties props;
    private final LiveAccounts accounts;
    private final KillSwitch killSwitch;
    private final LiveStore store;

    public LiveApiKeyCheck(LiveProperties props, LiveAccounts accounts, KillSwitch killSwitch, LiveStore store) {
        this.props = props;
        this.accounts = accounts;
        this.killSwitch = killSwitch;
        this.store = store;
    }

    /** 检查 API Key 权限查询（BybitPrivateClient.apiKeyInfo）的 result，返回不满足的项（空 = 通过）。 */
    static List<String> problems(JsonNode r, String serverIp) {
        List<String> p = new ArrayList<>();
        if (r == null || r.isMissingNode() || !r.path("permissions").isObject()) {
            p.add("取不到 API Key 权限");
            return p;
        }
        JsonNode perms = r.path("permissions");
        boolean spot = false;
        for (JsonNode s : perms.path("Spot")) spot |= "SpotTrade".equals(s.asText());
        if (!spot) p.add("没有开现货交易权限");
        if (r.path("readOnly").asInt(0) == 1) p.add("API Key 是只读的，不能下单");
        for (JsonNode w : perms.path("Wallet")) {
            if (w.asText().toLowerCase(java.util.Locale.ROOT).contains("withdraw")) p.add("开了提币权限（必须关闭）");
        }
        perms.fields().forEachRemaining(e -> {
            if (!ALLOWED_GROUPS.contains(e.getKey()) && e.getValue().isArray() && !e.getValue().isEmpty()) {
                p.add("开了现货以外的权限：" + e.getKey());
            }
        });
        List<String> ips = new ArrayList<>();
        r.path("ips").forEach(i -> ips.add(i.asText()));
        if (ips.isEmpty() || ips.contains("*")) p.add("没有绑定 IP");
        else if (!ips.contains(serverIp)) p.add("绑定的 IP 不含服务器 " + serverIp);
        return p;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        check(Instant.now());
    }

    /** @return 不满足的项；没有配置 Key 时返回 null（跳过） */
    List<String> check(Instant now) {
        if (!props.hasCredentials()) {
            log.info("真钱门槛：未配置 API Key，跳过权限自检（live.enabled={}，dry-run={}）", props.enabled(), props.dryRun());
            return null;
        }
        List<String> p;
        try {
            p = problems(accounts.bybit().apiKeyInfo(), props.serverIp());
        } catch (RuntimeException e) {
            p = List.of("查询 API Key 权限失败：" + e.getMessage());
        }
        if (p.isEmpty()) {
            store.event(now, "API_KEY_OK", "现货交易、无提币、绑定 " + props.serverIp());
            log.info("真钱门槛：API Key 权限自检通过");
        } else {
            killSwitch.engageAndNotify("live:apikey:" + LiveStore.ts(now).substring(0, 10), "API Key 权限自检没有通过：" + String.join("；", p), now);
        }
        return p;
    }
}
