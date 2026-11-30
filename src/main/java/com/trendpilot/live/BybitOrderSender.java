package com.trendpilot.live;

import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.trendpilot.common.CapitalAuthority;

/**
 * 整个项目里唯一会发真实下单 HTTP 请求的地方。发送前同时检查：
 * <ol>
 * <li>trendpilot.live.enabled=true（默认 false）；</li>
 * <li>trendpilot.live.dry-run=false（默认 true）；</li>
 * <li>CapitalAuthority 不是 NONE_SHADOW_ONLY（当前版本固定是，要改必须改代码并经用户明确同意）；</li>
 * <li>配置了 API Key。</li>
 * </ol>
 * 任何一条不满足就拒绝并抛异常，不发请求。只有 LiveOrderService 可以调用它（测试里用 ArchUnit 约束）。
 */
@Component
public class BybitOrderSender {

    private final LiveProperties props;
    private final RestClient.Builder builder;

    public BybitOrderSender(LiveProperties props, RestClient.Builder builder) {
        this.props = props;
        this.builder = builder;
    }

    /** 是否允许发真实下单请求。 */
    public boolean allowed() {
        return props.enabled() && !props.dryRun() && CapitalAuthority.CURRENT != CapitalAuthority.NONE_SHADOW_ONLY
                && props.hasCredentials();
    }

    public String send(BybitOrderRequest request) {
        if (!allowed()) {
            throw new IllegalStateException("真实下单未开放（live.enabled=" + props.enabled() + "，live.dry-run=" + props.dryRun()
                    + "，capital_authority=" + CapitalAuthority.CURRENT + "）");
        }
        return builder.baseUrl(props.apiBase()).build().post().uri(request.path())
                .headers(h -> request.headers().forEach(h::set))
                .header("Content-Type", "application/json")
                .body(request.body()).retrieve().body(String.class);
    }
}
