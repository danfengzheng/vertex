package com.vertex.service.quote.service;

import com.vertex.api.quote.IKLineService;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.event.KLineCatchUpIdleEvent;
import com.vertex.service.quote.source.rest.KLineFetchException;
import com.vertex.service.quote.source.rest.KLineRestClient;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.quote.watchdog.TelegramAlerter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;

/**
 * K 线缺口回填服务
 * <p>
 * 对指定 (exchange, symbol, interval) 在 [startTime, endTime] 范围内从交易所 REST 拉取并仅写入缺失 bar。
 * 供定时缺口检查任务、手动 backfill 接口与策略预热复用。
 * <p>
 * {@link #catchUp} 把数据补到“最后一根已收盘 K 线”，预热、断线重连、实时推送接不上时共用。
 * 补入的历史 K 线不发布 KLineEvent，不会触发信号策略。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QuoteBackfillService {

    private final List<KLineRestClient> restClients;
    private final IKLineService klineService;
    private final KLineStore klineStore;

    private static final int BATCH_LIMIT_BINANCE = 1000;
    private static final int BATCH_LIMIT_OKX = 300;

    /**
     * 补全区间内所有缺口（含首、尾、中间），先查 Store 再按缺口段逐段 REST 回填。
     *
     * @return 实际写入的条数
     */
    public int fillGapsInRange(String exchange, String symbol, KLineInterval interval,
                               long startTime, long endTime) {
        return fillGaps(exchange, symbol, interval, startTime, endTime, false, n -> { });
    }

    /**
     * 与 {@link #fillGapsInRange} 的缺口和写入规则相同，但请求失败时抛异常而不是当作没有数据。
     * 供手动补全接口使用。
     *
     * @param written 每写完一批回调一次条数，失败时调用方仍能知道已写入多少
     */
    public void fillGapsInRangeOrThrow(String exchange, String symbol, KLineInterval interval,
                                       long startTime, long endTime, IntConsumer written) {
        fillGaps(exchange, symbol, interval, startTime, endTime, true, written);
    }

    private int fillGaps(String exchange, String symbol, KLineInterval interval,
                         long startTime, long endTime, boolean failOnError, IntConsumer written) {
        List<KLine> existing = klineStore.query(
                exchange, symbol, interval,
                startTime, endTime, Integer.MAX_VALUE, true);

        if (existing.isEmpty()) {
            return fill(exchange, symbol, interval, startTime, endTime, failOnError, written);
        }

        long step = interval.getMillis();
        List<long[]> ranges = new ArrayList<>();

        long firstOpen = existing.get(0).getOpenTime();
        if (firstOpen > startTime) {
            ranges.add(new long[]{startTime, firstOpen - 1});
        }

        for (int i = 1; i < existing.size(); i++) {
            long prevOpen = existing.get(i - 1).getOpenTime();
            long nextOpen = existing.get(i).getOpenTime();
            long gapStart = prevOpen + step;
            if (gapStart < nextOpen) {
                long gapEnd = nextOpen - step;
                ranges.add(new long[]{gapStart, gapEnd});
            }
        }

        long lastClose = existing.get(existing.size() - 1).getCloseTime();
        if (lastClose < endTime) {
            ranges.add(new long[]{lastClose + 1, endTime});
        }

        // 已存在但未收的 K 线也纳入重填：重新拉取后按时间重设 closed，避免补充数据一直显示未收
        for (KLine k : existing) {
            if (!Boolean.TRUE.equals(k.getClosed())) {
                long open = k.getOpenTime();
                ranges.add(new long[]{open, open + step - 1});
            }
        }

        int total = 0;
        for (long[] r : ranges) {
            total += fill(exchange, symbol, interval, r[0], r[1], failOnError, written);
        }
        if (total > 0) {
            log.info("[Backfill] fillGapsInRange {} {} {} [{}, {}]: {} bars written (gaps + unclosed refreshed)",
                    exchange, symbol, interval.getCode(), startTime, endTime, total);
        }
        return total;
    }

    /**
     * 回填指定区间的缺口（仅写入 Store 中不存在的 K 线）
     *
     * @return 实际写入的条数
     */
    public int fillRange(String exchange, String symbol, KLineInterval interval,
                         long startTime, long endTime) {
        return fill(exchange, symbol, interval, startTime, endTime, false, n -> { });
    }

    private int fill(String exchange, String symbol, KLineInterval interval,
                     long startTime, long endTime, boolean failOnError, IntConsumer written) {
        KLineRestClient client = restClients.stream()
                .filter(c -> exchange.equalsIgnoreCase(c.exchangeCode()))
                .findFirst()
                .orElse(null);
        if (client == null) {
            log.warn("[Backfill] No REST client for exchange '{}', skip fill range", exchange);
            return 0;
        }
        int batchLimit = "okx".equalsIgnoreCase(exchange) ? BATCH_LIMIT_OKX : BATCH_LIMIT_BINANCE;
        long intervalMillis = interval.getMillis();
        long windowMillis = intervalMillis * batchLimit;
        long cursor = startTime;
        int totalCount = 0;
        while (cursor <= endTime) {
            long windowEnd = Math.min(cursor + windowMillis - 1, endTime);
            List<KLine> batch = failOnError
                    ? client.fetchKLinesOrThrow(symbol, interval, cursor, windowEnd, batchLimit)
                    : client.fetchKLines(symbol, interval, cursor, windowEnd, batchLimit);
            if (!batch.isEmpty()) {
                int saved = klineService.saveBatchFillingGapsOnly(batch);
                written.accept(saved);
                totalCount += saved;
                long lastClose = batch.get(batch.size() - 1).getCloseTime();
                cursor = lastClose + 1;
            } else {
                cursor = windowEnd + 1;
            }
        }
        return totalCount;
    }

    // ==================== 补到最新 ====================

    /** 周期达到 3 天及以上时交易所开盘时间不按纪元对齐，不能靠根数判断是否完整 */
    private static final long UNALIGNED_STEP_MS = 259_200_000L;
    /** 本机时钟可能略快于交易所：收盘不足 1 秒的 K 线仍按未收盘处理 */
    private static final long CLOSE_MARGIN_MS = 1_000L;

    private final Map<String, Object> keyLocks = new ConcurrentHashMap<>();
    /** 正在执行或排队中的补数次数 */
    private final Map<String, AtomicInteger> running = new ConcurrentHashMap<>();
    /** 失败待重试：key → 需要从哪根开始补 */
    private final Map<String, Pending> failed = new ConcurrentHashMap<>();
    private final ExecutorService catchUpExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "kline-catchup");
        t.setDaemon(true);
        return t;
    });

    private static final int ALERT_AFTER_ATTEMPTS = 3;

    @Autowired(required = false)
    private TelegramAlerter alerter;

    @Autowired(required = false)
    private ApplicationEventPublisher eventPublisher;

    private LongSupplier clock = System::currentTimeMillis;
    /** 两次请求的最小间隔。klines 权重 2，限额 6000/分钟，100ms 间隔最多占 1200/分钟 */
    private long requestIntervalMs = 100;
    private long lastRequestMs;
    private volatile long blockedUntilMs;

    private record Pending(String exchange, String symbol, KLineInterval interval, long from, int attempts) {}

    /** 仅测试使用 */
    void configureForTest(LongSupplier clock, long requestIntervalMs) {
        this.clock = clock;
        this.requestIntervalMs = requestIntervalMs;
    }

    /** 目前只有币安支持按时间范围正向翻页（OKX 客户端的 before/after 参数不支持） */
    public boolean supportsCatchUp(String exchange) {
        return !"okx".equalsIgnoreCase(exchange);
    }

    /** 该周期是否有补数在进行或失败待重试（此时本地数据可能有洞） */
    public boolean isCatchingUp(String exchange, String symbol, KLineInterval interval) {
        String key = key(exchange, symbol, interval);
        AtomicInteger count = running.get(key);
        return (count != null && count.get() > 0) || failed.containsKey(key);
    }

    /**
     * 补齐从 fromTime 到最后一根已收盘 K 线之间的全部缺口。只写入已收盘的 K 线，
     * 按交易所单次上限分块，完整的分块不发请求。失败时记录下来，由 {@link #retryFailed} 重试。
     *
     * @return 写入条数（失败时为失败前已写入的条数）
     */
    public int catchUp(String exchange, String symbol, KLineInterval interval, long fromTime) {
        AtomicInteger count = mark(exchange, symbol, interval);
        try {
            return doCatchUp(exchange, symbol, interval, fromTime);
        } finally {
            done(count, exchange, symbol, interval);
        }
    }

    /**
     * 提前把该周期标记为“补数中”，用于订阅之前就知道马上要预热的周期。
     * 调用返回值解除标记，重复调用无副作用。调用方必须保证异常路径也会解除。
     */
    public Runnable hold(String exchange, String symbol, KLineInterval interval) {
        AtomicInteger count = mark(exchange, symbol, interval);
        AtomicBoolean released = new AtomicBoolean();
        return () -> {
            if (released.compareAndSet(false, true)) {
                done(count, exchange, symbol, interval);
            }
        };
    }

    /**
     * 异步补数。返回前就已标记为“补数中”，调用方随后发布的事件能看到这个标记。
     */
    public void requestCatchUp(String exchange, String symbol, KLineInterval interval, long fromTime) {
        if (!supportsCatchUp(exchange)) {
            return;
        }
        AtomicInteger count = mark(exchange, symbol, interval);
        catchUpExecutor.execute(() -> {
            try {
                doCatchUp(exchange, symbol, interval, fromTime);
            } finally {
                done(count, exchange, symbol, interval);
            }
        });
    }

    @Scheduled(fixedDelay = 60_000L, initialDelay = 60_000L)
    public void retryFailed() {
        if (clock.getAsLong() < blockedUntilMs) {
            return;
        }
        for (Pending p : List.copyOf(failed.values())) {
            AtomicInteger count = running.get(key(p.exchange(), p.symbol(), p.interval()));
            if (count == null || count.get() == 0) {
                requestCatchUp(p.exchange(), p.symbol(), p.interval(), p.from());
            }
        }
    }

    private AtomicInteger mark(String exchange, String symbol, KLineInterval interval) {
        AtomicInteger count = running.computeIfAbsent(key(exchange, symbol, interval), k -> new AtomicInteger());
        count.incrementAndGet();
        return count;
    }

    private void done(AtomicInteger count, String exchange, String symbol, KLineInterval interval) {
        count.decrementAndGet();
        if (eventPublisher != null && !isCatchingUp(exchange, symbol, interval)) {
            try {
                eventPublisher.publishEvent(new KLineCatchUpIdleEvent(exchange, symbol, interval));
            } catch (Exception e) {
                log.warn("[CatchUp] idle event for {} {} {} failed: {}",
                        exchange, symbol, interval.getCode(), e.getMessage());
            }
        }
    }

    // ==================== 读取前修复（回测用） ====================

    /** @param fetchFailed 有坏数据但向交易所拉取失败，返回的数据仍不完整 */
    public record Repaired(List<KLine> bars, boolean changed, boolean fetchFailed) {}

    /**
     * 读取 [from, to]（按开盘时间）的 K 线；区间内有缺口或已过收盘时间却仍未收盘的根时，先从交易所重拉覆盖。
     * 数据完整时不发请求；正在进行中的根不处理。
     * <p>
     * 与 {@link #catchUp} 不同：失败时不登记、不重试，不会让实盘策略因此暂缓评估。
     * 3 天及以上周期开盘时间不按纪元对齐，只处理未收盘的根。
     */
    public Repaired queryRepairing(String exchange, String symbol, KLineInterval interval, long from, long to) {
        List<KLine> bars = klineStore.query(exchange, symbol, interval, from, to, Integer.MAX_VALUE, true);
        KLineRestClient client = restClients.stream()
                .filter(c -> exchange.equalsIgnoreCase(c.exchangeCode()))
                .findFirst()
                .orElse(null);
        if (client == null || !supportsCatchUp(exchange)) {
            return new Repaired(bars, false, false);
        }
        List<Long> bad = badOpenTimes(bars, interval, from, to, clock.getAsLong());
        if (bad.isEmpty()) {
            return new Repaired(bars, false, false);
        }
        long step = interval.getMillis();
        int written = 0;
        int requests = 0;
        boolean failedToFetch = false;
        long startedAt = clock.getAsLong();
        try {
            // 每次从下一根坏数据起取满 1000 根，范围内的坏数据合并在一次请求里
            long end = bad.get(bad.size() - 1) + step - 1;
            for (int i = 0; i < bad.size(); ) {
                throttle();
                long requestStart = clock.getAsLong();
                List<KLine> batch = client.fetchKLinesOrThrow(symbol, interval, bad.get(i), end,
                        BATCH_LIMIT_BINANCE);
                requests++;
                written += klineStore.saveBatchFillingGapsOnly(closedOnly(batch, step, requestStart)).size();
                if (batch.size() < BATCH_LIMIT_BINANCE) {
                    break; // 交易所在该范围内没有更多数据（如上市之前）
                }
                long covered = batch.get(batch.size() - 1).getOpenTime();
                while (i < bad.size() && bad.get(i) <= covered) {
                    i++;
                }
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (e instanceof KLineFetchException f && f.getRetryAfterMs() > 0) {
                blockedUntilMs = clock.getAsLong() + f.getRetryAfterMs();
            }
            failedToFetch = true;
            log.warn("[Repair] {} {} {} failed: {}", exchange, symbol, interval.getCode(), e.getMessage());
        }
        log.info("[Repair] {} {} {} [{}, {}]: {} missing or unclosed, {} written, {} requests, {} ms",
                exchange, symbol, interval.getCode(), from, to, bad.size(), written, requests,
                clock.getAsLong() - startedAt);
        if (written > 0) {
            bars = klineStore.query(exchange, symbol, interval, from, to, Integer.MAX_VALUE, true);
        }
        return new Repaired(bars, written > 0, failedToFetch);
    }

    private static List<Long> badOpenTimes(List<KLine> bars, KLineInterval interval, long from, long to, long now) {
        long step = interval.getMillis();
        List<Long> bad = new ArrayList<>();
        if (step >= UNALIGNED_STEP_MS) {
            for (KLine k : bars) {
                if (Boolean.FALSE.equals(k.getClosed()) && k.getOpenTime() + step + CLOSE_MARGIN_MS <= now) {
                    bad.add(k.getOpenTime());
                }
            }
            return bad;
        }
        int i = 0;
        for (long t = Math.floorDiv(from + step - 1, step) * step;
             t <= to && t + step + CLOSE_MARGIN_MS <= now; t += step) {
            while (i < bars.size() && bars.get(i).getOpenTime() < t) {
                i++;
            }
            if (i >= bars.size() || bars.get(i).getOpenTime() != t
                    || Boolean.FALSE.equals(bars.get(i).getClosed())) {
                bad.add(t);
            }
        }
        return bad;
    }

    /** 只保留请求发出时已经收盘的根并标记为已收盘 */
    private static List<KLine> closedOnly(List<KLine> batch, long step, long requestStart) {
        List<KLine> closed = new ArrayList<>(batch.size());
        for (KLine k : batch) {
            long closeTime = k.getCloseTime() != null ? k.getCloseTime() : k.getOpenTime() + step - 1;
            if (closeTime + CLOSE_MARGIN_MS < requestStart) {
                k.setClosed(true);
                closed.add(k);
            }
        }
        return closed;
    }

    private int doCatchUp(String exchange, String symbol, KLineInterval interval, long fromTime) {
        String key = key(exchange, symbol, interval);
        synchronized (keyLocks.computeIfAbsent(key, k -> new Object())) {
            // 之前失败过的话，从更早的起点补起
            Pending previous = failed.get(key);
            long from = previous == null ? fromTime : Math.min(fromTime, previous.from());
            long step = interval.getMillis();
            boolean aligned = step < UNALIGNED_STEP_MS;
            long cursor = aligned ? Math.floorDiv(from, step) * step : from;
            int written = 0;
            int requests = 0;
            long startedAt = clock.getAsLong();
            try {
                KLineRestClient client = restClients.stream()
                        .filter(c -> exchange.equalsIgnoreCase(c.exchangeCode()))
                        .findFirst()
                        .orElseThrow(() -> new KLineFetchException("no REST client for " + exchange, 0));
                long span = step * BATCH_LIMIT_BINANCE;
                for (; cursor < clock.getAsLong(); cursor += span) {
                    long now = clock.getAsLong();
                    long chunkEnd = Math.min(cursor + span - 1, now);
                    if (aligned) {
                        long expected = Math.min((chunkEnd - cursor) / step + 1, (now - cursor) / step);
                        if (expected <= 0) {
                            break;
                        }
                        long present = klineStore.query(exchange, symbol, interval, cursor, chunkEnd,
                                        BATCH_LIMIT_BINANCE, true).stream()
                                .filter(k -> !Boolean.FALSE.equals(k.getClosed()))
                                .count();
                        if (present >= expected) {
                            continue;
                        }
                    }
                    throttle();
                    long requestStart = clock.getAsLong();
                    List<KLine> batch = client.fetchKLinesOrThrow(symbol, interval, cursor, chunkEnd,
                            BATCH_LIMIT_BINANCE);
                    requests++;
                    written += klineStore.saveBatchFillingGapsOnly(closedOnly(batch, step, requestStart)).size();
                }
                failed.remove(key);
                if (requests > 0) {
                    log.info("[CatchUp] {} {} {} from {}: {} bars written, {} requests, {} ms",
                            exchange, symbol, interval.getCode(), from, written, requests,
                            clock.getAsLong() - startedAt);
                }
            } catch (Exception e) {
                if (e instanceof KLineFetchException f && f.getRetryAfterMs() > 0) {
                    blockedUntilMs = clock.getAsLong() + f.getRetryAfterMs();
                }
                int attempts = previous == null ? 1 : previous.attempts() + 1;
                // 已经补完的分块不用再查，从失败的分块续补
                failed.put(key, new Pending(exchange, symbol, interval, Math.max(from, cursor), attempts));
                log.warn("[CatchUp] {} {} {} failed (attempt {}), will retry: {}",
                        exchange, symbol, interval.getCode(), attempts, e.getMessage());
                if (attempts == ALERT_AFTER_ATTEMPTS && alerter != null) {
                    alerter.alert("K 线补数连续 " + attempts + " 次失败: " + key
                            + "。补齐之前用到该周期的信号策略不做评估，每分钟自动重试。");
                }
            }
            return written;
        }
    }

    private synchronized void throttle() throws InterruptedException {
        long now = System.currentTimeMillis();
        if (clock.getAsLong() < blockedUntilMs) {
            throw new KLineFetchException("rate limited, waiting", 0);
        }
        long wait = lastRequestMs + requestIntervalMs - now;
        if (wait > 0) {
            Thread.sleep(wait);
        }
        lastRequestMs = System.currentTimeMillis();
    }

    private static String key(String exchange, String symbol, KLineInterval interval) {
        return exchange + ":" + symbol + ":" + interval.getCode();
    }
}
