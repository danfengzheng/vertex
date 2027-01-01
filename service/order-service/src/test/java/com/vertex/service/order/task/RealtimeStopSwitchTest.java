package com.vertex.service.order.task;

import com.vertex.api.config.ITradingConfig;
import com.vertex.api.config.TradingOverrides;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionSide;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.service.impl.PositionManagementService;
import com.vertex.service.order.service.impl.TradeExecutionService;
import com.vertex.service.order.support.Overrides;
import com.vertex.service.quote.event.PriceTickEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;

import static org.mockito.Mockito.*;

/** 实时止损开关热切换：关闭期间的行情和高低点不能在重新打开后触发 */
class RealtimeStopSwitchTest {

    private static final long BAR = 1797971400000L;

    private final PositionManagementService positions = mock(PositionManagementService.class);
    private final TradeExecutionService trades = mock(TradeExecutionService.class);
    private final TradingProperties props = new TradingProperties();
    private RealtimeStopLossMonitor monitor;
    private volatile TradingOverrides overrides = TradingOverrides.NONE;
    private Position position;

    @BeforeEach
    void setUp() {
        StrategyRefMapper strategies = mock(StrategyRefMapper.class);
        StopLossChecker checker = new StopLossChecker(positions, trades, strategies, props);
        TakeProfitChecker tp = new TakeProfitChecker(trades, strategies, props);
        monitor = new RealtimeStopLossMonitor(positions, checker, tp, props);
        ReflectionTestUtils.setField(monitor, "tradingConfig", (ITradingConfig) () -> overrides);
        ReflectionTestUtils.setField(tp, "tradingConfig", (ITradingConfig) () -> overrides);
        position = new Position();
        position.setId(1L);
        position.setExchange("binance");
        position.setSymbol("ETHUSDT");
        position.setSide(PositionSide.SHORT);
        position.setStopLoss(new BigDecimal("1524.484"));
        position.setEntryPrice(new BigDecimal("1500"));
        position.setQuantity(BigDecimal.ONE);
        when(positions.findAllOpenPositions()).thenReturn(List.of(position));
    }

    private void push(String price, String high) {
        monitor.onPriceTick(new PriceTickEvent("binance", "ETHUSDT", KLineInterval.M15, BAR,
                new BigDecimal(price), new BigDecimal(high), new BigDecimal("1400")));
    }

    private void tick(String price, String low) {
        monitor.onPriceTick(new PriceTickEvent("binance", "ETHUSDT", KLineInterval.M15, BAR,
                new BigDecimal(price), new BigDecimal("1470"), new BigDecimal(low)));
    }

    /** 打开状态下走两轮，让持仓和止损价都“已武装” */
    private void armed() {
        push("1500", "1501");
        monitor.processPending();
        push("1500", "1501");
        monitor.processPending();
        verifyNoInteractions(trades);
    }

    @Test
    void sanityNewHighTriggersWhileEnabled() {
        armed();
        push("1510", "1526");
        monitor.processPending();
        verify(trades).executeStopLossClose(position);
    }

    @Test
    void ticksAreIgnoredWhileDisabled() {
        overrides = Overrides.realtime(false, 1);
        push("1530", "1530");
        monitor.processPending();
        verifyNoInteractions(trades);
    }

    @Test
    void highReachedWhileDisabledDoesNotTriggerAfterReenable() {
        armed();
        overrides = Overrides.realtime(false, 1);
        monitor.processPending();
        push("1520", "1526");
        overrides = Overrides.realtime(true, 2);
        monitor.processPending();
        push("1510", "1526");
        monitor.processPending();
        verifyNoInteractions(trades);
    }

    /** 关了又开得很快，两个线程都没看到“关”的状态：靠变化计数丢弃旧状态 */
    @Test
    void quickOffOnStillDropsStateFromBeforeTheSwitch() {
        armed();
        overrides = Overrides.realtime(true, 2);
        monitor.processPending();
        push("1510", "1526");
        monitor.processPending();
        verifyNoInteractions(trades);
    }

    @Test
    void pendingTickFromBeforeDisableIsDropped() {
        armed();
        push("1530", "1530");
        overrides = Overrides.realtime(false, 1);
        monitor.processPending();
        overrides = Overrides.realtime(true, 2);
        monitor.processPending();
        verifyNoInteractions(trades);
    }

    @Test
    void yamlOffStaysOffUntilSwitchedOn() {
        props.setRealtimeStopEnabled(false);
        push("1530", "1530");
        monitor.processPending();
        verifyNoInteractions(trades);
        overrides = Overrides.realtime(true, 1);
        monitor.processPending();
        push("1530", "1530");
        monitor.processPending();
        verify(trades).executeStopLossClose(position);
    }

    @Test
    void savedPullbackLimitIsUsed() {
        position.setStopLoss(null);
        position.setTakeProfit(new BigDecimal("1436"));
        tick("1440", "1439");
        monitor.processPending();
        tick("1440", "1439");
        monitor.processPending();
        overrides = Overrides.pullback("0.5");
        // 触及 1436 后回吐约 0.24%：yaml 默认 0.1 不平，保存值 0.5 平仓
        tick("1439.5", "1436");
        monitor.processPending();
        verify(trades).executeClose(position);
    }
}
