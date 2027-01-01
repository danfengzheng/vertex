package com.vertex.service.quote.source.rest;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.converter.BinanceKLineConverter;
import com.vertex.service.quote.store.KLineStore;
import okhttp3.*;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BinanceFuturesHistoryClientTest {

    private static final long M5 = KLineInterval.M5.getMillis();
    private final KLineStore store = mock(KLineStore.class);
    private final List<HttpUrl> requests = new ArrayList<>();
    private final List<Long> sleeps = new ArrayList<>();
    private String usedWeight = "2";
    private int status = 200;

    @Test
    void fetchesOnlyMissingBarsAndStoresThemApartFromSpot() throws IOException {
        when(store.query(eq("binance-um"), any(), any(), any(), any(), anyInt(), eq(true)))
                .thenReturn(List.of(KLine.builder().openTime(0L).close(new BigDecimal("9")).build()));
        Map<Long, BigDecimal> closes = client(url -> klines(url)).closes("ETHUSDT", KLineInterval.M5, List.of(0L, M5, 2 * M5));
        assertEquals(1, requests.size());
        assertEquals(String.valueOf(M5), requests.get(0).queryParameter("startTime"));
        assertEquals(new BigDecimal("9"), closes.get(0L));
        assertEquals(3, closes.size());
        verify(store).saveBatch(argThat(l -> l.size() == 2 && l.stream().allMatch(k -> "binance-um".equals(k.getExchange()))));
    }

    @Test
    void pagesThroughLongRanges() throws IOException {
        List<Long> times = new ArrayList<>();
        for (int i = 0; i < 3200; i++) times.add(i * M5);
        assertEquals(3200, client(url -> klines(url)).closes("ETHUSDT", KLineInterval.M5, times).size());
        assertEquals(7, requests.size());
        assertTrue(sleeps.isEmpty());
    }

    @Test
    void waitsWhenSharedRateLimitIsBusy() throws IOException {
        usedWeight = "900";
        client(url -> klines(url)).closes("ETHUSDT", KLineInterval.M5, List.of(0L));
        assertEquals(1, sleeps.size());
        assertTrue(sleeps.get(0) > 0 && sleeps.get(0) <= 60_500);
    }

    @Test
    void barsMissingOnExchangeAreNotRequestedForever() throws IOException {
        assertTrue(client(url -> "[]").closes("ETHUSDT", KLineInterval.M5, List.of(0L, M5)).isEmpty());
        assertEquals(1, requests.size());
        verify(store, never()).saveBatch(any());
    }

    @Test
    void httpErrorIsReported() {
        status = 451;
        assertThrows(IOException.class, () -> client(url -> "{}").closes("ETHUSDT", KLineInterval.M5, List.of(0L)));
    }

    @Test
    void fundingTimeIsRoundedToMinute() throws IOException {
        TreeMap<Long, BigDecimal> r = client(url -> "[{\"fundingTime\":28800003,\"fundingRate\":\"0.0001\"}]")
                .fundingRates("ETH-USDT", 0, 30_000_000);
        assertEquals(Map.of(28_800_000L, new BigDecimal("0.0001")), r);
        assertEquals("ETHUSDT", requests.get(0).queryParameter("symbol"));
    }

    @Test
    void barsKeepHighAndLow() throws IOException {
        KLine bar = client(url -> klines(url)).bars("ETHUSDT", KLineInterval.M5, List.of(0L)).get(0L);
        assertNotNull(bar.getHigh());
        assertNotNull(bar.getLow());
    }

    @Test
    void tickSizeComesFromTheSymbolsPriceFilter() throws IOException {
        String info = "{\"symbols\":[{\"symbol\":\"BTCUSDT\",\"filters\":[{\"filterType\":\"PRICE_FILTER\",\"tickSize\":\"0.10\"}]},"
                + "{\"symbol\":\"ETHUSDT\",\"filters\":[{\"filterType\":\"LOT_SIZE\"},"
                + "{\"filterType\":\"PRICE_FILTER\",\"tickSize\":\"0.01\"}]}]}";
        assertEquals(new BigDecimal("0.01"), client(url -> info).tickSize("ETH-USDT"));
        assertThrows(IOException.class, () -> client(url -> info).tickSize("SOLUSDT"));
        assertThrows(IOException.class, () -> client(url -> "{}").tickSize("ETHUSDT"));
    }

    private static String klines(HttpUrl url) {
        StringJoiner j = new StringJoiner(",", "[", "]");
        long end = Long.parseLong(url.queryParameter("endTime"));
        for (long t = Long.parseLong(url.queryParameter("startTime")); t <= end; t += M5) {
            j.add("[" + t + ",\"1\",\"1\",\"1\",\"10\",\"1\"," + (t + M5 - 1) + ",\"1\",1]");
        }
        return j.toString();
    }

    private BinanceFuturesHistoryClient client(java.util.function.Function<HttpUrl, String> body) {
        OkHttpClient http = new OkHttpClient.Builder().addInterceptor(chain -> {
            requests.add(chain.request().url());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("")
                    .header("X-MBX-USED-WEIGHT-1M", usedWeight)
                    .body(ResponseBody.create(body.apply(chain.request().url()), MediaType.get("application/json"))).build();
        }).build();
        return new BinanceFuturesHistoryClient(http, new BinanceKLineConverter(), store, "http://localhost") {
            @Override
            void sleep(long millis) {
                sleeps.add(millis);
            }
        };
    }
}
