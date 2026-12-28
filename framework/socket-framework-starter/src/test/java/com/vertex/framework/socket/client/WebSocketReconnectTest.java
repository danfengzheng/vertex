package com.vertex.framework.socket.client;

import com.vertex.framework.socket.core.SocketSession;
import com.vertex.framework.socket.exchange.ExchangeConfig;
import com.vertex.framework.socket.exchange.ExchangeType;
import com.vertex.framework.socket.exchange.ExchangeWebSocketClient;
import com.vertex.framework.socket.heartbeat.HeartbeatStrategy;
import com.vertex.framework.socket.reconnect.ReconnectPolicy;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** 本机 Netty 假服务器上的重连行为 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class WebSocketReconnectTest {

    /** 退避：200ms 起翻倍，最长 1.6s */
    private static final long BASE_MS = 200;

    private static final class Backoff implements ReconnectPolicy {
        @Override
        public long nextDelay(int attempt) {
            return Math.min(BASE_MS << Math.min(attempt - 1, 10), 1600);
        }

        @Override
        public boolean shouldRetry(int attempt) {
            return true;
        }

        @Override
        public void reset() {
        }
    }

    private enum Mode { OK, RESET, SILENT, CLOSE_AFTER_HANDSHAKE }

    /** 假服务器：按队列决定每条新连接的行为，队列空了就正常握手 */
    private static final class Server implements AutoCloseable {
        final EventLoopGroup group = new NioEventLoopGroup(2);
        final List<Long> accepted = new CopyOnWriteArrayList<>();
        final List<Mode> script = new CopyOnWriteArrayList<>();
        final ChannelGroup open = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
        int port;
        private Channel listener;

        Server() throws Exception {
            start(0);
        }

        void start(int onPort) throws Exception {
            listener = new ServerBootstrap().group(group)
                    .channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            accepted.add(System.nanoTime());
                            open.add(ch);
                            Mode mode = script.isEmpty() ? Mode.OK : script.remove(0);
                            if (mode == Mode.SILENT) {
                                ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
                                return;
                            }
                            if (mode == Mode.RESET) {
                                ch.pipeline().addLast(new SimpleChannelInboundHandler<Object>() {
                                    @Override
                                    protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
                                        ((SocketChannel) ctx.channel()).config().setSoLinger(0);
                                        ctx.close();
                                    }
                                });
                                return;
                            }
                            ch.pipeline().addLast(new HttpServerCodec(), new HttpObjectAggregator(65536),
                                    new WebSocketServerProtocolHandler("/ws"),
                                    new ChannelInboundHandlerAdapter() {
                                        @Override
                                        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                                            if (mode == Mode.CLOSE_AFTER_HANDSHAKE && evt
                                                    instanceof WebSocketServerProtocolHandler.HandshakeComplete) {
                                                ctx.close();
                                            }
                                        }
                                    });
                        }
                    })
                    .bind("127.0.0.1", onPort).sync().channel();
            port = ((InetSocketAddress) listener.localAddress()).getPort();
        }

        void stopListening() throws Exception {
            listener.close().sync();
        }

        void dropAll() throws Exception {
            open.close().sync();
        }

        @Override
        public void close() {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    private static final class Events implements WebSocketClientHandler.WebSocketMessageListener {
        final AtomicInteger connected = new AtomicInteger();
        final AtomicInteger disconnected = new AtomicInteger();

        @Override
        public void onMessage(SocketSession session, String message) {
        }

        @Override
        public void onConnected(SocketSession session) {
            connected.incrementAndGet();
        }

        @Override
        public void onDisconnected(SocketSession session) {
            disconnected.incrementAndGet();
        }
    }

    private Server server;
    private final Events events = new Events();
    private WebSocketClient client;

    private WebSocketClient client() throws Exception {
        server = server == null ? new Server() : server;
        client = new WebSocketClient(WebSocketClientConfig.builder()
                .uri(URI.create("ws://127.0.0.1:" + server.port + "/ws"))
                .reconnectPolicy(new Backoff())
                .connectTimeoutMs(3000)
                .build(), events);
        return client;
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.disconnect();
        }
        if (server != null) {
            server.close();
        }
    }

    private static void await(BooleanSupplier condition, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < end) {
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "condition not met within " + ms + " ms");
    }

    /** 恢复后 3 秒内连接数不再增长，且恰有一条连接 */
    private void assertStable() throws InterruptedException {
        await(() -> client.isConnected() && server.open.size() == 1, 5_000);
        int total = server.accepted.size();
        Thread.sleep(3_000);
        assertEquals(total, server.accepted.size(), "连接数还在增长");
        assertEquals(1, server.open.size());
        assertTrue(client.isConnected());
    }

    private List<Long> gapsMs(int from) {
        List<Long> gaps = new ArrayList<>();
        for (int i = from + 1; i < server.accepted.size(); i++) {
            gaps.add((server.accepted.get(i) - server.accepted.get(i - 1)) / 1_000_000);
        }
        return gaps;
    }

    @Test
    void handshakeResetSeveralTimesThenRecovers() throws Exception {
        client().connect();
        for (int i = 0; i < 3; i++) {
            server.script.add(Mode.RESET);
        }
        server.dropAll();

        await(() -> events.connected.get() == 2, 15_000);
        assertStable();
        // 首次 1 次 + 3 次被重置 + 1 次成功
        assertEquals(5, server.accepted.size());
        List<Long> gaps = gapsMs(1);
        for (int i = 0; i < gaps.size(); i++) {
            long expected = BASE_MS << (i + 1);
            assertTrue(gaps.get(i) >= expected - 30, "没有退避: " + gaps);
        }
        assertEquals(2, events.connected.get());
    }

    @Test
    void initialHandshakeFailureKeepsRetrying() throws Exception {
        WebSocketClient c = client();
        server.script.add(Mode.RESET);
        server.script.add(Mode.RESET);
        assertThrows(Exception.class, c::connect);

        await(() -> events.connected.get() == 1, 10_000);
        assertStable();
        assertEquals(3, server.accepted.size());
    }

    @Test
    void connectionRefusedThenRecovers() throws Exception {
        client().connect();
        server.stopListening();
        server.dropAll();
        Thread.sleep(2_000);
        assertFalse(client.isConnected());
        server.start(server.port);

        await(() -> events.connected.get() == 2, 10_000);
        assertStable();
        assertEquals(2, server.accepted.size());
    }

    @Test
    void silentHandshakeTimesOutAndRetries() throws Exception {
        client().connect();
        server.script.add(Mode.SILENT);
        server.dropAll();

        await(() -> events.connected.get() == 2, 15_000);
        assertStable();
        assertEquals(3, server.accepted.size());
    }

    @Test
    void closeDuringHandshakeFailsWithoutWaitingForTheTimeout() throws Exception {
        client().connect();
        server.script.add(Mode.RESET);
        long start = System.currentTimeMillis();
        server.dropAll();

        await(() -> events.connected.get() == 2, 2_500);
        assertTrue(System.currentTimeMillis() - start < 2_500);
    }

    @Test
    void normalDropReconnectsOnce() throws Exception {
        client().connect();
        server.dropAll();

        await(() -> events.connected.get() == 2, 5_000);
        assertStable();
        assertEquals(2, server.accepted.size());
        assertEquals(1, events.disconnected.get());
    }

    @Test
    void forceReconnectLeavesExactlyOneConnection() throws Exception {
        client().connect();
        client.reconnect();

        await(() -> events.connected.get() == 2, 5_000);
        assertStable();
        assertEquals(2, server.accepted.size());
    }

    @Test
    void failedForceReconnectKeepsRetrying() throws Exception {
        client().connect();
        server.script.add(Mode.RESET);
        server.script.add(Mode.RESET);
        assertThrows(Exception.class, client::reconnect);

        await(() -> events.connected.get() == 2, 10_000);
        assertStable();
        assertEquals(4, server.accepted.size());
    }

    @Test
    void closedRightAfterHandshakeReconnects() throws Exception {
        client().connect();
        server.script.add(Mode.CLOSE_AFTER_HANDSHAKE);
        server.script.add(Mode.CLOSE_AFTER_HANDSHAKE);
        server.dropAll();

        await(() -> server.accepted.size() == 4 && client.isConnected(), 10_000);
        assertStable();
        assertEquals(4, server.accepted.size());
    }

    @Test
    void noReconnectAfterDisconnectAndConnectWorksAgain() throws Exception {
        client().connect();
        client.disconnect();
        Thread.sleep(1_500);
        assertEquals(1, server.accepted.size());

        client.connect();
        server.dropAll();
        await(() -> events.connected.get() == 3, 5_000);
        assertStable();
    }

    @Test
    void disconnectWhileRetryingStopsRetrying() throws Exception {
        client().connect();
        server.stopListening();
        server.dropAll();
        Thread.sleep(500);
        client.disconnect();
        server.start(server.port);

        Thread.sleep(3_000);
        assertEquals(1, server.accepted.size());
        assertFalse(client.isConnected());
    }

    @Test
    void stoppedExchangeClientIsNotRevivedByForceReconnect() throws Exception {
        server = new Server();
        ExchangeWebSocketClient exchange = new ExchangeWebSocketClient(ExchangeConfig.builder()
                .exchangeType(ExchangeType.BINANCE)
                .wsUrl("ws://127.0.0.1:" + server.port + "/ws")
                .build()) {
            @Override
            protected String buildSubscribeMessage(String topic, Map<String, String> params) {
                return topic;
            }

            @Override
            protected String buildUnsubscribeMessage(String topic) {
                return topic;
            }

            @Override
            protected ParsedMessage parseMessage(String rawMessage) {
                return null;
            }

            @Override
            protected HeartbeatStrategy createHeartbeatStrategy() {
                return null;
            }
        };
        exchange.connect();
        exchange.disconnect();
        exchange.forceReconnect();
        Thread.sleep(1_500);

        assertEquals(1, server.accepted.size());
        assertFalse(exchange.isConnected());
        assertEquals(-1, exchange.getMillisSinceLastMessage());
    }

    @Test
    void concurrentTriggersEndWithOneConnection() throws Exception {
        client().connect();
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Thread t = new Thread(() -> {
                try {
                    go.await();
                    client.reconnect();
                } catch (Exception ignored) {
                    // 失败会自动重试
                }
            });
            t.start();
            threads.add(t);
        }
        go.countDown();
        server.dropAll();
        for (Thread t : threads) {
            t.join(30_000);
        }

        assertStable();
        assertTrue(server.accepted.size() <= 10, "建连次数过多: " + server.accepted.size());
    }
}
