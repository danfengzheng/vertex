package com.vertex.service.order.client;

import com.vertex.model.entity.trading.MarketType;
import com.vertex.service.order.config.TradingProperties;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class BinanceFuturesClientTimeoutTest {

    /** 币安只接受连接、不响应时，手续费查询必须很快放弃，不能占住止损线程 */
    @Test
    void feeLookupGivesUpQuicklyWhenExchangeHangs() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            OkHttpClient toSilentServer = new OkHttpClient.Builder()
                    .readTimeout(Duration.ofSeconds(30))
                    .addInterceptor(chain -> chain.proceed(chain.request().newBuilder()
                            .url(chain.request().url().newBuilder().scheme("http")
                                    .host(silent.getInetAddress().getHostAddress())
                                    .port(silent.getLocalPort()).build())
                            .build()))
                    .build();
            BinanceFuturesClient client = new BinanceFuturesClient(toSilentServer, new TradingProperties(), null);
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                assertThrows(RuntimeException.class,
                        () -> client.getUserTrades("k", "s", "ETHUSDT", "1", MarketType.USDM));
            });
        }
    }
}
