package com.trendpilot.live;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Bybit v5 私有接口签名：HMAC_SHA256(secret, timestamp + apiKey + recvWindow + 参数)，小写十六进制。
 * GET 的参数是查询字符串，POST 的参数是 JSON 正文。整个项目只有这个类做签名。
 */
public final class BybitSigner {

    private BybitSigner() {
    }

    public static String sign(String secret, long timestamp, String apiKey, int recvWindow, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal((timestamp + apiKey + recvWindow + payload).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(raw);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("签名失败", e);
        }
    }
}
