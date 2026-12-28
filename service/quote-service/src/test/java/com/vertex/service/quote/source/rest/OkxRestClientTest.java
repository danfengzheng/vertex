package com.vertex.service.quote.source.rest;

import com.sun.net.httpserver.HttpServer;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.converter.OkxKLineConverter;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class OkxRestClientTest {

    private HttpServer server;
    private OkxRestClient client;
    private volatile int status = 200;
    private volatile String body = "";

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        client = new OkxRestClient(new OkHttpClient(), new OkxKLineConverter(),
                "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void assertFails() {
        assertThrows(KLineFetchException.class,
                () -> client.fetchKLinesOrThrow("BTC-USDT", KLineInterval.M5, null, null, 10));
        assertTrue(client.fetchKLines("BTC-USDT", KLineInterval.M5, null, null, 10).isEmpty());
    }

    @Test
    void httpAndBusinessErrorsThrowOnlyFromStrictMethod() {
        status = 500;
        assertFails();
        status = 200;
        body = "{\"code\":\"51001\",\"msg\":\"Instrument ID does not exist\",\"data\":[]}";
        assertFails();
    }

    @Test
    void emptyDataIsNotAnError() {
        body = "{\"code\":\"0\",\"msg\":\"\",\"data\":[]}";
        assertTrue(client.fetchKLinesOrThrow("BTC-USDT", KLineInterval.M5, null, null, 10).isEmpty());
    }
}
