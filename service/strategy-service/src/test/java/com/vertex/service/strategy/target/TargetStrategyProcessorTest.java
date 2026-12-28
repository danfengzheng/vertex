package com.vertex.service.strategy.target;

import com.vertex.api.trading.ITradeExecutionListener;
import com.vertex.api.trading.TargetBarLevel;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.strategy.TargetState;
import com.vertex.service.quote.source.rest.KLineRestClient;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.mapper.TargetStateRefMapper;
import com.vertex.service.strategy.target.ChannelTargetCalculator.SeriesResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** TARGET 策略侧：取最近 1000 根已收盘 4h K 线计算档位，只把未处理的 K 线交给订单服务 */
class TargetStrategyProcessorTest {

    private static final long H4 = KLineInterval.H4.getMillis();
    private static final long BASE = 1_600_000_000_000L / H4 * H4;
    private static final int BARS = 1200;

    private final FakeStore store = new FakeStore();
    private final KLineRestClient rest = mock(KLineRestClient.class);
    private final TargetStateRefMapper states = mock(TargetStateRefMapper.class);
    private final StrategyMapper strategies = mock(StrategyMapper.class);
    private final TargetAlerts alerts = new TargetAlerts();
    private final TargetStrategyProcessor processor =
            new TargetStrategyProcessor(store, List.of(rest), states, strategies, alerts);
    private final List<List<TargetBarLevel>> submitted = new CopyOnWriteArrayList<>();
    private final ITradeExecutionListener listener = new ITradeExecutionListener() {
        @Override
        public void onSignal(Strategy strategy, com.vertex.model.entity.strategy.Signal signal) {
            fail("TARGET 策略不应该产生信号");
        }

        @Override
        public void onTargetLevels(Strategy strategy, List<TargetBarLevel> levels) {
            submitted.add(levels);
            duringSubmit.run();
        }
    };
    /** 订单服务处理期间执行的动作 */
    private volatile Runnable duringSubmit = () -> { };
    private Strategy strategy;

    @BeforeEach
    void setUp() {
        when(rest.exchangeCode()).thenReturn("binance");
        ReflectionTestUtils.setField(processor, "tradeExecutionListener", listener);
        strategy = new Strategy();
        strategy.setId(7L);
        strategy.setName("slow");
        strategy.setExchange("binance");
        strategy.setSymbol("ETHUSDT");
        strategy.setStrategyType(StrategyType.TARGET);
        strategy.setEnabled(1);
        strategy.setAutoTrade(1);
        // 固定种子的随机走势（与 Phase 1 的 ChannelTargetCalculatorTest 相同的生成方式）
        long seed = 123456789L;
        double price = 100.0;
        for (int i = 0; i < BARS; i++) {
            seed = seed * 6364136223846793005L + 1442695040888963407L;
            double change = ((seed >>> 33) % 2001 - 1000) / 1000.0;
            double open = price;
            double close = Math.max(1.0, open * (1.0 + change * 0.01));
            double high = Math.max(open, close) * 1.005;
            double low = Math.min(open, close) * 0.995;
            price = close;
            store.add(bar(BASE + i * H4, BigDecimal.valueOf(open), BigDecimal.valueOf(high),
                    BigDecimal.valueOf(low), BigDecimal.valueOf(close), true));
        }
        // 当前未收盘的一根
        store.add(bar(BASE + BARS * H4, new BigDecimal("300"), new BigDecimal("301"), new BigDecimal("299"), false));
        // REST 默认返回本地最近 3 根已收盘 K 线
        when(rest.fetchKLines(eq("ETHUSDT"), eq(KLineInterval.H4), isNull(), anyLong(), eq(3)))
                .thenAnswer(invocation -> {
                    long endTime = invocation.getArgument(3);
                    return store.query("binance", "ETHUSDT", KLineInterval.H4, null, endTime, 3, true);
                });
    }

    private long afterLatestClosed() {
        return BASE + (BARS - 1) * H4 + H4 + 60_000L;
    }

    private int[] expectedTargets() {
        List<KLine> window = store.closedBars().subList(store.closedBars().size() - ChannelTargetCalculator.WINDOW_SIZE,
                store.closedBars().size());
        SeriesResult series = ChannelTargetCalculator.calculateSeries(window);
        assertTrue(series.valid(), series.reason());
        return series.targets();
    }

