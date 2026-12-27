package com.vertex.service.order.client;

import com.vertex.model.entity.trading.MarketType;
import com.vertex.model.entity.trading.PositionMode;
import com.vertex.service.order.cache.ExchangeSymbolCache;
import com.vertex.service.order.config.TradingProperties;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 用 OkHttp 拦截器做一个假币安（不发真实网络请求），走真实的 {@link BinanceFuturesClient}，
 * 核对：双向持仓下加仓/减仓/平仓的 side、positionSide、数量、是否带 reduceOnly；持仓模式查询失败不缓存；
 * -4061 后清缓存重查。
 */
class BinanceFuturesClientHedgeModeTest {

    private final List<String> bodies = new ArrayList<>();
    private final List<String> paths = new ArrayList<>();
    private final AtomicBoolean dualSidePosition = new AtomicBoolean(true);
    private final AtomicInteger positionModeQueryFailures = new AtomicInteger(0);
    private final AtomicBoolean failPositionModeQuery = new AtomicBoolean(false);
    private final AtomicBoolean return4061 = new AtomicBoolean(false);

    private BinanceFuturesClient client;

    @BeforeEach
    void setUp() {
        Interceptor fake = chain -> {
            Request req = chain.request();
            paths.add(req.url().encodedPath());
            String method = req.method();
            String body = "";
            if (req.body() != null) {
                okio.Buffer buf = new okio.Buffer();
                req.body().writeTo(buf);
                body = buf.readUtf8();
            }
            bodies.add(body);

            String path = req.url().encodedPath();
            if (path.endsWith("/positionSide/dual")) {
                if (failPositionModeQuery.get()) {
                    positionModeQueryFailures.incrementAndGet();
                    return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                            .code(503).message("unavailable")
                            .body(ResponseBody.create("{}", MediaType.parse("application/json"))).build();
                }
                String json = "{\"dualSidePosition\":" + dualSidePosition.get() + "}";
                return jsonResponse(req, json);
            }
            if (path.endsWith("/order") && method.equals("POST")) {
                if (return4061.get()) {
                    return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                            .code(400).message("bad request")
                            .body(ResponseBody.create("{\"code\":-4061,\"msg\":\"Order's position side does not match user's setting.\"}",
                                    MediaType.parse("application/json"))).build();
                }
                return jsonResponse(req, "{\"orderId\":12345,\"status\":\"FILLED\",\"executedQty\":\"1.5\","
                        + "\"avgPrice\":\"3000\",\"cumQuote\":\"4500\"}");
            }
            return jsonResponse(req, "{}");
        };
        OkHttpClient http = new OkHttpClient.Builder().addInterceptor(fake).build();
        ExchangeSymbolCache symbolCache = mock(ExchangeSymbolCache.class);
        when(symbolCache.getExchangeSymbol(any(), any(), any())).thenReturn(null);
        client = new BinanceFuturesClient(http, new TradingProperties(), symbolCache);
    }

    private static Response jsonResponse(Request req, String json) {
        return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .body(ResponseBody.create(json, MediaType.parse("application/json"))).build();
    }

    private static String field(String body, String name) {
        for (String pair : body.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && kv[0].equals(name)) return kv[1];
        }
        return null;
    }

    @Test
    void hedgeOpenOrderSendsPositionSideAndNoReduceOnly() {
        client.placeOrder("k", "s", "ETHUSDT", "BUY", "MARKET", new BigDecimal("1.5"),
                null, false, MarketType.USDM, "vxt1");
        String body = bodies.get(bodies.size() - 1);
        assertEquals("BUY", field(body, "side"));
        assertEquals("LONG", field(body, "positionSide"));
        assertNull(field(body, "reduceOnly"), "对冲模式开仓不应带 reduceOnly");
        assertEquals("MARKET", field(body, "type"));
    }

    @Test
    void hedgeCloseOrderMapsPositionSideAndOmitsReduceOnly() {
        client.placeOrder("k", "s", "ETHUSDT", "SELL", "MARKET", new BigDecimal("1.5"),
                null, true, MarketType.USDM, "vxc1");
        String body = bodies.get(bodies.size() - 1);
        assertEquals("SELL", field(body, "side"));
        assertEquals("LONG", field(body, "positionSide"), "平多单在双向模式下 positionSide=LONG");
        assertNull(field(body, "reduceOnly"));
    }

    @Test
    void queryPositionModeReturnsThreeStatesAndCachesOnlyOnSuccess() {
        assertEquals(PositionMode.HEDGE, client.queryPositionMode("k", "s", MarketType.USDM));

        failPositionModeQuery.set(true);
        int before = positionModeQueryFailures.get();
        assertEquals(PositionMode.UNKNOWN, client.queryPositionMode("k", "s", MarketType.USDM));
        assertEquals(before + 1, positionModeQueryFailures.get(), "查询失败不应命中缓存，每次都应真的发起查询");
    }

    @Test
    void positionModeMismatchClearsCacheAndReQueries() {
        // 首次下单：正常 FILLED（缓存为双向）
        client.placeOrder("k", "s", "ETHUSDT", "BUY", "MARKET", new BigDecimal("1.5"),
                null, false, MarketType.USDM, "vxt1");
        int queriesBefore = (int) paths.stream().filter(p -> p.endsWith("/positionSide/dual")).count();

        // 之后交易所回报 -4061：应清缓存，下一次下单重新查询持仓模式
        return4061.set(true);
        try {
            client.placeOrder("k", "s", "ETHUSDT", "BUY", "MARKET", new BigDecimal("1.5"),
                    null, false, MarketType.USDM, "vxt2");
            fail("应抛出 -4061 异常");
        } catch (RuntimeException expected) {
            assertTrue(String.valueOf(expected.getMessage()).contains("-4061"));
        }
        return4061.set(false);
        client.placeOrder("k", "s", "ETHUSDT", "BUY", "MARKET", new BigDecimal("1.5"),
                null, false, MarketType.USDM, "vxt3");
        long queriesAfter = paths.stream().filter(p -> p.endsWith("/positionSide/dual")).count();
        assertTrue(queriesAfter > queriesBefore, "-4061 后应清缓存并重新查询持仓模式");
    }

    @Test
    void alignQuantityFloorsToStepSize() throws IOException {
        // 无 ExchangeSymbolCache 时回退到 8 位小数向下截断
        BigDecimal q = client.alignQuantity("ETHUSDT", new BigDecimal("1.23456789123"), MarketType.USDM);
        assertEquals(0, new BigDecimal("1.23456789").compareTo(q));
    }
}
