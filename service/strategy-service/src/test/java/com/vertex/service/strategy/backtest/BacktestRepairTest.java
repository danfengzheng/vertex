package com.vertex.service.strategy.backtest;

import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.strategy.BacktestConfigDTO;
import com.vertex.model.dto.strategy.TargetBacktestConfigDTO;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Signal;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.vo.strategy.TargetBacktestResultVO;
import com.vertex.service.quote.service.QuoteBackfillService;
import com.vertex.service.quote.service.impl.KLineServiceImpl;
import com.vertex.service.quote.source.rest.KLineFetchException;
import com.vertex.service.quote.source.rest.KLineRestClient;
import com.vertex.service.quote.store.RocksDBKLineStore;
import com.vertex.service.quote.store.RocksDBManager;
import com.vertex.service.strategy.ai.AiAnalysisStore;
import com.vertex.service.strategy.config.StrategyProperties;
import com.vertex.service.strategy.engine.IndicatorCalculationEngine;
import com.vertex.service.strategy.engine.SignalGenerator;
import com.vertex.service.strategy.indicator.IndicatorResult;
import com.vertex.service.strategy.mapper.StrategyMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.ReflectionUtils;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 库里留着停机时的未收盘半根或缺口时，回测前自动从交易所补齐 */
class BacktestRepairTest {

    private static final long M5 = KLineInterval.M5.getMillis();
    private static final long H4 = KLineInterval.H4.getMillis();
    private static final long START = (System.currentTimeMillis() / H4 - 600) * H4;
    private static final long END = START + 12 * H4;

    @TempDir Path dir;
    private RocksDBManager manager;
    private RocksDBKLineStore store;
    private final Map<KLineInterval, TreeMap<Long, KLine>> truth = new HashMap<>();
    private final List<String> requests = new ArrayList<>();
    private boolean offline;
    private QuoteBackfillService backfill;

    private final KLineRestClient exchange = new KLineRestClient() {
        @Override
        public String exchangeCode() {
            return "binance";
        }

        @Override
        public List<KLine> fetchKLines(String symbol, KLineInterval interval, Long from, Long to, int limit) {
            requests.add(interval.getCode() + ":" + from + "-" + to);
            if (offline) {
                throw new KLineFetchException("offline", 0);
            }
            return truth.get(interval).subMap(from, true, to, true).values().stream()
                    .limit(limit).map(BacktestRepairTest::copy).toList();
        }
    };

    @BeforeEach
    void setUp() throws Exception {
        manager = new RocksDBManager(dir.toString());
        manager.afterPropertiesSet();
        store = new RocksDBKLineStore(manager);
        backfill = new QuoteBackfillService(List.of(exchange), mock(KLineServiceImpl.class), store);
        TreeMap<Long, KLine> h4 = new TreeMap<>();
        for (long t = START - 1000 * H4; t < END; t += H4) {
            boolean breakout = t == START - 300 * H4;
            h4.put(t, bar(KLineInterval.H4, t, breakout ? 8 : 7, breakout ? 12 : 10, breakout ? 6 : 5,
                    breakout ? 11 : 7));
        }
        TreeMap<Long, KLine> m5 = new TreeMap<>();
        for (long t = START - 200 * M5; t < END; t += M5) {
            double p = 100 + (t / M5) % 7;
            m5.put(t, bar(KLineInterval.M5, t, p, p + 2, p - 2, p + 1));
        }
        truth.put(KLineInterval.H4, h4);
        truth.put(KLineInterval.M5, m5);
        truth.values().forEach(m -> m.values().forEach(k -> store.save(copy(k))));
    }

    @AfterEach
    void tearDown() {
        manager.destroy();
    }

    @Test
    void completeDataSendsNoRequest() {
        targetRun();
        assertEquals(List.of(), requests);
    }

    @Test
    void oneStaleBarOfEachIntervalIsRefetched() {
        TargetBacktestResultVO expected = targetRun();
        halve(KLineInterval.H4, START + 3 * H4);
        halve(KLineInterval.M5, START + 17 * M5);

        TargetBacktestResultVO actual = targetRun();

        assertEquals(expected.getFinalCapital(), actual.getFinalCapital());
        assertEquals(expected.getMaxDrawdown(), actual.getMaxDrawdown());
        assertEquals(0, actual.getFilledBars());
        assertRestored(KLineInterval.H4, START + 3 * H4);
        assertRestored(KLineInterval.M5, START + 17 * M5);
        assertEquals(2, requests.size(), requests.toString());
    }

    @Test
    void severalStaleBarsAndGapsAreRepairedWithMergedRequests() {
        TargetBacktestResultVO expected = targetRun();
        halve(KLineInterval.H4, START - 500 * H4);
        halve(KLineInterval.H4, START - 400 * H4);
        delete(KLineInterval.H4, START + 2 * H4);
        halve(KLineInterval.M5, START - M5);
        for (int i = 100; i < 200; i++) delete(KLineInterval.M5, START + i * M5);
        halve(KLineInterval.M5, END - M5);

        TargetBacktestResultVO actual = targetRun();

        assertEquals(expected.getFinalCapital(), actual.getFinalCapital());
        assertEquals(0, actual.getFilledBars());
        assertRestored(KLineInterval.H4, START - 500 * H4);
        assertRestored(KLineInterval.M5, END - M5);
        // 1000 根以内的坏数据合并成一次请求
        assertEquals(2, requests.size(), requests.toString());
    }