    @Test
    void firstRunSubmitsOnlyTheLatestClosedBarWithItsLevel() {
        processor.process(strategy, afterLatestClosed());

        assertEquals(1, submitted.size());
        List<TargetBarLevel> levels = submitted.get(0);
        int[] targets = expectedTargets();
        assertEquals(1, levels.size());
        assertEquals(BASE + (BARS - 1) * H4, levels.get(0).barTime());
        assertEquals(targets[targets.length - 1], levels.get(0).targetLevel());
        assertFalse(alerts.isActive(7L, TargetAlerts.REBALANCE_PENDING));
    }

    @Test
    void onlyBarsAfterLastBarTimeAreSubmittedInAscendingOrder() {
        TargetState state = new TargetState();
        state.setStrategyId(7L);
        state.setExecutedLevel(2);
        state.setStopLocked(false);
        state.setLastBarTime(BASE + (BARS - 4) * H4);     // 错过 3 根
        when(states.selectById(7L)).thenReturn(state);

        processor.process(strategy, afterLatestClosed());

        List<TargetBarLevel> levels = submitted.get(0);
        assertEquals(3, levels.size());
        int[] targets = expectedTargets();
        for (int i = 0; i < 3; i++) {
            assertEquals(BASE + (BARS - 3 + i) * H4, levels.get(i).barTime());
            assertEquals(targets[targets.length - 3 + i], levels.get(i).targetLevel());
        }
    }

    @Test
    void alreadyProcessedBarIsNotSubmittedAgainAndRestIsNotCalled() {
        TargetState state = new TargetState();
        state.setStrategyId(7L);
        state.setLastBarTime(BASE + (BARS - 1) * H4);
        when(states.selectById(7L)).thenReturn(state);

        processor.process(strategy, afterLatestClosed());

        assertTrue(submitted.isEmpty());
        verify(rest, never()).fetchKLines(any(), any(), any(), any(), anyInt());
    }

    @Test
    void latestClosedBarsAreRefreshedFromRestBeforeCalculating() {
        KLine corrected = bar(BASE + (BARS - 1) * H4, new BigDecimal("310"), new BigDecimal("400"),
                new BigDecimal("305"), true);
        List<KLine> latest = store.query("binance", "ETHUSDT", KLineInterval.H4, null,
                BASE + (BARS - 1) * H4, 3, true);
        List<KLine> refreshed = new ArrayList<>(latest);
        refreshed.set(2, corrected);
        when(rest.fetchKLines(eq("ETHUSDT"), eq(KLineInterval.H4), isNull(), anyLong(), eq(3)))
                .thenReturn(refreshed);

        processor.process(strategy, afterLatestClosed());

        // endTime 是当前未收盘 K 线开盘前一毫秒，只取已收盘的 3 根
        verify(rest).fetchKLines("ETHUSDT", KLineInterval.H4, null, BASE + BARS * H4 - 1, 3);
        assertEquals(new BigDecimal("400"), store.closedBars().get(store.closedBars().size() - 1).getHigh());
        assertEquals(1, submitted.size());
        assertFalse(alerts.isActive(7L, TargetAlerts.REST_REFRESH_FAILED));
    }

    @Test
    void restFailureFallsBackToLocalDataAndAlertsOnce() {
        doThrow(new RuntimeException("timeout")).when(rest)
                .fetchKLines(any(), any(), any(), any(), anyInt());
        for (int i = 0; i < 3; i++) {
            processor.process(strategy, afterLatestClosed());
        }
        assertEquals(3, submitted.size(), "REST 失败不影响用本地数据计算");
        assertTrue(alerts.isActive(7L, TargetAlerts.REST_REFRESH_FAILED));

        doReturn(List.of()).when(rest).fetchKLines(any(), any(), any(), any(), anyInt());
        processor.process(strategy, afterLatestClosed());
        assertEquals(4, submitted.size());
        assertTrue(alerts.isActive(7L, TargetAlerts.REST_REFRESH_FAILED));

        doAnswer(invocation -> store.query("binance", "ETHUSDT", KLineInterval.H4, null,
                invocation.getArgument(3), 3, true))
                .when(rest).fetchKLines(eq("ETHUSDT"), eq(KLineInterval.H4), isNull(), anyLong(), eq(3));
        processor.process(strategy, afterLatestClosed());
        assertEquals(5, submitted.size());
        assertFalse(alerts.isActive(7L, TargetAlerts.REST_REFRESH_FAILED), "REST 恢复后清除告警");
    }

