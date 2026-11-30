package com.trendpilot.live;

import java.util.Map;

/** 构造好的 Bybit 下单请求（路径、JSON 正文、签名头）。toString 不输出签名头。 */
public record BybitOrderRequest(String path, String body, Map<String, String> headers) {

    public BybitOrderRequest {
        headers = Map.copyOf(headers);
    }

    @Override
    public String toString() {
        return "BybitOrderRequest[path=" + path + ", body=" + body + "]";
    }
}
