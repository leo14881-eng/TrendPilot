package com.trendpilot.live;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Bybit v5 私有接口客户端骨架：签名、只读查询（余额、成交记录、API Key 权限）和下单请求的构造。
 * <b>这个类不发下单请求</b>：下单的 HTTP 调用只在 {@link BybitOrderSender}，被两道开关和 CapitalAuthority 挡住。
 * 没有配置 API Key 时不会被创建。
 */
public class BybitPrivateClient implements ExchangeAccount {

    static final String WALLET = "/v5/account/wallet-balance";
    static final String EXECUTIONS = "/v5/execution/list";
    static final String KEY_INFO = "/v5/user/query-api";
    static final String ORDER_CREATE = "/v5/order/create";
    static final String ORDER_HISTORY = "/v5/order/history";
    /** 不会再有成交的订单状态（Bybit v5 orderStatus）。 */
    static final java.util.Set<String> FINAL_STATUS = java.util.Set.of("Filled", "PartiallyFilledCanceled", "Cancelled", "Rejected",
            "Deactivated");

    private final LiveProperties props;
    private final RestClient http;
    private final ObjectMapper json;
    private final LongSupplier clockMs;

    public BybitPrivateClient(LiveProperties props, RestClient http, ObjectMapper json, LongSupplier clockMs) {
        if (!props.hasCredentials()) throw new IllegalStateException("没有配置 API Key");
        this.props = props;
        this.http = http;
        this.json = json;
        this.clockMs = clockMs;
    }

    @Override
    public String name() {
        return "Bybit";
    }

    /** 统一账户钱包余额（只读）。 */
    @Override
    public Map<String, BigDecimal> balances() {
        JsonNode r = signedGet(WALLET, "accountType=UNIFIED");
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        JsonNode list = r.path("list");
        if (!list.isArray() || list.isEmpty()) throw new IllegalStateException("Bybit 余额返回为空");
        for (JsonNode c : list.get(0).path("coin")) {
            String coin = c.path("coin").asText("");
            String bal = c.path("walletBalance").asText("");
            if (coin.isEmpty() || bal.isEmpty()) throw new IllegalStateException("Bybit 余额字段缺失");
            out.put(coin, new BigDecimal(bal));
        }
        return out;
    }

    /** 一笔成交（只读）。 */
    public record Execution(String symbol, String side, BigDecimal qty, BigDecimal price, BigDecimal fee, String orderLinkId,
                            long timeMs) {
    }

    /** 最近的现货成交记录（只读，最多 50 条）。 */
    public List<Execution> executions() {
        JsonNode r = signedGet(EXECUTIONS, "category=spot&limit=50");
        List<Execution> out = new ArrayList<>();
        for (JsonNode e : r.path("list")) {
            out.add(new Execution(e.path("symbol").asText(), e.path("side").asText(), new BigDecimal(e.path("execQty").asText("0")),
                    new BigDecimal(e.path("execPrice").asText("0")), new BigDecimal(e.path("execFee").asText("0")),
                    e.path("orderLinkId").asText(""), e.path("execTime").asLong()));
        }
        return out;
    }

    /** 当前 API Key 的权限和绑定 IP（只读）。 */
    public JsonNode apiKeyInfo() {
        return signedGet(KEY_INFO, "");
    }

    /**
     * 构造现货限价 IOC 下单请求（只构造、签名，不发送）。orderLinkId 用信号 ID，交易所那边也能防重复。
     */
    public BybitOrderRequest buildOrder(OrderIntent o) {
        ObjectNode body = json.createObjectNode();
        body.put("category", "spot");
        body.put("symbol", o.symbol());
        body.put("side", o.side() == Side.BUY ? "Buy" : "Sell");
        body.put("orderType", "Limit");
        body.put("timeInForce", "IOC");
        body.put("qty", o.qty().stripTrailingZeros().toPlainString());
        body.put("price", o.price().stripTrailingZeros().toPlainString());
        body.put("orderLinkId", orderLinkId(o.signalId()));
        String text = body.toString();
        return new BybitOrderRequest(ORDER_CREATE, text, headers(text));
    }

