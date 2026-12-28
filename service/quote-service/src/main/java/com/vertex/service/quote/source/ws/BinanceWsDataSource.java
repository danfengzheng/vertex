package com.vertex.service.quote.source.ws;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.vertex.framework.socket.exchange.ExchangeConfig;
import com.vertex.framework.socket.exchange.ExchangeType;
import com.vertex.framework.socket.exchange.ExchangeWebSocketClient;
import com.vertex.framework.socket.heartbeat.HeartbeatStrategy;
import com.vertex.model.entity.quote.KLine;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.aggregator.InMemoryKLineAggregator;
import com.vertex.service.quote.converter.KLineConverter;
import com.vertex.service.quote.handler.KLineFlushOnNextHandler;
import com.vertex.service.quote.notify.CompositeNotifier;
import com.vertex.service.quote.notify.KLineNotifyGate;
import com.vertex.service.quote.notify.WebSocketAlertNotifier;
import com.vertex.service.quote.service.QuoteBackfillService;
import com.vertex.service.quote.source.QuoteDataSource;
import com.vertex.service.quote.source.rest.KLineRestClient;
import com.vertex.service.quote.store.KLineStore;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 币安 WebSocket 数据源
 * <p>
 * 通过继承 ExchangeWebSocketClient 接入币安 WebSocket，
 * 订阅 K线数据后自动完成：转换 → 存储 → 通知 全流程。
 * <p>
 * 币安 WS 订阅格式：
 * {"method":"SUBSCRIBE","params":["btcusdt@kline_1m"],"id":1}
 * 当注入 InMemoryKLineAggregator 时：日 K 以下改为订阅 trade 流，由聚合器本地聚合成 K 线；日 K 及以上仍订阅 kline。
 */
@Slf4j
public class BinanceWsDataSource extends ExchangeWebSocketClient implements QuoteDataSource {

    private final KLineConverter klineConverter;
    private final KLineStore klineStore;
    private final CompositeNotifier notifier;
    private final KLineFlushOnNextHandler klineFlushOnNextHandler;
    /** 可选：注入后日 K 以下用 trade 流 + 内存聚合 */
    private final InMemoryKLineAggregator aggregator;
    /** 重连后缺口补充所需的 REST 客户端列表 */
    private final List<KLineRestClient> restClients;
    /** WS 重连期间阻止策略收到不完整数据的通知门控 */
    private final KLineNotifyGate notifyGate;

    /** 记录已订阅的主题及其 interval 映射（kline） */
    private final Map<String, KLineInterval> topicIntervalMap = new ConcurrentHashMap<>();
    /** 记录已订阅的主题及其统一 symbol 映射（kline） */
    private final Map<String, String> topicSymbolMap = new ConcurrentHashMap<>();
    /** 日 K 以下：已订阅 trade 的 symbol -> 该 symbol 下订阅的 interval 集合 */
    private final Map<String, Set<KLineInterval>> tradeSymbolIntervals = new ConcurrentHashMap<>();

    private volatile boolean connected = false;

    /**
     * 是否已经成功连接过一次：用于在 onConnectionReady 中区分「首次连接」与「重连」。
     * - false：首次连接成功 → 不发恢复告警
     * - true ：重连成功 → 发送恢复告警
     */
    private volatile boolean hasEverConnected = false;
    /** 最近一次断开的时间戳（System.currentTimeMillis），用于在恢复告警里展示断连时长 */
    private volatile long lastDisconnectTime = -1L;
    /** Telegram 告警通知器（可选，未启用 vertex.strategy.telegram.enabled 时为 null） */
    private volatile WebSocketAlertNotifier alertNotifier;

    /**
     * 注入 WebSocket 告警通知器（由 QuoteAutoConfiguration 调用）。
     * 用 setter 注入以保持现有构造函数签名兼容。
     */
    /** 断线重连后的补数实现；为空时重连只释放通知闸门 */
    private volatile QuoteBackfillService backfillService;

    public void setBackfillService(QuoteBackfillService backfillService) {
        this.backfillService = backfillService;
    }

    public void setAlertNotifier(WebSocketAlertNotifier alertNotifier) {
        this.alertNotifier = alertNotifier;
    }

