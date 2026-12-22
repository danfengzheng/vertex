package com.vertex.service.strategy.backtest;

import com.vertex.model.dto.strategy.BacktestConfigDTO;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.*;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.vo.strategy.BacktestResultVO;
import com.vertex.service.quote.source.rest.BinanceFuturesHistoryClient;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.ai.AiAnalysisStore;
import com.vertex.service.strategy.ai.BacktestCacheKey;
import com.vertex.service.strategy.config.StrategyProperties;
import com.vertex.service.strategy.engine.IndicatorCalculationEngine;
import com.vertex.service.strategy.engine.SignalGenerator;
import com.vertex.service.strategy.indicator.IndicatorResult;
import com.vertex.service.strategy.mapper.StrategyMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 用固定信号验证成交价、滑点、手续费、资金费和缓存 key */
class BacktestCostTest {

    private static final long M5 = KLineInterval.M5.getMillis();
    private static final int WARMUP = 400;
    private static final long START = WARMUP * M5;

    private final StrategyMapper strategies = mock(StrategyMapper.class);
    private final KLineStore store = mock(KLineStore.class);
    private final IndicatorCalculationEngine engine = mock(IndicatorCalculationEngine.class);
    private final SignalGenerator signals = mock(SignalGenerator.class);
    private final BinanceFuturesHistoryClient futures = mock(BinanceFuturesHistoryClient.class);
    private final List<KLine> bars = new ArrayList<>();
    private final Map<Long, SignalType> plan = new HashMap<>();
    private final Map<Long, BigDecimal> futuresCloses = new HashMap<>();
    private final TreeMap<Long, BigDecimal> funding = new TreeMap<>();
    private Strategy strategy;
    private BacktestService service;

    @BeforeEach
    void setUp() throws IOException {
        strategy = new Strategy();
        strategy.setId(1L);
        strategy.setName("t");
        strategy.setExchange("binance");
        strategy.setSymbol("ETHUSDT");
        strategy.setInterval(KLineInterval.M5);
        strategy.setIndicatorConfigs("[{\"type\":\"RSI\"}]");
        strategy.setLeverage(2);
        strategy.setPositionRatio(new BigDecimal("0.5"));
        strategy.setFeeRate(new BigDecimal("0.0005"));
        strategy.setExecutionMode(ExecutionMode.LIVE);
        when(strategies.selectById(1L)).thenReturn(strategy);
        when(engine.computeMaxRequired(any(), any())).thenReturn(new HashMap<>(Map.of(KLineInterval.M5, 20)));
        when(engine.computeAll(any(), any(), any())).thenReturn(List.of(
                IndicatorResult.builder().type(IndicatorType.RSI).values(Map.of("rsi", 50.0)).build()));
        when(signals.evaluate(any(), any(), any(), any())).thenAnswer(i -> {
            KLine k = ((List<KLine>) i.getArgument(3)).get(0);
            Signal s = new Signal();
            s.setSignalType(plan.getOrDefault(k.getOpenTime(), SignalType.NEUTRAL));
            s.setSignalStrength(100);
            return s;
        });
        when(store.query(any(), any(), any(), any(), any(), anyInt(), anyBoolean())).thenAnswer(i ->
                (boolean) i.getArgument(6) ? bars : bars.isEmpty() ? List.of() : List.of(bars.get(bars.size() - 1)));
        when(futures.closes(any(), any(), any())).thenReturn(futuresCloses);
        when(futures.fundingRates(any(), anyLong(), anyLong())).thenReturn(funding);
        for (int i = 0; i < WARMUP; i++) bar(1000, 1000, 1000, 1000, 995);
        service = new BacktestService(strategies, store, engine, signals, new StrategyProperties());
        ReflectionTestUtils.setField(service, "futuresHistoryClient", futures);
    }

    @Test
    void shortUsesFuturesPriceSlippageFeesAndFunding() {
        plan.put(bar(1000, 1000, 1000, 1000, 995), SignalType.SELL);
        long second = bar(1000, 1000, 1000, 1000, 996);
        bar(1000, 1000, 1000, 1000, 995);
        plan.put(bar(990, 990, 980, 980, 976), SignalType.BUY);
        // 恰好在开仓成交时刻的结算不计；第三根的结算计入，空头收取正费率
        funding.put(second, new BigDecimal("0.01"));
        funding.put(second + M5, new BigDecimal("0.001"));

        BacktestResultVO r = service.runBacktest(config());
        BacktestResultVO.TradeRecord t = r.getTrades().get(0);
        assertEquals("FUTURES", r.getPriceSource());
        money("994.801", t.getEntryPrice());
        money("976.1952", t.getExitPrice());
        // 5000 × (1-0.0005) × 2 × 0.98 / 1000
        money("9.7951", t.getQuantity());
        double qty = 9.7951, fee = qty * (994.801 + 976.1952) * 0.0005, fund = -qty * 996 * 0.001;
        assertEquals(fee, t.getFee().doubleValue(), 1e-3);
        assertEquals(fund, t.getFunding().doubleValue(), 1e-2);
        assertEquals(qty * (994.801 - 976.1952) - fee - fund, t.getProfit().doubleValue(), 2e-2);
        profitsAddUp(r);
    }