    @Test
    void missingRestClientIsReportedOnce() {
        TargetStrategyProcessor noRest = new TargetStrategyProcessor(store, List.of(), states, strategies, alerts);
        ReflectionTestUtils.setField(noRest, "tradeExecutionListener", listener);
        noRest.process(strategy, afterLatestClosed());
        noRest.process(strategy, afterLatestClosed());
        assertEquals(2, submitted.size());
        assertTrue(alerts.isActive(7L, TargetAlerts.REST_REFRESH_FAILED));
    }

    @Test
    void gapInTheWindowSkipsRebalanceAndAlertsOnce() {
        store.remove(BASE + 600 * H4);
        TargetState state = new TargetState();
        state.setStrategyId(7L);
        state.setLastBarTime(BASE + (BARS - 2) * H4);
        when(states.selectById(7L)).thenReturn(state);

        processor.process(strategy, afterLatestClosed());
        processor.process(strategy, afterLatestClosed());
        processor.process(strategy, afterLatestClosed());

        assertTrue(submitted.isEmpty(), "4h K 线有缺口时不调仓");
        assertEquals(BASE + (BARS - 2) * H4, state.getLastBarTime(), "策略侧不推进 last_bar_time");
        assertTrue(alerts.isActive(7L, TargetAlerts.INVALID_KLINE));

        store.add(bar(BASE + 600 * H4, new BigDecimal("300"), new BigDecimal("301"), new BigDecimal("299"), true));
        processor.process(strategy, afterLatestClosed());
        assertEquals(1, submitted.size());
        assertFalse(alerts.isActive(7L, TargetAlerts.INVALID_KLINE), "数据恢复后清除告警");
    }

    @Test
    void fewerThanSevenHundredBarsSkipsRebalanceAndAlerts() {
        List<KLine> keep = new ArrayList<>(store.closedBars().subList(600, store.closedBars().size()));
        assertEquals(600, keep.size());
        store.bars.clear();
        keep.forEach(store::add);
        processor.process(strategy, afterLatestClosed());
        assertTrue(submitted.isEmpty());
        assertTrue(alerts.isActive(7L, TargetAlerts.INSUFFICIENT_DATA));
    }

    @Test
    void latestClosedBarMissingForMoreThanFiveMinutesAlerts() {
        // 最近一根应已收盘的 4h K 线没有入库（行情断线、收盘事件丢失）
        KLine missing = store.closedBars().get(store.closedBars().size() - 1);
        store.remove(missing.getOpenTime());
        processor.process(strategy, missing.getOpenTime() + H4 + 4 * 60_000L);
        assertFalse(alerts.isActive(7L, TargetAlerts.BAR_MISSING), "收盘不到 5 分钟不告警");

        processor.process(strategy, missing.getOpenTime() + H4 + 6 * 60_000L);
        assertTrue(alerts.isActive(7L, TargetAlerts.BAR_MISSING));
        assertEquals(2, submitted.size(), "已经入库的更早 K 线仍然提交");

        store.add(missing);
        processor.process(strategy, afterLatestClosed());
        assertFalse(alerts.isActive(7L, TargetAlerts.BAR_MISSING), "K 线入库后清除告警");
    }

    @Test
    void missingLatestBarIsRefilledFromRestWhenPossible() {
        KLine missing = store.closedBars().get(store.closedBars().size() - 1);
        store.remove(missing.getOpenTime());
        when(rest.fetchKLines(eq("ETHUSDT"), eq(KLineInterval.H4), isNull(), anyLong(), eq(3)))
                .thenReturn(List.of(missing));

        processor.process(strategy, missing.getOpenTime() + H4 + 6 * 60_000L);

        assertFalse(alerts.isActive(7L, TargetAlerts.BAR_MISSING), "REST 补回后不告警");
        assertEquals(1, submitted.size());
        assertEquals(missing.getOpenTime(), submitted.get(0).get(0).barTime());
        assertEquals(missing.getHigh(),
                store.closedBars().get(store.closedBars().size() - 1).getHigh());
    }