    /**
     * 下单接口的返回：retCode = 0 才算交易所收下了这笔单，否则抛异常（调用方记为发送失败，不计入持仓）。
     */
    public void ensureAccepted(String responseBody) {
        JsonNode root;
        try {
            root = json.readTree(responseBody == null ? "" : responseBody);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new UnknownOrderStateException("下单返回无法解析", e);
        }
        if (root == null || !root.has("retCode")) throw new UnknownOrderStateException("下单返回没有 retCode", null);
        if (root.path("retCode").asInt(-1) != 0) {
            throw new IllegalStateException("Bybit 拒绝下单 retCode=" + root.path("retCode").asText() + " " + root.path("retMsg").asText());
        }
    }

    /** 交易所是否收到了单说不清（返回无法解析）：按"已发出、结果未确认"处理，不能当成没下。 */
    public static class UnknownOrderStateException extends RuntimeException {
        public UnknownOrderStateException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** 一笔单的最终成交（数量、成交额、各币种手续费）。 */
    public record OrderFill(String status, BigDecimal qty, BigDecimal usdt, Map<String, BigDecimal> fees) {
    }

    /**
     * 按 orderLinkId 查订单的最终成交（只读）。
     *
     * @return 交易所查不到这笔单时返回 null；订单还没到最终状态时 status 不在 {@link #FINAL_STATUS} 里
     */
    public OrderFill orderFill(String signalId) {
        JsonNode r = signedGet(ORDER_HISTORY, "category=spot&orderLinkId=" + orderLinkId(signalId));
        JsonNode list = r.path("list");
        if (!list.isArray() || list.isEmpty()) return null;
        JsonNode o = list.get(0);
        Map<String, BigDecimal> fees = new LinkedHashMap<>();
        JsonNode detail = o.path("cumFeeDetail");
        if (detail.isObject()) {
            detail.fields().forEachRemaining(e -> {
                BigDecimal v = new BigDecimal(e.getValue().asText("0"));
                if (v.signum() != 0) fees.put(e.getKey(), v);
            });
        }
        return new OrderFill(o.path("orderStatus").asText(""), new BigDecimal(o.path("cumExecQty").asText("0")),
                new BigDecimal(o.path("cumExecValue").asText("0")), fees);
    }

    /** Bybit orderLinkId 最长 36 个字符，只保留字母数字和 - _。 */
    static String orderLinkId(String signalId) {
        String s = signalId.replaceAll("[^A-Za-z0-9_-]", "-");
        return s.length() <= 36 ? s : s.substring(s.length() - 36);
    }

    Map<String, String> headers(String payload) {
        long ts = clockMs.getAsLong();
        Map<String, String> h = new LinkedHashMap<>();
        h.put("X-BAPI-API-KEY", props.apiKey());
        h.put("X-BAPI-TIMESTAMP", String.valueOf(ts));
        h.put("X-BAPI-RECV-WINDOW", String.valueOf(props.recvWindowMs()));
        h.put("X-BAPI-SIGN", BybitSigner.sign(props.apiSecret(), ts, props.apiKey(), props.recvWindowMs(), payload));
        return h;
    }

    private JsonNode signedGet(String path, String query) {
        Map<String, String> h = headers(query);
        String body = http.get().uri(query.isEmpty() ? path : path + "?" + query)
                .headers(x -> h.forEach(x::set)).retrieve().body(String.class);
        try {
            JsonNode root = json.readTree(body);
            if (root.path("retCode").asInt(-1) != 0) {
                throw new IllegalStateException("Bybit 返回 retCode=" + root.path("retCode").asText() + " " + root.path("retMsg").asText());
            }
            return root.path("result");
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Bybit 返回无法解析", e);
        }
    }
}
