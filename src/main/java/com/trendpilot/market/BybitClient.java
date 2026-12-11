package com.trendpilot.market;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Bybit 现货公开行情（v5，只读，不涉及任何下单接口）。
 * Bybit 是独立池：只用于 Binance 没有的标的，信号用 Bybit 自己的 BTC 基准。
 * 地区限制等 403 立即失败并记为缺数据，不无限重试。
 */
@Component
@ConditionalOnProperty(prefix = "trendpilot.bybit", name = "enabled", havingValue = "true", matchIfMissing = true)
public class BybitClient implements MarketDataSource {

    static final int MAX_DEPTH = 200;
    /** 限流（10006）、系统繁忙（10016）可重试。 */
    private static final List<Integer> RETRYABLE = List.of(10006, 10016);

    private final RestClient http;
    private final PublicRest rest;
    private JsonNode tickersBody;
    private long tickersAt;
    private RuntimeException tickersError;
    private long tickersErrorAt;

    public BybitClient(BybitProperties props, RestClient.Builder builder) {
        this.http = builder.baseUrl(props.baseUrl()).build();
        this.rest = new PublicRest("Bybit", props.maxConcurrency(), 100);
    }

    @Override
    public Venue venue() {
        return Venue.BYBIT;
    }

    @Override
    public List<SymbolInfo> symbols() {
        List<SymbolInfo> out = new ArrayList<>();
        String cursor = "";
        do {
            String c = cursor;
            JsonNode result = call(() -> http.get().uri("/v5/market/instruments-info?category=spot&cursor={c}", c),
                    "instruments-info");
            for (JsonNode s : result.path("list")) {
                String tags = String.join(",", s.path("symbolType").asText(""), s.path("stTag").asText(""));
                out.add(new SymbolInfo(s.path("symbol").asText(), s.path("baseCoin").asText(),
                        s.path("quoteCoin").asText(), "Trading".equals(s.path("status").asText()), tags));
            }
            cursor = result.path("nextPageCursor").asText("");
        } while (!cursor.isEmpty());
        return out;
    }

    @Override
    public List<Ticker24h> tickers24h() {
        JsonNode result = spotTickers();
        List<Ticker24h> out = new ArrayList<>();
        for (JsonNode t : result.path("list")) {
            out.add(new Ticker24h(t.path("symbol").asText(), t.path("lastPrice").asDouble(),
                    t.path("price24hPcnt").asDouble() * 100, t.path("turnover24h").asDouble()));
        }
        return out;
    }

    /** 全市场最优买卖价（与 24h 行情同一个接口，一次请求）。 */
    @Override
    public List<BookTicker> bookTickers() {
        JsonNode result = spotTickers();
        List<BookTicker> out = new ArrayList<>();
        for (JsonNode t : result.path("list")) {
            out.add(new BookTicker(t.path("symbol").asText(), t.path("bid1Price").asDouble(), t.path("ask1Price").asDouble()));
        }
        return out;
    }

    /**
     * 24h 行情和最优买卖价来自同一个接口：20 秒内复用同一次响应，只请求一次。
     * 失败（已含重试）也记住 60 秒：同一轮里第二个调用方直接拿到同一个错误，不再重复请求。
     */
    private synchronized JsonNode spotTickers() {
        long now = System.currentTimeMillis();
        if (tickersError != null && now - tickersErrorAt < 60_000) throw tickersError;
        if (tickersBody == null || now - tickersAt > 20_000) {
            try {
                tickersBody = call(() -> http.get().uri("/v5/market/tickers?category=spot"), "tickers");
            } catch (RuntimeException e) {
                tickersError = e;
                tickersErrorAt = now;
                throw e;
            }
            tickersError = null;
            tickersAt = now;
        }
        return tickersBody;
    }