    @Test
    void failedRepairExplainsWhichBarAndWhatToDo() {
        halve(KLineInterval.H4, START + 3 * H4);
        offline = true;
        String message = assertThrows(BizException.class, this::targetRun).getMessage();
        assertTrue(message.contains("4h") && message.contains("未收盘") && message.contains(utc(START + 3 * H4))
                && message.contains("历史补全"), message);

        offline = false;
        targetRun();
        offline = true;
        halve(KLineInterval.M5, START + 17 * M5);
        message = assertThrows(BizException.class, this::targetRun).getMessage();
        assertTrue(message.contains("5m") && message.contains("未收盘") && message.contains(utc(START + 17 * M5))
                && message.contains("历史补全"), message);
    }

    @Test
    void signalBacktestRepairsBeforeSimulatingAndDoesNotCacheWhenItCannot() {
        AiAnalysisStore cache = mock(AiAnalysisStore.class);
        BacktestService service = signalService(cache);
        halve(KLineInterval.M5, START + 17 * M5);

        offline = true;
        service.runBacktest(signalConfig());
        verify(cache, never()).saveBacktestResult(any(), any());

        offline = false;
        service.runBacktest(signalConfig());
        assertRestored(KLineInterval.M5, START + 17 * M5);
        verify(cache).saveBacktestResult(any(), any());
    }

    // ─── 辅助 ─────────────────────────────────────────────

    private TargetBacktestResultVO targetRun() {
        TargetBacktestService service = new TargetBacktestService(store, null, null);
        inject(service);
        TargetBacktestConfigDTO c = new TargetBacktestConfigDTO();
        c.setExchange("binance");
        c.setSymbol("ETHUSDT");
        c.setStartTime(START);
        c.setEndTime(END);
        c.setPositionRatio(new BigDecimal("0.5"));
        c.setLeverage(2);
        return service.runTargetBacktest(c);
    }

    private void inject(Object service) {
        if (ReflectionUtils.findField(service.getClass(), "backfillService") != null) {
            ReflectionTestUtils.setField(service, "backfillService", backfill);
        }
    }

    private BacktestService signalService(AiAnalysisStore cache) {
        Strategy s = new Strategy();
        s.setId(1L);
        s.setName("t");
        s.setExchange("binance");
        s.setSymbol("ETHUSDT");
        s.setInterval(KLineInterval.M5);
        s.setIndicatorConfigs("[{\"type\":\"RSI\"}]");
        StrategyMapper mapper = mock(StrategyMapper.class);
        when(mapper.selectById(1L)).thenReturn(s);
        IndicatorCalculationEngine engine = mock(IndicatorCalculationEngine.class);
        when(engine.computeMaxRequired(any(), any())).thenReturn(new HashMap<>(Map.of(KLineInterval.M5, 20)));
        when(engine.computeAll(any(), any(), any())).thenReturn(List.of(mock(IndicatorResult.class)));
        SignalGenerator signals = mock(SignalGenerator.class);
        Signal neutral = new Signal();
        neutral.setSignalType(SignalType.NEUTRAL);
        when(signals.evaluate(any(), any(), any(), any())).thenReturn(neutral);
        BacktestService service = new BacktestService(mapper, store, engine, signals, new StrategyProperties());
        ReflectionTestUtils.setField(service, "aiAnalysisStore", cache);
        inject(service);
        return service;
    }

    private static BacktestConfigDTO signalConfig() {
        BacktestConfigDTO c = new BacktestConfigDTO();
        c.setStrategyId(1L);
        c.setStartTime(START);
        c.setEndTime(START + 100 * M5);
        c.setInitialCapital(new BigDecimal("10000"));
        return c;
    }

    private void halve(KLineInterval interval, long openTime) {
        KLine k = copy(truth.get(interval).get(openTime));
        k.setHigh(k.getOpen());
        k.setLow(k.getOpen());
        k.setClose(k.getOpen());
        k.setClosed(false);
        store.save(k);
    }

    private void delete(KLineInterval interval, long openTime) {
        try {
            manager.delete("binance:ETHUSDT:" + interval.getCode() + ":" + String.format("%019d", openTime));
        } catch (org.rocksdb.RocksDBException e) {
            throw new IllegalStateException(e);
        }
    }

    private void assertRestored(KLineInterval interval, long openTime) {
        KLine stored = store.query("binance", "ETHUSDT", interval, openTime, openTime, 1, true).get(0);
        KLine expected = truth.get(interval).get(openTime);
        assertEquals(Boolean.TRUE, stored.getClosed());
        assertEquals(0, expected.getHigh().compareTo(stored.getHigh()));
        assertEquals(0, expected.getClose().compareTo(stored.getClose()));
    }

    private static String utc(long time) {
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC)
                .format(Instant.ofEpochMilli(time));
    }

    private static KLine bar(KLineInterval interval, long t, double open, double high, double low, double close) {
        return KLine.builder().exchange("binance").symbol("ETHUSDT").interval(interval)
                .openTime(t).closeTime(t + interval.getMillis() - 1)
                .open(BigDecimal.valueOf(open)).high(BigDecimal.valueOf(high))
                .low(BigDecimal.valueOf(low)).close(BigDecimal.valueOf(close))
                .volume(BigDecimal.ONE).closed(true).build();
    }

    private static KLine copy(KLine k) {
        return KLine.builder().exchange(k.getExchange()).symbol(k.getSymbol()).interval(k.getInterval())
                .openTime(k.getOpenTime()).closeTime(k.getCloseTime()).open(k.getOpen()).high(k.getHigh())
                .low(k.getLow()).close(k.getClose()).volume(k.getVolume()).closed(k.getClosed()).build();
    }
}
