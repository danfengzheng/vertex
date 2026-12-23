package com.vertex.service.strategy.engine;

import com.vertex.model.dto.strategy.BacktestConfigDTO;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.common.core.exception.BizException;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.backtest.BacktestService;
import com.vertex.service.strategy.config.StrategyProperties;
import com.vertex.service.strategy.mapper.SignalMapper;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.notify.CompositeSignalNotifier;
import com.vertex.service.strategy.store.SignalStore;
import com.vertex.service.strategy.target.TargetStrategyProcessor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** TARGET 走单独分支；SIGNAL 策略的流程不变 */
class TargetEngineBranchTest {

    private final StrategyMapper strategies = mock(StrategyMapper.class);
    private final SignalMapper signals = mock(SignalMapper.class);
    private final SignalStore signalStore = mock(SignalStore.class);
    private final KLineStore klineStore = mock(KLineStore.class);
    private final SignalGenerator signalGenerator = mock(SignalGenerator.class);
    private final IndicatorCalculationEngine indicatorEngine = mock(IndicatorCalculationEngine.class);
    private final TargetStrategyProcessor targetProcessor = mock(TargetStrategyProcessor.class);
    private final StrategyEngineService engine = new StrategyEngineService(strategies, signals, signalStore,
            klineStore, signalGenerator, indicatorEngine, new StrategyProperties(), targetProcessor,
            mock(CompositeSignalNotifier.class));

    private static Strategy strategy(StrategyType type) {
        Strategy strategy = new Strategy();
        strategy.setId(type == StrategyType.TARGET ? 7L : 8L);
        strategy.setName(type == StrategyType.TARGET ? "slow" : "fast");
        strategy.setExchange("binance");
        strategy.setSymbol("ETHUSDT");
        strategy.setInterval(type == StrategyType.TARGET ? KLineInterval.H4 : KLineInterval.M5);
        strategy.setStrategyType(type);
        strategy.setIndicatorConfigs(type == StrategyType.TARGET
                ? "[]" : "[{\"indicatorType\":\"RSI\",\"params\":{\"period\":14}}]");
        strategy.setAutoTrade(1);
        return strategy;
    }

    private static List<KLine> closedBar(KLineInterval interval) {
        return List.of(KLine.builder().exchange("binance").symbol("ETHUSDT").interval(interval)
                .openTime(0L).closeTime(interval.getMillis() - 1)
                .open(BigDecimal.ONE).high(BigDecimal.ONE).low(BigDecimal.ONE).close(BigDecimal.ONE)
                .closed(true).build());
    }

    @Test
    void klineCloseForTargetStrategyOnlyRunsTheTargetProcessor() {
        Strategy target = strategy(StrategyType.TARGET);
        when(strategies.selectList(any())).thenReturn(List.of(target));

        engine.processKLineUpdate("binance", "ETHUSDT", KLineInterval.H4, closedBar(KLineInterval.H4));

        verify(targetProcessor).process(target);
        verifyNoInteractions(indicatorEngine, signalGenerator, signals, signalStore);
    }

    @Test
    void manualRunOfTargetStrategyOnlyRunsTheTargetProcessor() {
        Strategy target = strategy(StrategyType.TARGET);
        when(strategies.selectById(7L)).thenReturn(target);

        engine.runStrategyNow(7L);

        verify(targetProcessor).process(target);
        verifyNoInteractions(indicatorEngine, signalGenerator, signals, signalStore);
    }

    @Test
    void signalStrategyStillGoesThroughIndicatorsAndNeverThroughTheTargetProcessor() {
        Strategy signal = strategy(StrategyType.SIGNAL);
        when(strategies.selectList(any())).thenReturn(List.of(signal));
        when(indicatorEngine.computeAll(any(), any(), any())).thenReturn(List.of());

        engine.processKLineUpdate("binance", "ETHUSDT", KLineInterval.M5, closedBar(KLineInterval.M5));

        verify(indicatorEngine).computeAll(eq(signal), any(), any());
        verifyNoInteractions(targetProcessor);
    }

    @Test
    void legacyBacktestRejectsTargetStrategyAndPointsToTheTargetEndpoint() {
        when(strategies.selectById(7L)).thenReturn(strategy(StrategyType.TARGET));
        BacktestService backtest = new BacktestService(strategies, klineStore, indicatorEngine, signalGenerator,
                new StrategyProperties());
        BacktestConfigDTO config = new BacktestConfigDTO();
        config.setStrategyId(7L);

        BizException error = assertThrows(BizException.class, () -> backtest.runBacktest(config));
        assertTrue(error.getMessage().contains("/admin/backtest/target"), error.getMessage());
        verifyNoInteractions(indicatorEngine);

        // 指标策略不受影响：仍然走到指标数据量的计算（这里没有 K 线数据，随后因数据不足报错）
        when(strategies.selectById(7L)).thenReturn(strategy(StrategyType.SIGNAL));
        when(indicatorEngine.computeMaxRequired(any(), any())).thenReturn(java.util.Map.of(KLineInterval.M5, 20));
        config.setStartTime(0L);
        config.setEndTime(KLineInterval.M5.getMillis() * 100);
        BizException insufficient = assertThrows(BizException.class, () -> backtest.runBacktest(config));
        assertFalse(insufficient.getMessage().contains("TARGET"), insufficient.getMessage());
        verify(indicatorEngine).computeMaxRequired(any(), any());
    }
}