    /** Bybit K 线按时间倒序返回、没有收盘时间字段；这里转成升序并补上收盘时间。 */
    @Override
    public List<Kline> klines(String symbol, String interval, Long startTime, int limit) {
        String iv = toBybitInterval(interval);
        long ms = intervalMs(interval);
        JsonNode result = startTime == null
                ? call(() -> http.get().uri("/v5/market/kline?category=spot&symbol={s}&interval={i}&limit={l}",
                        symbol, iv, limit), "kline " + symbol)
                : call(() -> http.get().uri("/v5/market/kline?category=spot&symbol={s}&interval={i}&start={t}&limit={l}",
                        symbol, iv, startTime, limit), "kline " + symbol);
        List<Kline> out = new ArrayList<>();
        for (JsonNode k : result.path("list")) {
            long open = k.get(0).asLong();
            out.add(new Kline(open, k.get(1).asDouble(), k.get(2).asDouble(), k.get(3).asDouble(), k.get(4).asDouble(),
                    k.get(6).asDouble(), open + ms - 1));
        }
        out.sort((a, b) -> Long.compare(a.openTime(), b.openTime()));
        return Kline.validOnly(out, "Bybit " + symbol + " " + interval);
    }

    @Override
    public OrderBook depth(String symbol, int limit) {
        int l = Math.min(limit, MAX_DEPTH);
        JsonNode result = call(() -> http.get().uri("/v5/market/orderbook?category=spot&symbol={s}&limit={l}", symbol, l),
                "orderbook " + symbol);
        return new OrderBook(symbol, levels(result.path("b")), levels(result.path("a")), Instant.now());
    }

    /** Bybit USDT 永续（linear）合约信息；只读公开接口，一次请求（每页 1000 个）。 */
    public record PerpInstrument(String symbol, String baseCoin, String quoteCoin, String contractType, String status,
                                 long launchTimeMs) {
    }

    /** 一期资金费率（正数 = 多头付给空头）。 */
    public record FundingRate(long timeMs, double rate) {
    }

    /** 全部 linear 合约（永续和交割都有，由调用方筛选）。 */
    public List<PerpInstrument> linearInstruments() {
        List<PerpInstrument> out = new ArrayList<>();
        String cursor = "";
        int pages = 0;
        do {
            String c = cursor;
            JsonNode result = call(() -> http.get().uri("/v5/market/instruments-info?category=linear&limit=1000&cursor={c}", c),
                    "linear instruments-info");
            for (JsonNode s : result.path("list")) {
                out.add(new PerpInstrument(s.path("symbol").asText(), s.path("baseCoin").asText(), s.path("quoteCoin").asText(),
                        s.path("contractType").asText(), s.path("status").asText(), s.path("launchTime").asLong(0)));
            }
            cursor = result.path("nextPageCursor").asText("");
        } while (!cursor.isEmpty() && ++pages < 10);
        return out;
    }

    /** USDT 永续日线（升序，含当天未收盘那根）。 */
    public List<Kline> linearDailyKlines(String symbol, int limit) {
        int l = Math.max(1, Math.min(limit, 1000));
        JsonNode result = call(() -> http.get().uri("/v5/market/kline?category=linear&symbol={s}&interval=D&limit={l}", symbol, l),
                "linear kline " + symbol);
        long ms = intervalMs("1d");
        List<Kline> out = new ArrayList<>();
        for (JsonNode k : result.path("list")) {
            long open = k.get(0).asLong();
            out.add(new Kline(open, k.get(1).asDouble(), k.get(2).asDouble(), k.get(3).asDouble(), k.get(4).asDouble(),
                    k.get(6).asDouble(), open + ms - 1));
        }
        out.sort((a, b) -> Long.compare(a.openTime(), b.openTime()));
        return Kline.validOnly(out, "Bybit linear " + symbol + " 1d");
    }

    /** USDT 永续 24h 成交额（linear tickers，一次请求）：合约 → turnover24h（U）。 */
    public java.util.Map<String, Double> linearTurnover24h() {
        JsonNode result = call(() -> http.get().uri("/v5/market/tickers?category=linear"), "linear tickers");
        java.util.Map<String, Double> out = new java.util.HashMap<>();
        for (JsonNode t : result.path("list")) out.put(t.path("symbol").asText(), t.path("turnover24h").asDouble());
        if (out.isEmpty()) throw new MarketDataException("Bybit linear tickers 为空");
        return out;
    }

