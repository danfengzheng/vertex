package com.vertex.service.strategy.backtest;

import com.vertex.model.dto.strategy.BacktestConfigDTO;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.*;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.service.quote.source.rest.BinanceFuturesHistoryClient;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.ai.AiAnalysisStore;
import com.vertex.service.strategy.config.StrategyProperties;
import com.vertex.service.strategy.engine.IndicatorCalculationEngine;
import com.vertex.service.strategy.engine.SignalGenerator;
import com.vertex.service.strategy.indicator.IndicatorResult;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.mapper.StrategyTpMapper;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 固定信号、固定 K 线的回测脚手架：现货 K 线与合约 K 线分别指定 */
class BacktestTestKit {

    static final long M5 = KLineInterval.M5.getMillis();
    private static final int WARMUP = 400;
    static final long START = WARMUP * M5;

    final StrategyMapper strategies = mock(StrategyMapper.class);
    final KLineStore store = mock(KLineStore.class);
    final IndicatorCalculationEngine engine = mock(IndicatorCalculationEngine.class);
    final SignalGenerator signals = mock(SignalGenerator.class);
    final BinanceFuturesHistoryClient futures = mock(BinanceFuturesHistoryClient.class);
    final List<KLine> bars = new ArrayList<>();
    final Map<Long, SignalType> plan = new HashMap<>();
    final Map<Long, BigDecimal> futuresCloses = new HashMap<>();
    /** 合约 K 线高低价；默认按现货高低价平移价差 */
    final Map<Long, KLine> futuresBars = new HashMap<>();
    final StrategyTpMapper switches = mock(StrategyTpMapper.class);
    final TreeMap<Long, BigDecimal> funding = new TreeMap<>();
    final Strategy strategy = new Strategy();
    final BacktestService service;

    @SuppressWarnings("unchecked")
    BacktestTestKit() {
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
        try {
            when(futures.closes(any(), any(), any())).thenReturn(futuresCloses);
            when(futures.fundingRates(any(), anyLong(), anyLong())).thenReturn(funding);
            when(futures.bars(any(), any(), any())).thenReturn(futuresBars);
            when(futures.tickSize(any())).thenReturn(new BigDecimal("0.1"));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        for (int i = 0; i < WARMUP; i++) bar(1000, 1000, 1000, 1000, 1000);
        service = new BacktestService(strategies, store, engine, signals, new StrategyProperties());
        ReflectionTestUtils.setField(service, "futuresHistoryClient", futures);
        ReflectionTestUtils.setField(service, "tpSwitchMapper", switches);
    }

    long bar(double open, double high, double low, double close, double futuresClose) {
        long time = bars.size() * M5;
        KLine k = new KLine();
        k.setExchange("binance");
        k.setSymbol("ETHUSDT");
        k.setInterval(KLineInterval.M5);
        k.setOpenTime(time);
        k.setCloseTime(time + M5 - 1);
        k.setOpen(BigDecimal.valueOf(open));
        k.setHigh(BigDecimal.valueOf(high));
        k.setLow(BigDecimal.valueOf(low));
        k.setClose(BigDecimal.valueOf(close));
        k.setVolume(BigDecimal.ONE);
        k.setClosed(true);
        bars.add(k);
        futuresCloses.put(time, BigDecimal.valueOf(futuresClose));
        double basis = futuresClose - close;
        futuresRange(time, high + basis, low + basis);
        return time;
    }

    void futuresRange(long time, double high, double low) {
        KLine k = new KLine();
        k.setOpenTime(time);
        k.setHigh(BigDecimal.valueOf(high));
        k.setLow(BigDecimal.valueOf(low));
        k.setClose(futuresCloses.get(time));
        futuresBars.put(time, k);
    }

    void switchOn(String makerFeeRate) {
        StrategyTp row = new StrategyTp();
        row.setStrategyId(1L);
        row.setEnabled(1);
        row.setMakerFeeRate(makerFeeRate == null ? null : new BigDecimal(makerFeeRate));
        when(switches.selectById(1L)).thenReturn(row);
    }

    AiAnalysisStore useCache() {
        AiAnalysisStore cache = mock(AiAnalysisStore.class);
        ReflectionTestUtils.setField(service, "aiAnalysisStore", cache);
        return cache;
    }

    BacktestConfigDTO config() {
        BacktestConfigDTO c = new BacktestConfigDTO();
        c.setStrategyId(1L);
        c.setStartTime(START);
        c.setEndTime(bars.size() * M5);
        c.setInitialCapital(new BigDecimal("10000"));
        return c;
    }
}