    /** 防抖：已连接时多次 subscribe 只发一次批量订阅，避免 5 策略×3 标的 连续发 15 条触发限流 */
    private final ScheduledExecutorService batchSchedule = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "binance-batch-subscribe");
        t.setDaemon(true);
        return t;
    });
    private final AtomicReference<ScheduledFuture<?>> pendingBatchRef = new AtomicReference<>();
    private static final long BATCH_DEBOUNCE_MS = 80;

    /** 重连缺口补充专用单线程执行器，避免多次重连并发执行 backfill */
    private final ExecutorService backfillExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "binance-reconnect-backfill");
        t.setDaemon(true);
        return t;
    });

    public BinanceWsDataSource(ExchangeConfig config,
                               KLineConverter klineConverter,
                               KLineStore klineStore,
                               CompositeNotifier notifier,
                               KLineFlushOnNextHandler klineFlushOnNextHandler) {
        this(config, klineConverter, klineStore, notifier, klineFlushOnNextHandler,
                null, List.of(), null);
    }

    public BinanceWsDataSource(ExchangeConfig config,
                               KLineConverter klineConverter,
                               KLineStore klineStore,
                               CompositeNotifier notifier,
                               KLineFlushOnNextHandler klineFlushOnNextHandler,
                               InMemoryKLineAggregator aggregator) {
        this(config, klineConverter, klineStore, notifier, klineFlushOnNextHandler,
                aggregator, List.of(), null);
    }

    public BinanceWsDataSource(ExchangeConfig config,
                               KLineConverter klineConverter,
                               KLineStore klineStore,
                               CompositeNotifier notifier,
                               KLineFlushOnNextHandler klineFlushOnNextHandler,
                               InMemoryKLineAggregator aggregator,
                               List<KLineRestClient> restClients,
                               KLineNotifyGate notifyGate) {
        super(config);
        this.klineConverter = klineConverter;
        this.klineStore = klineStore;
        this.notifier = notifier;
        this.klineFlushOnNextHandler = klineFlushOnNextHandler;
        this.aggregator = aggregator;
        this.restClients = restClients != null ? restClients : List.of();
        this.notifyGate = notifyGate;
    }

    @Override
    public String exchangeCode() {
        return "binance";
    }

    @Override
    public void start() {
        try {
            connect();
        } catch (Exception e) {
            log.error("[Binance] Failed to start WebSocket data source", e);
            throw new RuntimeException("Failed to connect to Binance WebSocket", e);
        }
    }

    @Override
    public void stop() {
        backfillExecutor.shutdownNow();
        try {
            // 最多等待 5 秒，让正在执行的 backfill 任务有机会完成清理（forceRelease）。
            // OkHttpClient 调用不响应 interrupt，因此不无限等待，超时后继续关闭流程。
            if (!backfillExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("[Binance] Backfill executor did not terminate in 5s, proceeding with disconnect");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        disconnect();
        topicIntervalMap.clear();
        topicSymbolMap.clear();
        tradeSymbolIntervals.clear();
        connected = false;
    }

    @Override
    public void subscribe(String symbol, KLineInterval interval) {
        if (aggregator != null && InMemoryKLineAggregator.isIntraday(interval)) {
            subscribeTrade(symbol, interval);
            return;
        }
        log.info("订阅Socket Kline {} , {}",symbol,interval.getCode());
        subscribeKline(symbol, interval);
    }

    @Override
    public void unsubscribe(String symbol, KLineInterval interval) {
        if (aggregator != null && InMemoryKLineAggregator.isIntraday(interval)) {
            unsubscribeTrade(symbol, interval);
            return;
        }
        String topic = buildKlineTopic(symbol, interval);
        topicIntervalMap.remove(topic);
        topicSymbolMap.remove(topic);
        super.unsubscribe(topic);
    }

    private void subscribeTrade(String symbol, KLineInterval interval) {
        String binanceSymbol = symbol.replace("-", "").toLowerCase();
        String topic = buildTradeTopic(binanceSymbol);
        tradeSymbolIntervals.computeIfAbsent(symbol, k -> ConcurrentHashMap.newKeySet()).add(interval);
        if (tradeSymbolIntervals.get(symbol).size() == 1) {
            getSubscriptionManager().subscribe(topic, null, (t, payload) -> {
                try {
                    JSONObject j = JSON.parseObject(payload);
                    BigDecimal p = j.getBigDecimal("p");
                    BigDecimal q = j.getBigDecimal("q");
                    long timeMs = j.getLongValue("T");
                    aggregator.onTrade(exchangeCode(), symbol, p, q, timeMs);
                } catch (Exception e) {
                    log.error("[Binance] Error processing trade for {}: {}", symbol, payload, e);
                }
            });
            if (connected) {
                scheduleBatchSubscribe();
            }
        }
    }

    private void unsubscribeTrade(String symbol, KLineInterval interval) {
        Set<KLineInterval> intervals = tradeSymbolIntervals.get(symbol);
        if (intervals == null) return;
        intervals.remove(interval);
        if (intervals.isEmpty()) {
            tradeSymbolIntervals.remove(symbol);
            String binanceSymbol = symbol.replace("-", "").toLowerCase();
            super.unsubscribe(buildTradeTopic(binanceSymbol));
        }
    }

    private void subscribeKline(String symbol, KLineInterval interval) {
        String topic = buildKlineTopic(symbol, interval);
        boolean isNewTopic = !topicIntervalMap.containsKey(topic);
        topicIntervalMap.put(topic, interval);
        topicSymbolMap.put(topic, symbol);
        // 仅首次注册 listener，防止策略多次 enable/disable 后同一 topic 积累重复监听器
        if (isNewTopic) {
            getSubscriptionManager().subscribe(topic, null, (t, payload) -> {
                try {
                    KLine kline = klineConverter.convert(symbol, interval, payload);
                    if (kline != null) {
                        klineFlushOnNextHandler.submit(kline);
                    }
                } catch (Exception e) {
                    log.error("[Binance] Error processing KLine for {}:{}", symbol, interval.getCode(), e);
                }
            });
        }
        if (connected) {
            scheduleBatchSubscribe();
        }
    }

    /** 已连接时新增订阅防抖：多次 subscribe 在 BATCH_DEBOUNCE_MS 内只发一次批量，避免触发限流 */
    private void scheduleBatchSubscribe() {
        ScheduledFuture<?> prev = pendingBatchRef.getAndSet(batchSchedule.schedule(() -> {
            pendingBatchRef.set(null);
            sendBatchSubscribe();
        }, BATCH_DEBOUNCE_MS, TimeUnit.MILLISECONDS));
        if (prev != null) {
            prev.cancel(false);
        }
    }

    @Override
    public boolean isConnected() {
        return connected;
    }

    /**
     * 返回逻辑订阅列表，每条 (symbol, interval) 可单独取消。
     * 日 K 以下多条可能对应同一 trade 流，取消某 interval 仅移除该周期，最后一个移除时才退订 WS。
     */
    @Override
    public List<Map<String, String>> getSubscriptions() {
        List<Map<String, String>> result = new ArrayList<>();
        // ≥1D：kline 订阅，按 topic 记录
        topicIntervalMap.forEach((topic, interval) -> {
            String symbol = topicSymbolMap.get(topic);
            if (symbol != null) {
                result.add(Map.of("symbol", symbol, "interval", interval.name()));
            }
        });
        // 日 K 以下：trade 流，按 symbol -> intervals 展开为 (symbol, interval)
        tradeSymbolIntervals.forEach((symbol, intervals) -> {
            for (KLineInterval interval : intervals) {
                result.add(Map.of("symbol", symbol, "interval", interval.name()));
            }
        });
        return result;
    }

    // ==================== ExchangeWebSocketClient 模板方法 ====================

    @Override
    protected String buildSubscribeMessage(String topic, Map<String, String> params) {
        JSONObject msg = new JSONObject();
        msg.put("method", "SUBSCRIBE");
        msg.put("params", new String[]{topic});
        msg.put("id", System.currentTimeMillis());
        return msg.toJSONString();
    }

    @Override
    protected String buildUnsubscribeMessage(String topic) {
        JSONObject msg = new JSONObject();
        msg.put("method", "UNSUBSCRIBE");
        msg.put("params", new String[]{topic});
        msg.put("id", System.currentTimeMillis());
        return msg.toJSONString();
    }

    @Override
    protected ParsedMessage parseMessage(String rawMessage) {
        try {
            JSONObject json = JSON.parseObject(rawMessage);
            String eventType = json.getString("e");
            if ("trade".equals(eventType)) {
                String s = json.getString("s");
                if (s != null) {
                    String topic = s.toLowerCase() + "@trade";
                    return new ParsedMessage(topic, rawMessage);
                }
            }
            if ("kline".equals(eventType)) {
                JSONObject k = json.getJSONObject("k");
                if (k != null) {
                    String binanceSymbol = json.getString("s").toLowerCase();
                    String interval = k.getString("i");
                    String topic = binanceSymbol + "@kline_" + interval;
                    return new ParsedMessage(topic, rawMessage);
                }
            }
        } catch (Exception e) {
            log.debug("[Binance] Unrecognized message format: {}", rawMessage);
        }
        return null;
    }

    @Override
    protected HeartbeatStrategy createHeartbeatStrategy() {
        return new BinanceHeartbeatStrategy();
    }

    /**
     * 币安心跳策略
     * <p>
     * 币安 WebSocket 由服务端主动发送 Ping Frame，客户端需要回复 Pong Frame。
     * 客户端侧的心跳只需发送 Pong Frame 保持连接活跃，不应主动发 Ping Frame。
     */
    private static class BinanceHeartbeatStrategy implements HeartbeatStrategy {

        @Override
        public void sendHeartbeat(Channel channel) {
            if (channel.isActive()) {
                channel.writeAndFlush(new PongWebSocketFrame());
                log.debug("[Binance] Sent unsolicited pong to keep alive: {}", channel.remoteAddress());
            }
        }

        @Override
        public boolean isHeartbeatResponse(String message) {
            return false;
        }

        @Override
        public void handleHeartbeatResponse(Channel channel, String message) {
            // no-op
        }
    }

    @Override
    protected void onConnectionReady() {
        super.onConnectionReady();
        connected = true;
        log.info("[Binance] WebSocket data source connected");

        // 区分「首次连接」与「重连」：仅重连成功时发送恢复告警，首次启动不发
        boolean isReconnect = hasEverConnected;
        hasEverConnected = true;
        if (isReconnect && alertNotifier != null) {
            long downtimeMs = lastDisconnectTime > 0
                    ? System.currentTimeMillis() - lastDisconnectTime
                    : -1L;
            try {
                alertNotifier.notifyReconnected(exchangeCode(), getWsUrlSafe(), downtimeMs);
            } catch (Exception e) {
                log.warn("[Binance] Failed to send reconnected alert: {}", e.getMessage());
            }
        }

        // 收集当前已有的订阅列表（初次连接时为空；重连时非空）
        List<SymbolInterval> pairs = getSubscribedPairs();

        if (!pairs.isEmpty()) {
            // ── 重连场景 ──────────────────────────────────────────────────────────
            // 1. 先对所有订阅开启门控，此后到来的 WS 通知将进入缓冲，策略不会被触发
            //    gate() 返回版本号，传递给 backfill 任务，确保快速重连时旧任务不会
            //    误释放新一轮的门控
            Map<String, Long> gateVersions = new HashMap<>();
            if (notifyGate != null) {
                for (SymbolInterval si : pairs) {
                    long version = notifyGate.gate(exchangeCode(), si.symbol(), si.interval());
                    gateVersions.put(si.symbol() + ":" + si.interval().getCode(), version);
                }
                log.info("[Binance] Reconnected, gated {} symbol-interval pair(s) for backfill", pairs.size());
            }

            // 重新订阅之前记下断线前的进度：订阅恢复后新推送会写库，再读“最新一根”就看不到缺口了
            Map<String, Long> resumeFrom = new HashMap<>();
            if (isReconnect) {
                for (SymbolInterval si : pairs) {
                    Long from = lastClosedOpenTime(si.symbol(), si.interval());
                    if (from != null) {
                        resumeFrom.put(si.symbol() + ":" + si.interval().getCode(), from);
                    }
                    klineFlushOnNextHandler.reset(exchangeCode(), si.symbol(), si.interval());
                }
            }

            // 2. 重新订阅 WS → Binance 开始推送数据（推送进入缓冲）
            resubscribeAll();

            // 3. 异步补充缺口数据 → 完成后推送最新 bar → 释放门控排空缓冲
            //    notifyGate 为 null 时无门控，无需补充，直接跳过
            if (notifyGate != null) {
                try {
                    backfillExecutor.submit(() -> doReconnectBackfill(pairs, gateVersions, resumeFrom));
                } catch (java.util.concurrent.RejectedExecutionException e) {
                    // stop() 后调用 start() 重启时，executor 已 shutdown，无法接受新任务。
                    // 此时门控已开启但永远不会被释放 → 必须强制解锁，避免策略永久阻塞。
                    log.warn("[Binance] Backfill executor is shutdown, force-releasing {} gate(s)", pairs.size());
                    for (SymbolInterval si : pairs) {
                        notifyGate.forceRelease(exchangeCode(), si.symbol(), si.interval());
                    }
                }
            }
        } else {
            // ── 初次连接场景（订阅列表为空，warmup 由 StrategyStartupRecovery 负责）──
            resubscribeAll();
        }
    }

    @Override
    protected void onConnectionLost() {
        super.onConnectionLost();
        connected = false;
        lastDisconnectTime = System.currentTimeMillis();
        log.warn("[Binance] WebSocket data source connection lost");

        // 仅在「曾经成功连接过」之后才发断开告警，避免启动期 BootstrapFailure 误报
        if (hasEverConnected && alertNotifier != null) {
            try {
                alertNotifier.notifyDisconnected(exchangeCode(), getWsUrlSafe(),
                        "WebSocket channel inactive");
            } catch (Exception e) {
                log.warn("[Binance] Failed to send disconnected alert: {}", e.getMessage());
            }
        }
    }

    /** 安全获取 WS URL（避免空指针，仅用于告警展示） */
    private String getWsUrlSafe() {
        try {
            return getExchangeConfig() != null ? getExchangeConfig().getWsUrl() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 重连后按当前订阅列表批量发送 SUBSCRIBE（一次请求多个 stream，避免多条消息触发限流断线） */
    private void resubscribeAll() {
        sendBatchSubscribe();
    }

    // ==================== 重连缺口补充 ====================

    private Long lastClosedOpenTime(String symbol, KLineInterval interval) {
        return klineStore.query(exchangeCode(), symbol, interval, null, null, 3, false).stream()
                .filter(k -> !Boolean.FALSE.equals(k.getClosed()))
                .map(KLine::getOpenTime)
                .findFirst()
                .orElse(null);
    }

    /**
     * 断线重连后台任务：逐个 (symbol, interval) 从断线前的进度补到最新，然后释放通知闸门。
     * 补数失败由 {@link QuoteBackfillService} 记录并定时重试。
     */
    private void doReconnectBackfill(List<SymbolInterval> pairs, Map<String, Long> gateVersions,
                                     Map<String, Long> resumeFrom) {
        for (SymbolInterval si : pairs) {
            long version = gateVersions.getOrDefault(
                    si.symbol() + ":" + si.interval().getCode(), -1L);
            Long from = resumeFrom.get(si.symbol() + ":" + si.interval().getCode());
            KLine latest = null;
            try {
                if (backfillService != null && from != null && !Thread.currentThread().isInterrupted()) {
                    backfillService.catchUp(exchangeCode(), si.symbol(), si.interval(), from);
                    // 按“断线后有没有新收盘的 K 线”判断，不看本次写入条数：
                    // 缺口可能已被实时推送触发的补数先补上了
                    KLine bar = justClosedBar(si.symbol(), si.interval());
                    latest = bar != null && bar.getOpenTime() > from ? bar : null;
                }
            } catch (Exception e) {
                log.error("[Binance] Backfill failed for {}:{}: {}",
                        si.symbol(), si.interval().getCode(), e.getMessage(), e);
            }
            notifyGate.releaseAndDrain(exchangeCode(), si.symbol(), si.interval(), version, latest,
                    notifier::notifyKLine);
        }
    }

    /** 刚收盘（不超过一个周期）的那根；更早的不通知，避免策略按旧 K 线下单 */
    private KLine justClosedBar(String symbol, KLineInterval interval) {
        long now = System.currentTimeMillis();
        return klineStore.query(exchangeCode(), symbol, interval, null, null, 3, false).stream()
                .filter(k -> Boolean.TRUE.equals(k.getClosed()))
                .findFirst()
                .filter(k -> k.getOpenTime() + 2 * interval.getMillis() > now)
                .orElse(null);
    }

    /**
     * 收集当前所有已订阅的 (symbol, interval) 对。
     * kline 路径取自 topicIntervalMap；trade 路径取自 tradeSymbolIntervals。
     */
    private List<SymbolInterval> getSubscribedPairs() {
        List<SymbolInterval> pairs = new ArrayList<>();
        topicIntervalMap.forEach((topic, interval) -> {
            String symbol = topicSymbolMap.get(topic);
            if (symbol != null) {
                pairs.add(new SymbolInterval(symbol, interval));
            }
        });
        tradeSymbolIntervals.forEach((symbol, intervals) -> {
            for (KLineInterval interval : intervals) {
                pairs.add(new SymbolInterval(symbol, interval));
            }
        });
        return pairs;
    }

    /** (symbol, interval) 元组，用于表示一个订阅对 */
    private record SymbolInterval(String symbol, KLineInterval interval) {}

    /** 单次请求最多订阅的 stream 数，避免超过交易所限制 */
    private static final int BATCH_SUBSCRIBE_LIMIT = 200;

    /**
     * 收集当前所有 topic，按批发送 SUBSCRIBE（params 为数组），只发一条或少量请求。
     * 币安限制约 5 条/秒，多策略启动时逐条发送易触发限流导致断线。
     */
    private void sendBatchSubscribe() {
        List<String> topics = new ArrayList<>(topicIntervalMap.keySet());
        for (String symbol : tradeSymbolIntervals.keySet()) {
            String topic = buildTradeTopic(symbol.replace("-", "").toLowerCase());
            if (!topics.contains(topic)) {
                topics.add(topic);
            }
        }
        if (topics.isEmpty()) {
            return;
        }
        int batchCount = 0;
        for (int i = 0; i < topics.size(); i += BATCH_SUBSCRIBE_LIMIT) {
            int to = Math.min(i + BATCH_SUBSCRIBE_LIMIT, topics.size());
            List<String> batch = topics.subList(i, to);
            sendMessage(buildBatchSubscribeMessage(batch));
            batchCount++;
        }
        log.info("[Binance] Batch subscribed {} stream(s) in {} request(s)", topics.size(), batchCount);
    }

    /** 构建批量订阅消息：params 为 stream 名称数组，单次最多 BATCH_SUBSCRIBE_LIMIT 个 */
    private String buildBatchSubscribeMessage(List<String> topics) {
        JSONObject msg = new JSONObject();
        msg.put("method", "SUBSCRIBE");
        msg.put("params", topics);
        msg.put("id", System.currentTimeMillis());
        return msg.toJSONString();
    }

    // ==================== 辅助方法 ====================

    private String buildTradeTopic(String binanceSymbol) {
        return binanceSymbol + "@trade";
    }

    private String buildKlineTopic(String symbol, KLineInterval interval) {
        String binanceSymbol = symbol.replace("-", "").toLowerCase();
        return binanceSymbol + "@kline_" + interval.getCode();
    }

    /**
     * 创建默认的币安 ExchangeConfig
     */
    public static ExchangeConfig defaultConfig() {
        return ExchangeConfig.builder()
                .exchangeType(ExchangeType.BINANCE)
                .wsUrl("wss://stream.binance.com:9443/ws")
                .apiUrl("https://api.binance.com")
                .heartbeatIntervalSeconds(20)
                .autoReconnect(true)
                .build();
    }
}
