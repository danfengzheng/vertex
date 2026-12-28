package com.vertex.service.quote.source.rest;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.converter.KLineConverter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.util.Collections;
import java.util.List;

/**
 * 币安 REST K线客户端
 * <p>
 * 调用币安 REST API 获取历史 K线数据：
 * GET /api/v3/klines?symbol=BTCUSDT&interval=1m&startTime=xxx&endTime=xxx&limit=500
 */
@Slf4j
@RequiredArgsConstructor
public class BinanceRestClient implements KLineRestClient {

    private static final String DEFAULT_API_URL = "https://api.binance.com";

    private final OkHttpClient httpClient;
    private final KLineConverter klineConverter;
    private final String apiUrl;

    public BinanceRestClient(OkHttpClient httpClient, KLineConverter klineConverter) {
        this(httpClient, klineConverter, DEFAULT_API_URL);
    }

    @Override
    public String exchangeCode() {
        return "binance";
    }

    @Override
    public List<KLine> fetchKLines(String symbol, KLineInterval interval,
                                   Long startTime, Long endTime, int limit) {
        try {
            return fetchKLinesOrThrow(symbol, interval, startTime, endTime, limit);
        } catch (Exception e) {
            log.error("[Binance REST] Failed to fetch KLines for {}:{}: {}",
                    symbol, interval.getCode(), e.getMessage());
            return Collections.emptyList();
        }
    }

    @Override
    public List<KLine> fetchKLinesOrThrow(String symbol, KLineInterval interval,
                                          Long startTime, Long endTime, int limit) {
        String url = buildUrl(symbol, interval, startTime, endTime, limit);
        Request request = new Request.Builder().url(url).get().build();
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                // 429 限频 / 418 封禁：按 Retry-After（秒）暂停
                long retryAfterMs = response.code() == 429 || response.code() == 418
                        ? parseRetryAfterMs(response.header("Retry-After")) : 0;
                throw new KLineFetchException("HTTP " + response.code() + " " + url, retryAfterMs);
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new KLineFetchException("empty response " + url, 0);
            }
            // 统一交易对格式
            return klineConverter.convertBatch(symbol, interval, body.string());
        } catch (KLineFetchException e) {
            throw e;
        } catch (Exception e) {
            throw new KLineFetchException(e.getClass().getSimpleName() + ": " + e.getMessage(), 0, e);
        }
    }

    private static long parseRetryAfterMs(String header) {
        try {
            return Math.max(1, Long.parseLong(header.trim())) * 1000;
        } catch (Exception e) {
            return 60_000L;
        }
    }

    /**
     * 构建币安 REST URL
     */
    private String buildUrl(String symbol, KLineInterval interval,
                            Long startTime, Long endTime, int limit) {
        // BTC-USDT → BTCUSDT
        String binanceSymbol = symbol.replace("-", "").toUpperCase();

        StringBuilder sb = new StringBuilder(apiUrl)
                .append("/api/v3/klines?symbol=").append(binanceSymbol)
                .append("&interval=").append(interval.getCode())
                .append("&limit=").append(Math.min(limit, 1000));

        if (startTime != null) {
            sb.append("&startTime=").append(startTime);
        }
        if (endTime != null) {
            sb.append("&endTime=").append(endTime);
        }
        return sb.toString();
    }
}
