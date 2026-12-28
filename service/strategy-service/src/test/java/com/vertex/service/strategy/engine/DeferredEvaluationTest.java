package com.vertex.service.strategy.engine;

import com.vertex.api.trading.ITradeExecutionListener;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Signal;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.service.quote.event.KLineCatchUpIdleEvent;
import com.vertex.service.quote.service.QuoteBackfillService;
import com.vertex.service.quote.service.impl.KLineServiceImpl;
import com.vertex.service.quote.source.rest.KLineRestClient;
import com.vertex.service.quote.store.RocksDBKLineStore;
import com.vertex.service.quote.store.RocksDBManager;
import com.vertex.service.strategy.config.StrategyProperties;
import com.vertex.service.strategy.indicator.IndicatorResult;
import com.vertex.service.strategy.mapper.SignalMapper;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.notify.CompositeSignalNotifier;
import com.vertex.service.strategy.store.SignalStore;
import com.vertex.service.strategy.target.TargetStrategyProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 补数期间跳过的评估要在补完后补做一次：真实 RocksDB + 真实补数服务 + 假交易所 */
class DeferredEvaluationTest {

    private static final KLineInterval H1 = KLineInterval.H1;
    private static final KLineInterval H4 = KLineInterval.H4;
    private static final long STEP = H1.getMillis();

    @TempDir Path dir;
    private RocksDBManager manager;
    private RocksDBKLineStore store;
    private QuoteBackfillService backfill;
    private StrategyEngineService engine;
    private final StrategyMapper strategies = mock(StrategyMapper.class);
    private final IndicatorCalculationEngine indicators = mock(IndicatorCalculationEngine.class);
    private final SignalGenerator generator = mock(SignalGenerator.class);
    private final SignalMapper signals = mock(SignalMapper.class);
    private final ITradeExecutionListener trade = mock(ITradeExecutionListener.class);
    private final Exchange exchange = new Exchange();
    private final IndicatorResult result = mock(IndicatorResult.class);

    /** 刚收盘的那根：信号恰好在它上面 */
    private final long bar = Math.floorDiv(System.currentTimeMillis(), STEP) * STEP - STEP;

    private static final class Exchange implements KLineRestClient {
        volatile CountDownLatch gate = new CountDownLatch(0);
        volatile int failures;

        @Override
        public String exchangeCode() {
            return "binance";
        }

        @Override
        public List<KLine> fetchKLines(String symbol, KLineInterval interval,
                                       Long startTime, Long endTime, int limit) {
            try {
                gate.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            if (failures > 0) {
                failures--;
                throw new IllegalStateException("boom");
            }
            long step = interval.getMillis();
            long now = System.currentTimeMillis();
            List<KLine> out = new ArrayList<>();
            for (long t = Math.floorDiv(startTime + step - 1, step) * step;
                 t <= Math.min(endTime, now) && out.size() < limit; t += step) {
                out.add(kline(interval, t, t + step - 1 <= now));
            }
            return out;
        }
    }

    private static KLine kline(KLineInterval interval, long openTime, boolean closed) {
        return KLine.builder().exchange("binance").symbol("ETHUSDT").interval(interval)
                .openTime(openTime).closeTime(openTime + interval.getMillis() - 1)
                .open(BigDecimal.ONE).high(BigDecimal.ONE).low(BigDecimal.ONE).close(BigDecimal.ONE)
                .volume(BigDecimal.ONE).closed(closed).build();
    }

    private Strategy strategy() {
        Strategy s = new Strategy();
        s.setId(1L);
        s.setName("fast");
        s.setExchange("binance");
        s.setSymbol("ETHUSDT");
        s.setInterval(H1);
        s.setEnabled(1);
        s.setDeleted(0);
        s.setAutoTrade(1);
        s.setStrategyType(StrategyType.SIGNAL);
        s.setIndicatorConfigs("[{\"indicatorType\":\"RSI\",\"interval\":\"H4\",\"params\":{\"period\":14}}]");
        return s;
    }

    @BeforeEach
    void setUp() throws Exception {
        manager = new RocksDBManager(dir.toString());
        manager.afterPropertiesSet();
        store = new RocksDBKLineStore(manager);
        // 断线前的数据：缺掉刚收盘的那一根
        for (long t = bar - 50 * STEP; t < bar; t += STEP) {
            store.save(kline(H1, t, true));
        }
        backfill = new QuoteBackfillService(List.of(exchange), new KLineServiceImpl(store,
                mock(com.vertex.service.quote.notify.CompositeNotifier.class), java.util.Optional.empty()), store);
        engine = new StrategyEngineService(strategies, signals, mock(SignalStore.class), store, generator,
                indicators, new StrategyProperties(), mock(TargetStrategyProcessor.class),
                mock(CompositeSignalNotifier.class));
        ReflectionTestUtils.setField(engine, "backfillService", backfill);
        ReflectionTestUtils.setField(engine, "tradeExecutionListener", trade);
        ReflectionTestUtils.setField(backfill, "eventPublisher", (ApplicationEventPublisher) event -> {
            if (event instanceof KLineCatchUpIdleEvent) {
                engine.evaluateDeferred();
            }
        });

        Strategy s = strategy();
        when(strategies.selectList(any())).thenReturn(List.of(s));
        when(strategies.selectById(1L)).thenReturn(s);
        when(indicators.computeAll(any(), any(), any())).thenReturn(List.of(result));
        List<Signal> saved = new ArrayList<>();
        when(signals.insert(any(Signal.class))).thenAnswer(i -> saved.add(i.getArgument(0)) ? 1 : 0);
        when(generator.evaluate(any(), any(), any(), any())).thenAnswer(i -> {
            List<KLine> primary = i.getArgument(3);
            boolean onBar = !primary.isEmpty() && primary.get(primary.size() - 1).getOpenTime() == bar;
            Signal signal = new Signal();
            signal.setStrategyId(1L);
            signal.setSignalType(onBar ? SignalType.BUY : SignalType.NEUTRAL);
            signal.setSignalStrength(onBar ? 100 : 0);
            signal.setPrice(BigDecimal.ONE);
            signal.setSignalTime(bar);
            return signal;
        });
    }