    /** USDT 永续小时线（升序），开盘时间不晚于 endMs，最多 limit 根（≤ 1000）。 */
    public List<Kline> linearHourlyKlines(String symbol, long endMs, int limit) {
        int l = Math.max(1, Math.min(limit, 1000));
        JsonNode result = call(() -> http.get().uri("/v5/market/kline?category=linear&symbol={s}&interval=60&end={e}&limit={l}",
                symbol, endMs, l), "linear kline 1h " + symbol);
        long ms = intervalMs("1h");
        List<Kline> out = new ArrayList<>();
        for (JsonNode k : result.path("list")) {
            long open = k.get(0).asLong();
            out.add(new Kline(open, k.get(1).asDouble(), k.get(2).asDouble(), k.get(3).asDouble(), k.get(4).asDouble(),
                    k.get(6).asDouble(), open + ms - 1));
        }
        out.sort((a, b) -> Long.compare(a.openTime(), b.openTime()));
        return Kline.validOnly(out, "Bybit linear " + symbol + " 1h");
    }

    /** 公开资金费历史，时间在 [startMs, endMs] 内，升序；按页（每页 200）向前翻，最多 10 页。 */
    public List<FundingRate> fundingHistory(String symbol, long startMs, long endMs) {
        List<FundingRate> out = new ArrayList<>();
        long end = endMs;
        boolean complete = false;
        for (int page = 0; page < 10 && end >= startMs; page++) {
            long e = end;
            JsonNode result = call(() -> http.get().uri(
                    "/v5/market/funding/history?category=linear&symbol={s}&startTime={a}&endTime={b}&limit=200",
                    symbol, startMs, e), "funding history " + symbol);
            JsonNode list = result.path("list");
            long min = Long.MAX_VALUE;
            for (JsonNode f : list) {
                long ts = f.path("fundingRateTimestamp").asLong();
                String rate = f.path("fundingRate").asText("");
                if (rate.isEmpty()) throw new MarketDataException("Bybit 资金费缺字段：" + symbol);
                out.add(new FundingRate(ts, Double.parseDouble(rate)));
                min = Math.min(min, ts);
            }
            if (list.size() < 200 || min == Long.MAX_VALUE) {
                complete = true;
                break;
            }
            end = min - 1;
        }
        if (!complete && end >= startMs) throw new MarketDataException("Bybit 资金费历史超过 10 页，本次不计：" + symbol);
        out.sort((a, b) -> Long.compare(a.timeMs(), b.timeMs()));
        return out.stream().distinct().toList();
    }

    private JsonNode call(Supplier<RestClient.RequestHeadersSpec<?>> request, String what) {
        return rest.get(request, what, body -> {
            int code = body.path("retCode").asInt(-1);
            if (code == 0) return body.path("result");
            String msg = "Bybit retCode " + code + " " + body.path("retMsg").asText() + "：" + what;
            if (RETRYABLE.contains(code)) throw new PublicRest.RetryableException(msg);
            throw new MarketDataException(msg);
        });
    }

    private static List<OrderBook.Level> levels(JsonNode arr) {
        List<OrderBook.Level> out = new ArrayList<>(arr.size());
        for (JsonNode l : arr) {
            out.add(new OrderBook.Level(new BigDecimal(l.get(0).asText()), new BigDecimal(l.get(1).asText())));
        }
        return out;
    }

    static String toBybitInterval(String interval) {
        return switch (interval) {
            case "5m" -> "5";
            case "15m" -> "15";
            case "1h" -> "60";
            case "1d" -> "D";
            default -> throw new IllegalArgumentException("不支持的周期 " + interval);
        };
    }

    static long intervalMs(String interval) {
        return switch (interval) {
            case "5m" -> 5 * 60_000L;
            case "15m" -> 15 * 60_000L;
            case "1h" -> 60 * 60_000L;
            case "1d" -> 24 * 60 * 60_000L;
            default -> throw new IllegalArgumentException("不支持的周期 " + interval);
        };
    }
}