    @Test
    void barsOlderThanTheDeterminedRangeAreSkippedAndReported() {
        // 前 1000 根价格不变，之后才开始波动：240 周期要到很晚才确定
        FakeStore flat = new FakeStore();
        Random random = new Random(7);
        BigDecimal price = new BigDecimal("100");
        for (int i = 0; i < 1100; i++) {
            BigDecimal open = price;
            if (i >= 1000) {
                price = price.add(BigDecimal.valueOf(random.nextDouble() * 4 - 1.5));
            }
            BigDecimal high = open.max(price).add(BigDecimal.valueOf(i >= 1000 ? random.nextDouble() * 3 : 0.5));
            BigDecimal low = open.min(price).subtract(BigDecimal.valueOf(i >= 1000 ? random.nextDouble() * 3 : 0.5));
            flat.add(bar(BASE + i * H4, open, high, low, price, true));
        }
        // 处理器取最近 1000 根（下标 100～1099）
        List<KLine> window = flat.closedBars().subList(flat.closedBars().size() - ChannelTargetCalculator.WINDOW_SIZE,
                flat.closedBars().size());
        SeriesResult series = ChannelTargetCalculator.calculateSeries(window);
        assertTrue(series.valid(), series.reason());
        assertTrue(series.determinedFrom() > 700, "determinedFrom=" + series.determinedFrom());
        int windowStart = flat.closedBars().size() - ChannelTargetCalculator.WINDOW_SIZE;

        TargetState state = new TargetState();
        state.setStrategyId(7L);
        state.setLastBarTime(BASE - 50 * H4);     // 上次处理早于整个窗口
        when(states.selectById(7L)).thenReturn(state);
        TargetStrategyProcessor p = new TargetStrategyProcessor(flat, List.of(rest), states, strategies, alerts);
        ReflectionTestUtils.setField(p, "tradeExecutionListener", listener);
        long now = BASE + 1100 * H4 + 60_000L;

        p.process(strategy, now);

        List<TargetBarLevel> levels = submitted.get(0);
        assertEquals(window.size() - series.determinedFrom(), levels.size());
        assertEquals(BASE + (windowStart + series.determinedFrom()) * H4, levels.get(0).barTime());
        assertEquals(series.targets()[series.determinedFrom()], levels.get(0).targetLevel());
        assertTrue(alerts.isActive(7L, TargetAlerts.UNDETERMINED_SKIPPED));
    }

    @Test
    void nothingIsSubmittedWithoutAutoTradeOrWithoutTradingModule() {
        strategy.setAutoTrade(0);
        processor.process(strategy, afterLatestClosed());
        assertTrue(submitted.isEmpty());

        strategy.setAutoTrade(1);
        ReflectionTestUtils.setField(processor, "tradeExecutionListener", null);
        assertDoesNotThrow(() -> processor.process(strategy, afterLatestClosed()));
        assertTrue(submitted.isEmpty());
    }

    @Test
    void barThatTheOrderServiceNeverCompletesIsReportedAfterTenMinutes() {
        TargetState state = new TargetState();     // 订单服务一直没推进 last_bar_time
        state.setStrategyId(7L);
        when(states.selectById(7L)).thenReturn(state);
        long close = BASE + (BARS - 1) * H4 + H4;

        processor.process(strategy, close + 5 * 60_000L);
        assertFalse(alerts.isActive(7L, TargetAlerts.REBALANCE_PENDING));
        processor.process(strategy, close + 11 * 60_000L);
        assertTrue(alerts.isActive(7L, TargetAlerts.REBALANCE_PENDING));

        state.setLastBarTime(BASE + (BARS - 1) * H4);   // 订单服务处理完成
        processor.process(strategy, close + 12 * 60_000L);
        assertFalse(alerts.isActive(7L, TargetAlerts.REBALANCE_PENDING));
        assertEquals(2, submitted.size(), "未处理完成前每次都重新提交，处理完成后不再提交");
    }