    @AfterEach
    void tearDown() {
        manager.destroy();
    }

    private void closeEvent() {
        engine.processKLineUpdate("binance", "ETHUSDT", H1, List.of(kline(H1, bar, true)));
    }

    private void awaitIdle(KLineInterval interval) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (backfill.isCatchingUp("binance", "ETHUSDT", interval) && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        Thread.sleep(100); // 空闲通知在补数线程上同步执行
    }

    @Test
    void closeArrivingDuringReconnectCatchUpIsEvaluatedExactlyOnceAfterwards() throws Exception {
        exchange.gate = new CountDownLatch(1);
        backfill.requestCatchUp("binance", "ETHUSDT", H1, bar - STEP);
        closeEvent();
        verify(trade, never()).onSignal(any(), any());

        exchange.gate.countDown();
        awaitIdle(H1);
        verify(trade, times(1)).onSignal(any(), any());

        closeEvent(); // 同一根的正常收盘事件后到
        engine.evaluateDeferred();
        verify(trade, times(1)).onSignal(any(), any());
        verify(indicators, times(1)).computeAll(any(), any(), any());
    }

    @Test
    void waitsUntilEveryIntervalIsFilled() {
        Runnable h1 = backfill.hold("binance", "ETHUSDT", H1);
        Runnable h4 = backfill.hold("binance", "ETHUSDT", H4);
        store.save(kline(H1, bar, true));
        closeEvent();

        h1.run();
        verifyNoInteractions(indicators);
        h4.run();
        h4.run(); // 重复解除无副作用
        verify(trade, times(1)).onSignal(any(), any());
    }

    @Test
    void catchUpLongerThanOnePeriodDoesNotEvaluateTheOldBar() {
        Runnable h1 = backfill.hold("binance", "ETHUSDT", H1);
        store.save(kline(H1, bar, true));
        closeEvent();
        ReflectionTestUtils.setField(engine, "clock", (LongSupplier) () -> bar + 2 * STEP + 1);

        h1.run();
        verifyNoInteractions(indicators);
    }

    @Test
    void disabledStrategyIsNotEvaluatedLater() {
        Runnable h1 = backfill.hold("binance", "ETHUSDT", H1);
        store.save(kline(H1, bar, true));
        closeEvent();
        Strategy disabled = strategy();
        disabled.setEnabled(0);
        when(strategies.selectById(1L)).thenReturn(disabled);

        h1.run();
        verifyNoInteractions(indicators);
    }

    @Test
    void deferredEvaluationUsesTheCurrentParameters() {
        Runnable h1 = backfill.hold("binance", "ETHUSDT", H1);
        store.save(kline(H1, bar, true));
        closeEvent();
        Strategy changed = strategy();
        changed.setMinSignalStrength(101);
        when(strategies.selectById(1L)).thenReturn(changed);

        h1.run();
        verify(indicators).computeAll(any(), any(), any());
        verify(trade, never()).onSignal(any(), any());
    }

    @Test
    void failedCatchUpIsEvaluatedAfterTheRetrySucceeds() throws Exception {
        exchange.failures = 1;
        exchange.gate = new CountDownLatch(1);
        backfill.requestCatchUp("binance", "ETHUSDT", H1, bar - STEP);
        closeEvent();
        exchange.gate.countDown();
        Thread.sleep(300);
        assertTrue(backfill.isCatchingUp("binance", "ETHUSDT", H1));
        verifyNoInteractions(indicators);

        backfill.retryFailed();
        awaitIdle(H1);
        verify(trade, times(1)).onSignal(any(), any());
    }

    @Test
    void normalCloseEventRacingTheDeferredEvaluationDoesNotOrderTwice() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        when(indicators.computeAll(any(), any(), any())).thenAnswer(i -> {
            inside.countDown();
            proceed.await(5, TimeUnit.SECONDS);
            return List.of(result);
        });
        Runnable h1 = backfill.hold("binance", "ETHUSDT", H1);
        store.save(kline(H1, bar, true));
        closeEvent();

        Thread deferred = new Thread(h1);
        deferred.start();
        assertTrue(inside.await(5, TimeUnit.SECONDS));
        closeEvent(); // 与补评估同时到达
        proceed.countDown();
        deferred.join(5_000);
        closeEvent();

        verify(trade, times(1)).onSignal(any(), any());
        verify(indicators, times(1)).computeAll(any(), any(), any());
        assertEquals(1, mockingDetails(signals).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("insert")).count());
    }
}
