package com.vertex.service.order.task;

import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionSide;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.service.impl.PaperTradingService;
import com.vertex.service.order.service.impl.PositionManagementService;
import com.vertex.service.order.service.impl.TradeExecutionService;
import com.vertex.service.quote.event.PriceTickEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 用 2026-12-23 04:41 ETH 插针（最高 1526.22，SHORT 止损 1524.484）的价格验证实时止损 */
class RealtimeStopLossTest {

    private static final long BAR = 1797971400000L;
    private static final long NEXT_BAR = BAR + 900_000L;

    private final PositionManagementService positions = mock(PositionManagementService.class);
    private final TradeExecutionService trades = mock(TradeExecutionService.class);
    private final TradingProperties props = new TradingProperties();
    private final StrategyRefMapper strategies = mock(StrategyRefMapper.class);
    private StopLossChecker checker;
    private TakeProfitChecker tpChecker;
    private RealtimeStopLossMonitor monitor;

    @BeforeEach
    void setUp() {
        checker = new StopLossChecker(positions, trades, strategies, props);
        tpChecker = new TakeProfitChecker(trades, strategies, props);
        monitor = new RealtimeStopLossMonitor(positions, checker, tpChecker, props);
    }

    @Test
    void lastPriceBeyondStopCloses() {
        Position p = position(PositionSide.SHORT, "1524.484");
        tick(BAR, "1524.65", "1525.29", "1498.25", 10);
        monitor.process(List.of(p), 11);
        verify(trades).executeStopLossClose(p);
    }

    @Test
    void stopCloseStartsStrategyCooldownAfterClosing() {
        Position p = position(PositionSide.SHORT, "1524.484");
        p.setStrategyId(7L);
        tick(BAR, "1525", "1526", "1498", 10);
        monitor.process(List.of(p), 11);
        org.mockito.InOrder order = inOrder(trades);
        order.verify(trades).executeStopLossClose(p);
        order.verify(trades).applyShortCooldown(7L);
    }

    @Test
    void spikeBetweenTwoPushesIsCaughtByBarHigh() {
        Position p = position(PositionSide.SHORT, "1524.484");
        tick(BAR, "1508.00", "1508.79", "1498.25", 10);
        monitor.process(List.of(p), 11);
        tick(BAR, "1510.00", "1510.00", "1498.25", 20);
        monitor.process(List.of(p), 21);
        verifyNoInteractions(trades);

        tick(BAR, "1518.09", "1526.22", "1498.25", 30);
        monitor.process(List.of(p), 31);
        verify(trades).executeStopLossClose(p);
    }

    @Test
    void longPositionUsesBarLow() {
        Position p = position(PositionSide.LONG, "1500");
        tick(BAR, "1510", "1512", "1505", 10);
        monitor.process(List.of(p), 11);
        tick(BAR, "1510", "1512", "1505", 20);
        monitor.process(List.of(p), 21);
        tick(BAR, "1508", "1512", "1499", 30);
        monitor.process(List.of(p), 31);
        verify(trades).executeStopLossClose(p);
    }

    @Test
    void spikeBeforeOpeningIsIgnored() {
        tick(BAR, "1508.00", "1508.79", "1498.25", 10);
        tick(BAR, "1518.09", "1526.22", "1498.25", 20);
        Position p = position(PositionSide.SHORT, "1524.484");
        monitor.process(List.of(p), 21);
        // K 线 high 仍是开仓前的 1526.22，但没有再创新高
        tick(BAR, "1518.50", "1526.22", "1498.25", 30);
        monitor.process(List.of(p), 31);
        tick(BAR, "1518.60", "1526.22", "1498.25", 40);
        monitor.process(List.of(p), 41);
        verifyNoInteractions(trades);
    }

    @Test
    void newHighMadeBeforeStopWasTightenedIsIgnored() {
        Position p = position(PositionSide.SHORT, "1540");
        tick(BAR, "1508.00", "1508.79", "1498.25", 10);
        monitor.process(List.of(p), 11);
        tick(BAR, "1518.09", "1526.22", "1498.25", 20);
        p.setStopLoss(new BigDecimal("1524.484"));
        monitor.process(List.of(p), 21);
        verifyNoInteractions(trades);
    }

