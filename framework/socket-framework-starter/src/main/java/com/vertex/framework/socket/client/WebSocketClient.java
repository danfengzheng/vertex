package com.vertex.framework.socket.client;

import com.vertex.framework.socket.codec.JsonMessageCodec;
import com.vertex.framework.socket.codec.MessageCodec;
import com.vertex.framework.socket.core.SocketConnectionState;
import com.vertex.framework.socket.core.SocketSession;
import com.vertex.framework.socket.heartbeat.DefaultHeartbeatStrategy;
import com.vertex.framework.socket.heartbeat.HeartbeatHandler;
import com.vertex.framework.socket.heartbeat.HeartbeatStrategy;
import com.vertex.framework.socket.reconnect.ExponentialBackoffPolicy;
import com.vertex.framework.socket.reconnect.ReconnectPolicy;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakerFactory;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.handler.timeout.IdleStateHandler;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * WebSocket 客户端
 * <p>
 * 核心类，管理连接生命周期（connect/disconnect/reconnect）
 * <p>
 * 自动重连的状态归 client：任一时刻最多一条待执行的重连；只有当前连接断开或建连失败才排重连，
 * 已被替换、主动关闭的连接发出的断开事件不触发。
 * <p>
 * 锁：建连和关闭持有对象锁并带超时等待 IO 线程；IO 线程回调只能拿 {@code reconnectLock}。
 */
@Slf4j
public class WebSocketClient {