    @Test
    void triggerArrivingWhileProcessingIsSkipped() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        duringSubmit = () -> {
            inside.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            Future<?> first = pool.submit(() -> processor.process(strategy, afterLatestClosed()));
            assertTrue(inside.await(10, TimeUnit.SECONDS));
            List<Future<?>> others = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                others.add(pool.submit(() -> processor.process(strategy, afterLatestClosed())));
            }
            // 第一次处理还没结束，后到的触发要直接返回
            for (Future<?> other : others) {
                other.get(10, TimeUnit.SECONDS);
            }
            assertFalse(first.isDone());
            release.countDown();
            first.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertEquals(1, submitted.size());
    }

    @Test
    void nothingIsResubmittedOnceBarTimeHasAdvanced() {
        duringSubmit = () -> {
            TargetState state = new TargetState();
            state.setLastBarTime(submitted.get(0).get(0).barTime());
            when(states.selectById(7L)).thenReturn(state);
        };
        processor.process(strategy, afterLatestClosed());
        processor.process(strategy, afterLatestClosed() + 60_000L);

        assertEquals(1, submitted.size());
    }

    @Test
    void processAllEnabledOnlyHandlesTargetStrategiesAndIgnoresOtherTypes() {
        Strategy signal = new Strategy();
        signal.setId(8L);
        signal.setStrategyType(StrategyType.SIGNAL);
        when(strategies.selectList(any())).thenReturn(List.of(strategy, signal));

        processor.processAllEnabled();

        assertEquals(1, submitted.size());
        verify(strategies).selectList(any());
    }

    // ─── 工具与替身 ───────────────────────────────────────────────

    private static KLine bar(long openTime, BigDecimal open, BigDecimal high, BigDecimal low, boolean closed) {
        return bar(openTime, open, high, low, open, closed);
    }

    private static KLine bar(long openTime, BigDecimal open, BigDecimal high, BigDecimal low,
                             BigDecimal close, boolean closed) {
        return KLine.builder().exchange("binance").symbol("ETHUSDT").interval(KLineInterval.H4)
                .openTime(openTime).closeTime(openTime + H4 - 1)
                .open(open).high(high).low(low).close(close)
                .volume(BigDecimal.ONE).closed(closed).build();
    }

    /** 升序保存的内存 K 线表 */
    static final class FakeStore implements KLineStore {
        final List<KLine> bars = new ArrayList<>();

        void add(KLine kline) {
            bars.removeIf(k -> k.getOpenTime().equals(kline.getOpenTime()));
            bars.add(kline);
            bars.sort((a, b) -> Long.compare(a.getOpenTime(), b.getOpenTime()));
        }

        void remove(long openTime) {
            bars.removeIf(k -> k.getOpenTime() == openTime);
        }

        List<KLine> closedBars() {
            return bars.stream().filter(k -> !Boolean.FALSE.equals(k.getClosed())).collect(Collectors.toList());
        }

        @Override
        public List<KLine> query(String exchange, String symbol, KLineInterval interval,
                                 Long startTime, Long endTime, int limit, boolean ascending) {
            List<KLine> result = new ArrayList<>(bars.stream()
                    .filter(k -> k.getInterval() == interval)
                    .filter(k -> startTime == null || k.getOpenTime() >= startTime)
                    .filter(k -> endTime == null || k.getOpenTime() <= endTime)
                    .collect(Collectors.toList()));
            if (!ascending) {
                // 降序：先截取最新的 limit 根，保持新 → 旧
                java.util.Collections.reverse(result);
                if (limit < result.size()) {
                    result = new ArrayList<>(result.subList(0, limit));
                }
                return result;
            }
            if (limit < result.size()) {
                result = new ArrayList<>(result.subList(result.size() - limit, result.size()));
            }
            return result;
        }

        @Override
        public void save(KLine kline) {
            add(kline);
        }

        @Override
        public void saveBatch(List<KLine> klines) {
            klines.forEach(this::add);
        }

        @Override
        public List<KLine> saveBatchFillingGapsOnly(List<KLine> klines) {
            List<KLine> inserted = new ArrayList<>();
            for (KLine kline : klines) {
                if (bars.stream().noneMatch(k -> k.getOpenTime().equals(kline.getOpenTime()))) {
                    inserted.add(kline);
                }
            }
            inserted.forEach(this::add);
            return inserted;
        }

        @Override
        public KLine getLatest(String exchange, String symbol, KLineInterval interval) {
            List<KLine> list = query(exchange, symbol, interval, null, null, 1, false);
            return list.isEmpty() ? null : list.get(0);
        }
    }
}