    @Test
    void newBarExtremeIsUsedAndOutOfOrderBarIgnored() {
        Position p = position(PositionSide.SHORT, "1524.484");
        tick(BAR, "1518", "1520", "1498", 10);
        monitor.process(List.of(p), 11);
        tick(NEXT_BAR, "1518", "1519", "1517", 20);
        tick(BAR, "1530", "1530", "1498", 21);
        monitor.process(List.of(p), 22);
        verifyNoInteractions(trades);
        tick(NEXT_BAR + 900_000L, "1518", "1525", "1517", 30);
        monitor.process(List.of(p), 31);
        verify(trades).executeStopLossClose(p);
    }

    @Test
    void failedCloseIsNotRetriedOnEveryTick() {
        Position p = position(PositionSide.SHORT, "1524.484");
        for (int i = 1; i <= 5; i++) {
            tick(BAR, "1525", "1526", "1498", i * 10L);
            monitor.process(List.of(p), i * 10L + 1);
        }
        verify(trades, times(1)).executeStopLossClose(p);
        props.setSlTpCheckInterval(0);
        tick(BAR, "1525", "1526", "1498", 100);
        monitor.process(List.of(p), 101);
        verify(trades, times(2)).executeStopLossClose(p);
    }

    @Test
    void ticksSurviveDatabaseFailure() {
        Position p = position(PositionSide.SHORT, "1524.484");
        when(positions.findAllOpenPositions()).thenThrow(new RuntimeException("db down")).thenReturn(List.of(p));
        tick(BAR, "1525", "1526", "1498", 10);
        Runnable guarded = StopLossTakeProfitTask.guarded("test", monitor::processPending);
        guarded.run();
        guarded.run();
        verify(trades).executeStopLossClose(p);
    }

    @Test
    void dedicatedThreadKeepsRunningAfterFailureAndProcessesTicks() {
        Position p = position(PositionSide.SHORT, "1524.484");
        when(positions.findAllOpenPositions()).thenThrow(new RuntimeException("db down")).thenReturn(List.of(p));
        props.setRealtimeStopInterval(20);
        StopLossTakeProfitTask task = new StopLossTakeProfitTask(positions, mock(PaperTradingService.class),
                checker, tpChecker, monitor, props);
        task.start();
        try {
            monitor.onPriceTick(new PriceTickEvent("binance", "ETHUSDT", KLineInterval.M15, BAR,
                    new BigDecimal("1525"), new BigDecimal("1526"), new BigDecimal("1498")));
            verify(trades, timeout(3000)).executeStopLossClose(any());
        } finally {
            task.stop();
        }
    }

    @Test
    void takeProfitClosesOnPushedPriceThenStartsCooldown() {
        Position p = shortWithTarget();
        tick(BAR, "1436.50", "1470", "1436.50", 10);
        monitor.process(List.of(p), 11);
        org.mockito.InOrder order = inOrder(trades);
        order.verify(trades).executeClose(p);
        order.verify(trades).applyShortCooldown(7L);
        verify(trades, never()).executeStopLossClose(any());
    }

    @Test
    void takeProfitTouchedBetweenPushesClosesOnlyWhenPullbackIsSmall() {
        Position p = shortWithTarget();
        tick(BAR, "1440", "1470", "1439", 10);
        monitor.process(List.of(p), 11);
        tick(BAR, "1440", "1470", "1438", 20);
        monitor.process(List.of(p), 21);
        // 触及 1436，但已回吐约 0.24%
        tick(BAR, "1440", "1470", "1436", 30);
        monitor.process(List.of(p), 31);
        verify(trades, never()).executeClose(any());
        // 再创新低 1435，仅回吐约 0.03%
        tick(BAR, "1437", "1470", "1435", 40);
        monitor.process(List.of(p), 41);
        verify(trades).executeClose(p);
    }

    @Test
    void takeProfitTouchedBeforeOpeningIsIgnored() {
        tick(BAR, "1437", "1470", "1437", 10);
        tick(BAR, "1437", "1470", "1435", 20);
        monitor.process(List.of(shortWithTarget()), 21);
        verify(trades, never()).executeClose(any());
    }

    @Test
    void longTakeProfitUsesHigh() {
        Position p = position(PositionSide.LONG, "1400");
        p.setTakeProfit(new BigDecimal("1495"));
        tick(BAR, "1490", "1491", "1480", 10);
        monitor.process(List.of(p), 11);
        tick(BAR, "1490", "1491", "1480", 20);
        monitor.process(List.of(p), 21);
        tick(BAR, "1494.5", "1496", "1480", 30);
        monitor.process(List.of(p), 31);
        verify(trades).executeClose(p);
    }

