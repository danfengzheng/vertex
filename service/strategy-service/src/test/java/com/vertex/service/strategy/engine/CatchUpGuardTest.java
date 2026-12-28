package com.vertex.service.strategy.engine;

import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.service.quote.service.QuoteBackfillService;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.config.StrategyProperties;
import com.vertex.service.strategy.mapper.SignalMapper;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.notify.CompositeSignalNotifier;
import com.vertex.service.strategy.store.SignalStore;
import com.vertex.service.strategy.target.TargetStrategyProcessor;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.mockito.Mockito.*;

/** 某个用到的周期补数未完成时，信号策略不评估（数据可能有洞） */
class CatchUpGuardTest {

    @Test
    void signalStrategyIsNotEvaluatedWhileAnyUsedIntervalIsCatchingUp() {
        StrategyMapper strategies = mock(StrategyMapper.class);
        IndicatorCalculationEngine indicators = mock(IndicatorCalculationEngine.class);
        QuoteBackfillService backfill = mock(QuoteBackfillService.class);
        StrategyEngineService engine = new StrategyEngineService(strategies, mock(SignalMapper.class),
                mock(SignalStore.class), mock(KLineStore.class), mock(SignalGenerator.class), indicators,
                new StrategyProperties(), mock(TargetStrategyProcessor.class), mock(CompositeSignalNotifier.class));
        ReflectionTestUtils.setField(engine, "backfillService", backfill);
        Strategy s = new Strategy();
        s.setId(1L);
        s.setName("fast");
        s.setExchange("binance");
        s.setSymbol("ETHUSDT");
        s.setInterval(KLineInterval.M5);
        s.setStrategyType(StrategyType.SIGNAL);
        s.setIndicatorConfigs("[{\"indicatorType\":\"RSI\",\"interval\":\"H1\",\"params\":{\"period\":14}}]");
        when(strategies.selectById(1L)).thenReturn(s);
        when(backfill.isCatchingUp("binance", "ETHUSDT", KLineInterval.H1)).thenReturn(true);

        engine.runStrategyNow(1L);
        verifyNoInteractions(indicators);

        when(backfill.isCatchingUp("binance", "ETHUSDT", KLineInterval.H1)).thenReturn(false);
        engine.runStrategyNow(1L);
        verify(indicators).computeAll(any(), any(), any());
    }

    private static <T> T any() {
        return org.mockito.ArgumentMatchers.any();
    }
}