    /**
     * 进程级独立调度线程（daemon），不依赖任何连接的 eventLoop（连接关闭时 eventLoop 会被 shutdown）。
     * 2 个线程：一个 client 的建连卡住时，不堵住另一个。
     */
    private static final ScheduledExecutorService RECONNECT_SCHEDULER =
            Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "ws-reconnect-scheduler");
                t.setDaemon(true);
                return t;
            });

    /** 关闭连接最多等待这么久；所有阻塞等待都有上限，重连任务不会永久卡住 */
    private static final long CLOSE_TIMEOUT_MS = 5_000L;

    private final WebSocketClientConfig config;
    private final WebSocketClientHandler.WebSocketMessageListener messageListener;
    private final ReconnectPolicy reconnectPolicy;

    private EventLoopGroup group;
    /** 当前连接。握手成功后才赋值；关闭前先置 null，旧连接的事件因此被忽略 */
    private volatile Channel channel;

    @Getter
    private volatile SocketConnectionState state = SocketConnectionState.DISCONNECTED;

    @Getter
    private volatile SocketSession session;

    /**
     * 最近一次收到消息的时间戳（epoch ms）。
     * 看门狗定时检查此值，"长时无消息"就强制重连 + 告警。
     * 每次 onMessage 更新（由 wrappedListener 触发）。
     */
    @Getter
    private volatile long lastMessageAt = 0L;

    /** 最近一次连接建立时间戳（用于看门狗计算"启动后无数据" ）*/
    @Getter
    private volatile long lastConnectedAt = 0L;

    /** 调用方已主动 disconnect：不再自动重连 */
    private volatile boolean closedByUser;

    private final Object reconnectLock = new Object();
    /** 以下三项由 reconnectLock 保护 */
    private ScheduledFuture<?> pendingReconnect;
    private long pendingSequence;
    private int attempts;

    public WebSocketClient(WebSocketClientConfig config, WebSocketClientHandler.WebSocketMessageListener messageListener) {
        this.config = config;
        this.messageListener = messageListener;
        this.reconnectPolicy = config.getReconnectPolicy() != null
                ? config.getReconnectPolicy() : new ExponentialBackoffPolicy();
    }

    /**
     * 连接到 WebSocket 服务。失败时抛出异常，开启自动重连的话同时在后台继续重试。
     */
    public synchronized void connect() throws Exception {
        closedByUser = false;
        if (isConnected()) {
            log.warn("Already connected, skip");
            return;
        }
        cancelPendingReconnect();
        closeCurrent();
        boolean opened = false;
        try {
            open();
            opened = true;
        } finally {
            if (!opened) {
                scheduleReconnect();
            }
        }
    }

    /**
     * 断开连接，之后不再自动重连
     */
    public synchronized void disconnect() {
        closedByUser = true;
        cancelPendingReconnect();
        synchronized (reconnectLock) {
            attempts = 0;
        }
        closeCurrent();
    }

    /**
     * 强制重连：即使当前连接看起来健康也断开重建。失败时抛出异常并在后台继续重试。
     */
    public synchronized void reconnect() throws Exception {
        log.info("Reconnecting to: {}", config.getUri());
        closeCurrent();
        connect();
    }

    private void scheduleReconnect() {
        synchronized (reconnectLock) {
            if (!config.isAutoReconnect() || closedByUser || pendingReconnect != null) {
                return;
            }
            int attempt = ++attempts;
            long delay = reconnectPolicy.shouldRetry(attempt) ? reconnectPolicy.nextDelay(attempt) : -1;
            if (delay < 0) {
                log.warn("Max reconnect attempts reached ({}), giving up", attempt - 1);
                return;
            }
            log.info("Scheduling reconnect attempt {} in {}ms", attempt, delay);
            long sequence = ++pendingSequence;
            pendingReconnect = RECONNECT_SCHEDULER.schedule(
                    () -> runScheduledReconnect(sequence), delay, TimeUnit.MILLISECONDS);
        }
    }

    private void cancelPendingReconnect() {
        synchronized (reconnectLock) {
            pendingSequence++;
            if (pendingReconnect != null) {
                pendingReconnect.cancel(false);
                pendingReconnect = null;
            }
        }
    }

    private void runScheduledReconnect(long sequence) {
        try {
            synchronized (this) {
                synchronized (reconnectLock) {
                    if (sequence != pendingSequence) {
                        return; // 已被取消或替换
                    }
                    pendingReconnect = null;
                }
                if (closedByUser || isConnected()) {
                    return;
                }
                log.info("Reconnecting to: {}", config.getUri());
                closeCurrent();
                open();
            }
        } catch (Throwable t) {
            log.error("Reconnect failed: {}", t.getMessage());
            scheduleReconnect();
        }
    }

    /** 建立一条新连接并等待握手完成。调用方持有对象锁且没有当前连接。 */
    private void open() throws Exception {
        state = SocketConnectionState.CONNECTING;
        NioEventLoopGroup newGroup = null;
        Channel newChannel = null;
        ChannelPromise handshake = null;
        try {
            URI uri = config.getUri();
            String scheme = uri.getScheme() == null ? "ws" : uri.getScheme();
            String host = uri.getHost();
            int port = uri.getPort();
            if (port == -1) {
                port = "wss".equalsIgnoreCase(scheme) ? 443 : 80;
            }

            boolean ssl = "wss".equalsIgnoreCase(scheme);
            final SslContext sslCtx;
            if (ssl) {
                sslCtx = SslContextBuilder.forClient()
                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                        .build();
            } else {
                sslCtx = null;
            }

            // 构建 HTTP Headers
            HttpHeaders httpHeaders = new DefaultHttpHeaders();
            if (config.getHeaders() != null) {
                config.getHeaders().forEach(httpHeaders::add);
            }

            // 构建握手器
            var handshaker = WebSocketClientHandshakerFactory.newHandshaker(
                    uri, WebSocketVersion.V13, null, true, httpHeaders, config.getMaxFrameSize());

            WebSocketClientHandler clientHandler = new WebSocketClientHandler(handshaker, trackingListener());

            // 获取策略（使用默认值 fallback）
            HeartbeatStrategy heartbeatStrategy = config.getHeartbeatStrategy() != null
                    ? config.getHeartbeatStrategy() : new DefaultHeartbeatStrategy();

            int heartbeatInterval = config.getHeartbeatIntervalSeconds();
            int finalPort = port;

            newGroup = new NioEventLoopGroup(config.getWorkerThreads());
            group = newGroup;
            Bootstrap bootstrap = new Bootstrap();
            bootstrap.group(newGroup)
                    .channel(NioSocketChannel.class)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, config.getConnectTimeoutMs())
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ChannelPipeline pipeline = ch.pipeline();

                            // SSL
                            if (sslCtx != null) {
                                pipeline.addLast(sslCtx.newHandler(ch.alloc(), host, finalPort));
                            }

                            // HTTP 编解码
                            pipeline.addLast(new HttpClientCodec());
                            pipeline.addLast(new HttpObjectAggregator(config.getMaxFrameSize()));

                            // 心跳检测
                            if (heartbeatInterval > 0) {
                                pipeline.addLast(new IdleStateHandler(
                                        heartbeatInterval * 2, heartbeatInterval, 0, TimeUnit.SECONDS));
                                pipeline.addLast(new HeartbeatHandler(heartbeatStrategy, config.getMaxMissedHeartbeats()));
                            }

                            // WebSocket 客户端 Handler
                            pipeline.addLast(clientHandler);
                        }
                    });

            ChannelFuture future = bootstrap.connect(host, finalPort);
            newChannel = future.channel();
            // 连接超时由 CONNECT_TIMEOUT_MILLIS 控制；这里多给 5 秒兜住域名解析卡住的情况
            if (!future.await(config.getConnectTimeoutMs() + 5_000L, TimeUnit.MILLISECONDS)) {
                throw new TimeoutException("WebSocket connect timeout on " + uri);
            }
            if (!future.isSuccess()) {
                throw new IllegalStateException("WebSocket connect failed: " + future.cause(), future.cause());
            }

            // Bug-fix（线上事故 2026-09-03）：握手 sync() 无超时会永久阻塞。
            // 若 TCP 连上但 server 不响应 WS handshake（网络分区、server 假死），
            // 阻塞的是 RECONNECT_SCHEDULER 的调度线程 → 后续所有重连排队死锁。
            // 改为带超时 await，超时视为握手失败 → 走 catch → rollback + 上层重试。
            long handshakeTimeoutMs = Math.max(3000, config.getConnectTimeoutMs());
            handshake = (ChannelPromise) clientHandler.handshakeFuture();
            if (!handshake.await(handshakeTimeoutMs, TimeUnit.MILLISECONDS)) {
                throw new TimeoutException(
                        "WebSocket handshake timeout after " + handshakeTimeoutMs + "ms on " + uri);
            }
            if (!handshake.isSuccess()) {
                throw new IllegalStateException("WebSocket handshake failed", handshake.cause());
            }

            Channel connected = newChannel;
            channel = connected;
            session = SocketSession.getFromChannel(connected);
            state = SocketConnectionState.CONNECTED;
            synchronized (reconnectLock) {
                attempts = 0;
            }
            reconnectPolicy.reset();
            // 握手成功后才监听断开；此时已经断开的话回调立即执行
            connected.closeFuture().addListener(f -> {
                if (connected == channel) {
                    log.warn("WebSocket connection lost: {}", uri);
                    scheduleReconnect();
                }
            });
            log.info("WebSocket client connected to: {}", uri);
        } catch (Exception e) {
            // 回滚：任何阶段失败都必须把状态清回 DISCONNECTED，释放本次申请的 group，
            // 否则 state 卡在 CONNECTING + group 泄漏 → 永久无法重连（线上事故根因）。
            log.error("WebSocket connect failed, rolling back state: {}", e.getMessage());
            // 让迟到的握手响应不能再回调 onConnected
            if (handshake != null) {
                handshake.tryFailure(e);
            }
            channel = null;
            try {
                if (newChannel != null && newChannel.isOpen()) {
                    newChannel.close();
                }
            } catch (Exception closeEx) {
                log.warn("Failed to close channel during rollback: {}", closeEx.getMessage());
            }
            try {
                if (newGroup != null) {
                    newGroup.shutdownGracefully();
                }
            } catch (Exception shutEx) {
                log.warn("Failed to shutdown group during rollback: {}", shutEx.getMessage());
            }
            group = null;
            session = null;
            state = SocketConnectionState.DISCONNECTED;
            throw e;
        }
    }

    /**
     * 包装 listener。在 IO 线程调用 onConnected() 之前先把 channel/state/session 迁移完毕，
     * 否则 onConnectionReady() → resubscribeAll() → sendMessage() → isConnected() 为 false，
     * 重连后的订阅消息会被静默丢弃。
     */
    private WebSocketClientHandler.WebSocketMessageListener trackingListener() {
        return new WebSocketClientHandler.WebSocketMessageListener() {
            @Override
            public void onConnected(SocketSession s) {
                channel = s.getChannel();
                session = s;
                state = SocketConnectionState.CONNECTED;
                lastConnectedAt = System.currentTimeMillis();
                lastMessageAt = lastConnectedAt;   // 视为已收到"就绪信号"
                messageListener.onConnected(s);
            }

            @Override
            public void onMessage(SocketSession s, String message) {
                // 看门狗依据：任何消息（含心跳 pong）到达都视为"链路健康"
                lastMessageAt = System.currentTimeMillis();
                messageListener.onMessage(s, message);
            }

            @Override
            public void onDisconnected(SocketSession s) {
                if (!replaced(s)) {
                    messageListener.onDisconnected(s);
                }
            }

            @Override
            public void onError(SocketSession s, Throwable cause) {
                if (!replaced(s)) {
                    messageListener.onError(s, cause);
                }
            }

            /** 已经有另一条健康连接：旧连接迟到的事件不能让上层以为又断了 */
            private boolean replaced(SocketSession s) {
                Channel current = channel;
                return current != null && current.isActive() && (s == null || s.getChannel() != current);
            }
        };
    }

    /** 关闭当前连接并释放线程组。先清掉 channel，这条连接的关闭事件不会触发重连。 */
    private void closeCurrent() {
        Channel old = channel;
        channel = null;
        session = null;
        if (old == null && group == null) {
            state = SocketConnectionState.DISCONNECTED;
            return;
        }
        state = SocketConnectionState.DISCONNECTING;
        try {
            if (old != null && old.isActive() && !old.close().await(CLOSE_TIMEOUT_MS)) {
                log.warn("Channel did not close within {}ms", CLOSE_TIMEOUT_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Interrupted while closing channel", e);
        } finally {
            if (group != null) {
                group.shutdownGracefully();
                group = null;
            }
            state = SocketConnectionState.DISCONNECTED;
            log.info("WebSocket client disconnected");
        }
    }

    /**
     * 发送文本消息
     */
    public void send(String text) {
        SocketSession current = session;
        if (current != null && current.isActive()) {
            current.send(text);
        } else {
            log.warn("Cannot send message, session is not active");
        }
    }

    /**
     * 是否已连接
     */
    public boolean isConnected() {
        Channel current = channel;
        return state == SocketConnectionState.CONNECTED && current != null && current.isActive();
    }
}
