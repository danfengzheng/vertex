package com.vertex.service.strategy.service;

import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.IndicatorType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.service.quote.service.QuoteBackfillService;
import com.vertex.service.quote.service.impl.KLineServiceImpl;
import com.vertex.service.quote.source.QuoteDataSource;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.config.StrategyProperties;
import com.vertex.service.strategy.config.StrategyStartupRecovery;
import com.vertex.service.strategy.indicator.IndicatorRegistry;
import com.vertex.service.strategy.indicator.TechnicalIndicator;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.target.TargetStrategyProcessor;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/** 要预热的周期在订阅之前就标记为“补数中”，任何路径都不留下永久标记 */
class WarmupHoldTest {

    private final QuoteBackfillService backfill = spy(new QuoteBackfillService(
            List.of(), mock(KLineServiceImpl.class), mock(KLineStore.class)));
    private final QuoteDataSource source = mock(QuoteDataSource.class);
    private final Strategy strategy = strategy();

    private static Strategy strategy() {
        Strategy s = new Strategy();
        s.setId(1L);
        s.setName("fast");
        s.setExchange("binance");
        s.setSymbol("ETHUSDT");
        s.setInterval(KLineInterval.M5);
        s.setStrategyType(StrategyType.SIGNAL);
        s.setIndicatorConfigs("[{\"indicatorType\":\"RSI\",\"params\":{}},"
                + "{\"indicatorType\":\"RSI\",\"interval\":\"H1\",\"params\":{}}]");
        return s;
    }

    private StrategyDataWarmupService warmupService() {
        IndicatorRegistry registry = mock(IndicatorRegistry.class);
        TechnicalIndicator indicator = mock(TechnicalIndicator.class);
        when(indicator.requiredDataPoints(any())).thenReturn(20);
        when(registry.get(IndicatorType.RSI)).thenReturn(indicator);
        return new StrategyDataWarmupService(mock(KLineStore.class), registry, List.of(),
                new StrategyProperties(), backfill);
    }

    private boolean marked(KLineInterval interval) {
        return backfill.isCatchingUp("binance", "ETHUSDT", interval);
    }

    private StrategyStartupRecovery recovery(StrategyDataWarmupService warmup) {
        StrategyMapper mapper = mock(StrategyMapper.class);
        when(mapper.selectList(any())).thenReturn(List.of(strategy));
        when(source.exchangeCode()).thenReturn("binance");
        when(source.isConnected()).thenReturn(true);
        when(source.getSubscriptions()).thenReturn(List.of());
        return new StrategyStartupRecovery(mapper, List.of(source), warmup, mock(TargetStrategyProcessor.class));
    }

    @Test
    void allIntervalsAreMarkedBeforeSubscribingAndReleasedOneByOne() {
        List<String> seen = new ArrayList<>();
        doAnswer(i -> {
            seen.add("subscribe " + marked(KLineInterval.M5) + " " + marked(KLineInterval.H1));
            return null;
        }).when(source).subscribe(any(), any());
        doAnswer(i -> {
            KLineInterval iv = i.getArgument(2);
            KLineInterval other = iv == KLineInterval.M5 ? KLineInterval.H1 : KLineInterval.M5;
            assertTrue(marked(iv));
            seen.add("fill other=" + marked(other));
            return 0;
        }).when(backfill).catchUp(any(), any(), any(), anyLong());
        StrategyStartupRecovery recovery = recovery(warmupService());
        recovery.setWarmupExecutor(Runnable::run);

        recovery.recoverSubscriptions();

        assertEquals(List.of("subscribe true true", "subscribe true true", "fill other=true", "fill other=false"), seen);
        assertFalse(marked(KLineInterval.M5));
        assertFalse(marked(KLineInterval.H1));
    }

    @Test
    void oneFailingIntervalDoesNotStopTheOthersOrKeepItsMark() {
        doThrow(new IllegalStateException("boom")).when(backfill).catchUp(any(), any(), any(), anyLong());

        warmupService().warmup(strategy);

        verify(backfill, times(2)).catchUp(any(), any(), any(), anyLong());
        assertFalse(marked(KLineInterval.M5));
        assertFalse(marked(KLineInterval.H1));
    }

    @Test
    void marksAreReleasedWhenWarmupCannotStart() {
        StrategyStartupRecovery recovery = recovery(warmupService());
        recovery.setWarmupExecutor(task -> {
            throw new RejectedExecutionException();
        });

        assertThrows(RejectedExecutionException.class, recovery::recoverSubscriptions);

        assertFalse(marked(KLineInterval.M5));
        assertFalse(marked(KLineInterval.H1));
    }

    @Test
    void marksAreReleasedWhenWarmupThrowsAnError() {
        doThrow(new AssertionError("fatal")).when(backfill).catchUp(any(), any(), any(), anyLong());
        StrategyStartupRecovery recovery = recovery(warmupService());
        recovery.setWarmupExecutor(Runnable::run);

        assertThrows(AssertionError.class, recovery::recoverSubscriptions);

        assertFalse(marked(KLineInterval.M5));
        assertFalse(marked(KLineInterval.H1));
    }
}