    @Test
    void stopGapFillsAtOpen() {
        strategy.setStopLossPct(new BigDecimal("2"));
        plan.put(bar(1000, 1000, 1000, 1000, 1000), SignalType.BUY);
        bar(950, 960, 940, 955, 955);
        BacktestResultVO r = service.runBacktest(config());
        assertEquals("STOP_LOSS", r.getTrades().get(0).getExitReason());
        money("949.81", r.getTrades().get(0).getExitPrice());
        profitsAddUp(r);
    }

    @Test
    void stagedTakeProfitSplitsFeesWithoutLosingAny() {
        strategy.setTakeProfitPct1(new BigDecimal("1"));
        strategy.setTakeProfitSize1(new BigDecimal("50"));
        strategy.setTakeProfitPct2(new BigDecimal("2"));
        strategy.setTakeProfitSize2(new BigDecimal("50"));
        plan.put(bar(1000, 1000, 1000, 1000, 1000), SignalType.BUY);
        long second = bar(1000, 1005, 1000, 1005, 1005);
        funding.put(second + M5, new BigDecimal("0.001"));
        bar(1005, 1012, 1005, 1011, 1011);
        bar(1011, 1022, 1011, 1021, 1021);
        BacktestResultVO r = service.runBacktest(config());
        assertEquals(List.of("TAKE_PROFIT_1", "TAKE_PROFIT_2"),
                r.getTrades().stream().map(BacktestResultVO.TradeRecord::getExitReason).toList());
        assertEquals(r.getTrades().get(0).getFunding().doubleValue(), r.getTrades().get(1).getFunding().doubleValue(), 1e-3);
        assertTrue(r.getTotalFunding().signum() > 0);
        profitsAddUp(r);
    }

    @Test
    void openPositionAtEndIsClosedWithCosts() {
        plan.put(bar(1000, 1000, 1000, 1000, 995), SignalType.BUY);
        bar(1000, 1010, 1000, 1010, 1004);
        BacktestResultVO r = service.runBacktest(config());
        assertEquals("END_OF_BACKTEST", r.getTrades().get(0).getExitReason());
        money("1003.7992", r.getTrades().get(0).getExitPrice());
        profitsAddUp(r);
    }

    @Test
    void fallsBackToSpotWhenFuturesUnavailableAndDoesNotReuseThatResult() throws IOException {
        when(futures.closes(any(), any(), any())).thenThrow(new IOException("HTTP 451"));
        AiAnalysisStore cache = mock(AiAnalysisStore.class);
        ReflectionTestUtils.setField(service, "aiAnalysisStore", cache);
        plan.put(bar(1000, 1000, 1000, 1000, 995), SignalType.BUY);
        bar(1000, 1000, 1000, 1000, 995);
        BacktestResultVO r = service.runBacktest(config());
        assertEquals("SPOT_FALLBACK", r.getPriceSource());
        money("1000.2", r.getTrades().get(0).getEntryPrice());
        when(cache.getBacktestResult(any())).thenReturn(r);
        service.runBacktest(config());
        verify(cache, times(2)).saveBacktestResult(any(), any());
    }

    @Test
    void spotStrategyNeverLoadsFutures() {
        strategy.setLeverage(1);
        bar(1000, 1000, 1000, 1000, 995);
        assertEquals("SPOT", service.runBacktest(config()).getPriceSource());
        verifyNoInteractions(futures);
    }

    @Test
    void defaultsComeFromStrategyAndExplicitValuesWin() {
        BacktestConfigDTO c = config();
        BacktestService.applyDefaults(c, strategy);
        money("0.5", c.getPositionRatio());
        money("0.0005", c.getFeeRate());
        money("0.0002", c.getSlippageRate());
        c.setPositionRatio(new BigDecimal("0.29"));
        BacktestService.applyDefaults(c, strategy);
        money("0.29", c.getPositionRatio());
    }

    @Test
    void cacheKeyChangesWithNewBarAndSlippage() {
        BacktestConfigDTO c = config();
        BacktestService.applyDefaults(c, strategy);
        String key = BacktestCacheKey.compute(strategy, c, "1:1000");
        assertEquals(key, BacktestCacheKey.compute(strategy, c, "1:1000"));
        assertNotEquals(key, BacktestCacheKey.compute(strategy, c, "2:1000"));
        c.setSlippageRate(new BigDecimal("0.0005"));
        assertNotEquals(key, BacktestCacheKey.compute(strategy, c, "1:1000"));
    }

    private static void profitsAddUp(BacktestResultVO r) {
        double sum = r.getTrades().stream().mapToDouble(t -> t.getProfit().doubleValue()).sum();
        assertEquals(sum, r.getTotalProfit().doubleValue(), 0.03);
    }

    private static void money(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual.setScale(8, RoundingMode.HALF_UP)), () -> expected + " != " + actual);
    }

    private long bar(double o, double h, double l, double c, double futuresClose) {
        long t = bars.size() * M5;
        bars.add(KLine.builder().exchange("binance").symbol("ETHUSDT").interval(KLineInterval.M5).openTime(t)
                .closeTime(t + M5 - 1).open(BigDecimal.valueOf(o)).high(BigDecimal.valueOf(h)).low(BigDecimal.valueOf(l))
                .close(BigDecimal.valueOf(c)).volume(BigDecimal.ONE).closed(true).build());
        futuresCloses.put(t, BigDecimal.valueOf(futuresClose));
        return t;
    }

    private BacktestConfigDTO config() {
        BacktestConfigDTO c = new BacktestConfigDTO();
        c.setStrategyId(1L);
        c.setStartTime(START);
        c.setEndTime(bars.size() * M5);
        return c;
    }
}