    @Test
    void stopWinsWhenBothTouchedInOneTick() {
        Position p = shortWithTarget();
        tick(BAR, "1440", "1470", "1439", 10);
        monitor.process(List.of(p), 11);
        tick(BAR, "1440", "1470", "1439", 20);
        monitor.process(List.of(p), 21);
        tick(BAR, "1436", "1525", "1435", 30);
        monitor.process(List.of(p), 31);
        verify(trades).executeStopLossClose(p);
        verify(trades, never()).executeClose(any());
    }

    @Test
    void failedTakeProfitWaitsBeforeRetryButDoesNotDelayStop() {
        Position p = shortWithTarget();
        for (int i = 1; i <= 3; i++) {
            tick(BAR, "1436", "1470", "1436", i * 10L);
            monitor.process(List.of(p), i * 10L + 1);
        }
        verify(trades, times(1)).executeClose(p);
        tick(BAR, "1525", "1525", "1436", 50);
        monitor.process(List.of(p), 51);
        verify(trades).executeStopLossClose(p);
    }

    @Test
    void stagedTakeProfitAdvancesOneStagePerCheckWithoutWaiting() {
        com.vertex.model.entity.strategy.Strategy s = new com.vertex.model.entity.strategy.Strategy();
        s.setTakeProfitPct1(new BigDecimal("1"));
        s.setTakeProfitSize1(new BigDecimal("50"));
        s.setTakeProfitPct2(new BigDecimal("2"));
        s.setTakeProfitSize2(new BigDecimal("50"));
        when(strategies.selectById(7L)).thenReturn(s);
        Position p = shortWithTarget();
        p.setInitialQuantity(p.getQuantity());

        tick(BAR, "1436", "1470", "1436", 10);
        monitor.process(List.of(p), 11);
        verify(trades).executePartialClose(eq(p), argThat(q -> q.compareTo(new BigDecimal("8.4215")) == 0), eq(1));
        // 成交未回报时同一档不重复提交
        tick(BAR, "1436", "1470", "1436", 20);
        monitor.process(List.of(p), 21);
        verify(trades, times(1)).executePartialClose(any(), any(), anyInt());

        p.setTakeProfitStage(1);
        tick(BAR, "1436", "1470", "1436", 30);
        monitor.process(List.of(p), 31);
        verify(trades).executeClose(p);
    }

    @Test
    void pollingStillTakesProfitAndPersistsPriceOtherwise() {
        Position p = shortWithTarget();
        PaperTradingService paper = mock(PaperTradingService.class);
        when(positions.findAllOpenPositions()).thenReturn(List.of(p));
        when(paper.getCurrentPrice("binance", "ETHUSDT")).thenReturn(new BigDecimal("1450"), new BigDecimal("1436"));
        StopLossTakeProfitTask task = new StopLossTakeProfitTask(positions, paper, checker, tpChecker, monitor, props);
        task.checkStopLossTakeProfit();
        verify(positions).updateCurrentPrice(p);
        verify(trades, never()).executeClose(any());
        task.checkStopLossTakeProfit();
        verify(trades).executeClose(p);
        verify(positions, times(1)).updateCurrentPrice(p);
    }

    private static Position shortWithTarget() {
        Position p = position(PositionSide.SHORT, "1524.484");
        p.setStrategyId(7L);
        p.setTakeProfit(new BigDecimal("1436.533"));
        return p;
    }

    private void tick(long openTime, String price, String high, String low, long now) {
        monitor.accept(new PriceTickEvent("binance", "ETHUSDT", KLineInterval.M15, openTime,
                new BigDecimal(price), new BigDecimal(high), new BigDecimal(low)), now);
    }

    private static Position position(PositionSide side, String stopLoss) {
        Position p = new Position();
        p.setId(1L);
        p.setExchange("binance");
        p.setSymbol("ETHUSDT");
        p.setSide(side);
        p.setQuantity(new BigDecimal("16.843"));
        p.setEntryPrice(new BigDecimal("1465.85"));
        p.setStopLoss(new BigDecimal(stopLoss));
        return p;
    }
}
