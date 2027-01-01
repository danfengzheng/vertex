package com.vertex.service.quote.source.rest;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.converter.BinanceKLineConverter;
import com.vertex.service.quote.store.KLineStore;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 币安 U 本位合约历史数据（公开接口，无需密钥），供回测按合约价格成交和计算资金费。
 * <p>
 * K 线存入 {@link KLineStore}，交易所标识用 {@link #STORE_EXCHANGE} 与现货区分，
 * 不会被实时行情、信号或现货补数读到；重复回测只补缺口。
 * </p>
 */
@Slf4j
@Component
public class BinanceFuturesHistoryClient {

    public static final String STORE_EXCHANGE = "binance-um";

    /** 每页不超过 499 根时权重为 2，单位数据的权重低于 1500 根（权重 10） */
    private static final int KLINE_PAGE = 499;
    private static final int FUNDING_PAGE = 1000;
    /** 币安按 IP 限制每分钟 2400 权重，与实盘下单共用；已用超过此值就等到下一分钟 */
    private static final int MAX_USED_WEIGHT = 800;

    private final OkHttpClient httpClient;
    private final BinanceKLineConverter converter;
    private final KLineStore klineStore;
    private final String apiUrl;

    public BinanceFuturesHistoryClient(OkHttpClient httpClient, BinanceKLineConverter converter, KLineStore klineStore,
            @Value("${vertex.quote.exchange.binance.futures-history-url:https://fapi.binance.com}") String apiUrl) {
        this.httpClient = httpClient;
        this.converter = converter;
        this.klineStore = klineStore;
        this.apiUrl = apiUrl;
    }

    /**
     * 合约收盘价：openTime → close，仅含已收盘 K 线。串行执行，避免多个回测同时下载。
     *
     * @param openTimes 需要的 K 线开盘时间，升序
     * @throws IOException 接口不可用；已取到的部分已入库，下次可续传
     */
    public synchronized Map<Long, BigDecimal> closes(String symbol, KLineInterval interval, List<Long> openTimes) throws IOException {
        Map<Long, BigDecimal> result = new HashMap<>();
        bars(symbol, interval, openTimes).forEach((time, k) -> result.put(time, k.getClose()));
        return result;
    }

    /** 合约 K 线（含最高、最低价）：openTime → K 线，规则同 {@link #closes} */
    public synchronized Map<Long, KLine> bars(String symbol, KLineInterval interval, List<Long> openTimes) throws IOException {
        Map<Long, KLine> result = new HashMap<>();
        if (openTimes.isEmpty()) return result;
        long last = openTimes.get(openTimes.size() - 1);
        for (KLine k : klineStore.query(STORE_EXCHANGE, symbol, interval, openTimes.get(0), last, Integer.MAX_VALUE, true)) {
            result.put(k.getOpenTime(), k);
        }
        int i = 0;
        while (i < openTimes.size()) {
            long from = openTimes.get(i);
            if (result.containsKey(from)) {
                i++;
                continue;
            }
            // 从缺口起取一页，之后跳过这一页覆盖的范围，交易所没有的 K 线不会反复请求
            long pageEnd = Math.min(last, from + (KLINE_PAGE - 1) * interval.getMillis());
            String body = get("/fapi/v1/klines?symbol=" + plain(symbol) + "&interval=" + interval.getCode()
                    + "&startTime=" + from + "&endTime=" + pageEnd + "&limit=" + KLINE_PAGE);
            List<KLine> closed = converter.convertBatch(symbol, interval, body).stream()
                    .filter(k -> Boolean.TRUE.equals(k.getClosed())).toList();
            closed.forEach(k -> {
                k.setExchange(STORE_EXCHANGE);
                result.put(k.getOpenTime(), k);
            });
            if (!closed.isEmpty()) klineStore.saveBatch(closed);
            while (i < openTimes.size() && openTimes.get(i) <= pageEnd) i++;
        }
        return result;
    }

    /**
     * 合约当前的价格步长。
     *
     * @throws IOException 接口不可用或返回里没有该交易对的步长
     */
    public synchronized BigDecimal tickSize(String symbol) throws IOException {
        String wanted = plain(symbol);
        JSONArray symbols = JSON.parseObject(get("/fapi/v1/exchangeInfo")).getJSONArray("symbols");
        for (int i = 0; symbols != null && i < symbols.size(); i++) {
            JSONObject info = symbols.getJSONObject(i);
            if (!wanted.equals(info.getString("symbol"))) continue;
            JSONArray filters = info.getJSONArray("filters");
            for (int j = 0; filters != null && j < filters.size(); j++) {
                JSONObject filter = filters.getJSONObject(j);
                if (!"PRICE_FILTER".equals(filter.getString("filterType"))) continue;
                BigDecimal tick = filter.getBigDecimal("tickSize");
                if (tick != null && tick.signum() > 0) return tick;
            }
        }
        throw new IOException("no tickSize for " + wanted);
    }

    /** 资金费率：结算时间（取整到分钟）→ 费率，正数表示多头付给空头 */
    public synchronized TreeMap<Long, BigDecimal> fundingRates(String symbol, long startTime, long endTime) throws IOException {
        TreeMap<Long, BigDecimal> result = new TreeMap<>();
        long from = startTime;
        while (from <= endTime) {
            JSONArray page = JSON.parseArray(get("/fapi/v1/fundingRate?symbol=" + plain(symbol)
                    + "&startTime=" + from + "&endTime=" + endTime + "&limit=" + FUNDING_PAGE));
            for (int i = 0; i < page.size(); i++) {
                JSONObject o = page.getJSONObject(i);
                long time = o.getLongValue("fundingTime");
                result.put(time / 60_000 * 60_000, new BigDecimal(o.getString("fundingRate")));
                from = time + 1;
            }
            if (page.size() < FUNDING_PAGE) break;
        }
        return result;
    }

    private static String plain(String symbol) {
        return symbol.replace("-", "").toUpperCase();
    }

    private String get(String path) throws IOException {
        Request request = new Request.Builder().url(apiUrl + path).get().build();
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new IOException("HTTP " + response.code() + " " + path);
            }
            String body = response.body().string();
            pauseIfBusy(response.header("X-MBX-USED-WEIGHT-1M"));
            return body;
        }
    }

    private void pauseIfBusy(String usedWeight) throws IOException {
        if (usedWeight == null || Integer.parseInt(usedWeight) < MAX_USED_WEIGHT) return;
        long waitMs = 60_000 - System.currentTimeMillis() % 60_000 + 500;
        log.info("[Futures history] used weight {}, waiting {}ms to leave room for live trading", usedWeight, waitMs);
        try {
            sleep(waitMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for rate limit", e);
        }
    }

    void sleep(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }
}
