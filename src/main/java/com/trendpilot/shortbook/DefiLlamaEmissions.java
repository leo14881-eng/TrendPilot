package com.trendpilot.shortbook;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * DefiLlama 免费数据集（只读）。统一限速：相邻请求至少间隔 1 秒；429 按 Retry-After 暂停（没有则 15 分钟），
 * 暂停期间的请求直接失败（本轮记缺数据，不排队等待）。
 */
@Component
public class DefiLlamaEmissions implements UnlockSource {

    static final long MIN_GAP_MS = 1_000;
    static final long DEFAULT_PAUSE_MS = 15 * 60_000L;

    private final RestClient http;
    private final ObjectMapper json = new ObjectMapper();
    private long nextSlotMs;
    private volatile long pausedUntilMs;

    public DefiLlamaEmissions(RestClient.Builder builder,
                              @Value("${trendpilot.short-books.emissions-url:https://defillama-datasets.llama.fi}") String baseUrl) {
        this.http = builder.clone().baseUrl(baseUrl).build();
    }

    private void awaitSlot(String what) {
        long wait;
        synchronized (this) {
            long now = System.currentTimeMillis();
            if (pausedUntilMs > now) {
                throw new ShortBookDataException("DefiLlama 限流暂停中，" + (pausedUntilMs - now) / 1000 + " 秒后恢复：" + what);
            }
            long slot = Math.max(now, nextSlotMs);
            nextSlotMs = slot + MIN_GAP_MS;
            wait = slot - now;
        }
        if (wait > 0) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ShortBookDataException("请求被中断：" + what);
            }
        }
    }

    private RuntimeException failure(String what, RestClientException e) {
        if (e instanceof HttpStatusCodeException h && h.getStatusCode().value() == 429) {
            String v = h.getResponseHeaders() == null ? null : h.getResponseHeaders().getFirst("Retry-After");
            long ms = DEFAULT_PAUSE_MS;
            try {
                if (v != null) ms = Math.max(1, Long.parseLong(v.trim())) * 1000L;
            } catch (NumberFormatException ignored) {
                // 用默认暂停
            }
            pausedUntilMs = System.currentTimeMillis() + ms;
            return new ShortBookDataException("DefiLlama 限流 429，暂停 " + ms / 1000 + " 秒：" + what, e);
        }
        boolean notFound = e instanceof HttpStatusCodeException nf && nf.getStatusCode().value() == 404;
        return new ShortBookDataException("DefiLlama 请求失败：" + what, e, notFound);
    }

    @Override
    public List<IndexEntry> index(LocalDate from, LocalDate to) {
        awaitSlot("emissionsIndex");
        try {
            return http.get().uri("/emissionsIndex").exchange((req, res) -> {
                HttpStatusCode code = res.getStatusCode();
                if (code.value() == 429) {
                    throw HttpStatusCodeExceptionFactory.of(res);
                }
                if (!code.is2xxSuccessful()) throw new ShortBookDataException("DefiLlama 解锁索引返回 " + code.value());
                List<IndexEntry> out = new ArrayList<>();
                try (var parser = json.getFactory().createParser(res.getBody())) {
                    while (parser.nextToken() != null) {
                        if (parser.currentToken() == JsonToken.FIELD_NAME && "data".equals(parser.currentName())) {
                            parser.nextToken();
                            while (parser.nextToken() == JsonToken.START_OBJECT) {
                                IndexEntry e = parseIndexEntry(json.readTree(parser), from, to);
                                if (e != null) out.add(e);
                            }
                            break;
                        }
                    }
                }
                return out;
            });
        } catch (RestClientException e) {
            throw failure("emissionsIndex", e);
        }
    }

    /** 解析索引的一个条目：没有 protocolSlug 的跳过；符号取 tokenPrice[0].symbol（大写）。 */
    static IndexEntry parseIndexEntry(JsonNode e, LocalDate from, LocalDate to) {
        String slug = e.path("protocolSlug").asText("");
        if (slug.isEmpty() || slug.equals("null")) return null;
        String symbol = e.path("tokenPrice").path(0).path("symbol").asText("").toUpperCase(java.util.Locale.ROOT);
        List<UnlockSource.IndexCliff> cliffs = new ArrayList<>();
        for (JsonNode ev : e.path("unlockEvents")) {
            LocalDate day = LocalDate.ofEpochDay(Math.floorDiv(ev.path("timestamp").asLong(), 86_400L));
            double tokens = ev.path("summary").path("totalTokensCliff").asDouble(0);
            if (tokens > 0 && !day.isBefore(from) && !day.isAfter(to)) cliffs.add(new UnlockSource.IndexCliff(day, tokens));
        }
        return new IndexEntry(slug, e.path("gecko_id").asText(""), symbol, e.path("circSupply").asDouble(0), cliffs);
    }

    @Override
    public JsonNode protocol(String slug) {
        if (!slug.matches("[A-Za-z0-9._-]+")) throw new ShortBookDataException("协议名不合法：" + slug);
        awaitSlot("emissions/" + slug);
        try {
            JsonNode body = http.get().uri("/emissions/{slug}", slug).retrieve().body(JsonNode.class);
            if (body == null || !body.isObject()) throw new ShortBookDataException("DefiLlama emissions/" + slug + " 内容为空");
            return body;
        } catch (RestClientException e) {
            throw failure("emissions/" + slug, e);
        }
    }

    /** exchange 回调里把 429 转成带响应头的异常，交给 failure() 统一处理 Retry-After。 */
    static final class HttpStatusCodeExceptionFactory {
        private HttpStatusCodeExceptionFactory() {
        }

        static HttpStatusCodeException of(org.springframework.http.client.ClientHttpResponse res) throws java.io.IOException {
            return org.springframework.web.client.HttpClientErrorException.create(res.getStatusCode(), "429", res.getHeaders(),
                    new byte[0], null);
        }
    }
}
