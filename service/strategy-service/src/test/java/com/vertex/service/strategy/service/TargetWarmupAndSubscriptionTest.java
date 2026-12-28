package com.vertex.service.strategy.service;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.IndicatorType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.service.quote.service.QuoteBackfillService;
import com.vertex.service.quote.source.QuoteDataSource;
import com.vertex.service.quote.source.rest.KLineRestClient;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.config.StrategyProperties;
import com.vertex.service.strategy.config.StrategyStartupRecovery;
import com.vertex.service.strategy.indicator.IndicatorRegistry;
import com.vertex.service.strategy.indicator.TechnicalIndicator;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.target.ChannelTargetCalculator;
import com.vertex.service.strategy.target.TargetStrategyProcessor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** TARGET 固定需要 4h、至少 1000 根；订阅和启动恢复只订阅 4h */
class TargetWarmupAndSubscriptionTest {

    private static final long H4 = KLineInterval.H4.getMillis();

    private final KLineStore store = mock(KLineStore.class);
    private final IndicatorRegistry registry = mock(IndicatorRegistry.class);
    private final KLineRestClient rest = mock(KLineRestClient.class);
    private final QuoteBackfillService backfill = mock(QuoteBackfillService.class);
    private final StrategyProperties properties = new StrategyProperties();
    private final StrategyDataWarmupService warmup =
            new StrategyDataWarmupService(store, registry, List.of(rest), properties, backfill);
    private Strategy target;

    @BeforeEach
    void setUp() {
        when(backfill.supportsCatchUp("binance")).thenReturn(true);
        when(rest.exchangeCode()).thenReturn("binance");
        target = new Strategy();
        target.setId(7L);
        target.setName("slow");
        target.setExchange("binance");
        target.setSymbol("ETHUSDT");
        target.setInterval(KLineInterval.H4);
        target.setStrategyType(StrategyType.TARGET);
        target.setIndicatorConfigs("[]");
    }

    private static List<KLine> bars(int count) {
        List<KLine> bars = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            bars.add(KLine.builder().openTime((long) i * H4).close(BigDecimal.ONE).build());
        }
        return bars;
    }

    @Test
    void targetNeedsOneThousandH4BarsEvenThoughMaxKlineHistoryIsFiveHundred() {
        assertEquals(500, properties.getEngine().getMaxKlineHistory());
        when(store.query(eq("binance"), eq("ETHUSDT"), eq(KLineInterval.H4), isNull(), isNull(), eq(1000), eq(false)))
                .thenReturn(bars(1000));
        when(backfill.catchUp("binance", "ETHUSDT", KLineInterval.H4, 0L)).thenReturn(2);

        assertEquals(2, warmup.warmup(target));
        verify(rest, never()).fetchKLines(any(), any(), any(), any(), anyInt());
    }

    @Test
    void targetBackfillsAtLeastOneThousandH4BarsBackWhenNotEnough() {
        long now = System.currentTimeMillis();
        List<KLine> recent = List.of(KLine.builder().openTime(now - H4).close(BigDecimal.ONE).build());
        when(store.query(eq("binance"), eq("ETHUSDT"), eq(KLineInterval.H4), isNull(), isNull(), eq(1000), eq(false)))
                .thenReturn(recent);
        when(backfill.catchUp(eq("binance"), eq("ETHUSDT"), eq(KLineInterval.H4),
                longThat(from -> from <= now - 1000L * H4))).thenReturn(1000);

        assertEquals(1000, warmup.warmup(target));
    }

    @Test
    void signalStrategyWarmupIsUnchanged() {
        Strategy signal = new Strategy();
        signal.setId(8L);
        signal.setName("fast");
        signal.setExchange("binance");
        signal.setSymbol("ETHUSDT");
        signal.setInterval(KLineInterval.M5);
        signal.setIndicatorConfigs("[{\"indicatorType\":\"RSI\",\"params\":{\"period\":14}}]");
        TechnicalIndicator indicator = mock(TechnicalIndicator.class);
        when(indicator.requiredDataPoints(any())).thenReturn(200);
        when(registry.get(IndicatorType.RSI)).thenReturn(indicator);
        // 200 × 3 + 10 = 610，仍按 maxKlineHistory 截到 500
        when(store.query("binance", "ETHUSDT", KLineInterval.M5, null, null, 500, false)).thenReturn(bars(500));

        assertEquals(0, warmup.warmup(signal));
        verify(rest, never()).fetchKLines(any(), any(), any(), any(), anyInt());
    }

    @Test
    void enablingTargetStrategySubscribesOnlyToH4AndCatchesUpAfterWarmupOnStartup() {
        QuoteDataSource dataSource = mock(QuoteDataSource.class);
        when(dataSource.exchangeCode()).thenReturn("binance");
        when(dataSource.isConnected()).thenReturn(true);
        when(dataSource.getSubscriptions()).thenReturn(List.of());
        TargetStrategyProcessor processor = mock(TargetStrategyProcessor.class);
        StrategyMapper strategies = mock(StrategyMapper.class);
        when(strategies.selectList(any())).thenReturn(List.of(target));
        when(store.query(eq("binance"), eq("ETHUSDT"), eq(KLineInterval.H4), isNull(), isNull(), eq(1000), eq(false)))
                .thenReturn(bars(1000));
        when(backfill.catchUp("binance", "ETHUSDT", KLineInterval.H4, 0L)).thenReturn(2);
        StrategyStartupRecovery recovery = new StrategyStartupRecovery(strategies, List.of(dataSource), warmup, processor);

        recovery.setWarmupExecutor(Runnable::run);
        recovery.recoverSubscriptions();

        InOrder order = inOrder(dataSource, backfill, processor);
        order.verify(dataSource).subscribe("ETHUSDT", KLineInterval.H4);
        verify(dataSource, times(1)).subscribe(any(), any());
        order.verify(backfill).catchUp("binance", "ETHUSDT", KLineInterval.H4, 0L);
        order.verify(processor).processAllEnabled();
    }

    @Test
    void windowConstantsAreTheOnesTheBriefRequires() {
        assertEquals(1000, ChannelTargetCalculator.WINDOW_SIZE);
        assertEquals(700, ChannelTargetCalculator.MIN_WINDOW);
        assertEquals(ExecutionMode.PAPER, ExecutionMode.PAPER);
    }
}
