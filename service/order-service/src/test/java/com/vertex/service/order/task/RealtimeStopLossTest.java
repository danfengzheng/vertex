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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 用 2026-12-23 04:41 ETH 插针（最高 1526.22，SHORT 止损 1524.484）的价格验证实时止损 */
class RealtimeStopLossTest {

    private static final long BAR = 1797971400000L;
    private static final long NEXT_BAR = BAR + 900_000L;

    private final PositionManagementService positions = mock(PositionManagementService.class);
    private final TradeExecutionService trades = mock(TradeExecutionService.class);
    private final TradingProperties props = new TradingProperties();
    private StopLossChecker checker;
    private RealtimeStopLossMonitor monitor;

    @BeforeEach
    void setUp() {
        checker = new StopLossChecker(positions, trades, mock(StrategyRefMapper.class), props);
        monitor = new RealtimeStopLossMonitor(positions, checker, props);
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
                trades, mock(StrategyRefMapper.class), checker, monitor, props);
        task.start();
        try {
            monitor.onPriceTick(new PriceTickEvent("binance", "ETHUSDT", KLineInterval.M15, BAR,
                    new BigDecimal("1525"), new BigDecimal("1526"), new BigDecimal("1498")));
            verify(trades, timeout(3000)).executeStopLossClose(any());
        } finally {
            task.stop();
        }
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
