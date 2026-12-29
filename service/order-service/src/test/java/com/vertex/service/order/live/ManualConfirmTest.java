package com.vertex.service.order.live;

import com.vertex.common.core.exception.BizException;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.MarginType;
import com.vertex.model.entity.trading.Order;
import com.vertex.model.entity.trading.OrderStatus;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionSide;
import com.vertex.model.entity.trading.TradeMode;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.service.impl.OrderServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 手动确认模式：页面接口只传订单号，开仓后止损止盈、杠杆和保证金模式仍须按策略设置 */
class ManualConfirmTest extends SignalTestBase {

    private void configure(ExecutionMode mode) {
        var strategy = reload(fast);
        strategy.setExecutionMode(mode);
        strategy.setTradeMode(TradeMode.MANUAL);
        strategy.setStopLossPct(new BigDecimal("4"));
        strategy.setTakeProfitPct(new BigDecimal("2"));
        strategy.setLeverage(3);
        strategy.setMarginType(MarginType.CROSS);
        h.bean(StrategyRefMapper.class).updateById(strategy);
    }

    private Order onlyOrder() {
        var orders = h.bean(OrderMapper.class).selectList(null);
        assertEquals(1, orders.size());
        return orders.get(0);
    }

    @ParameterizedTest
    @CsvSource({"PAPER,BUY,LONG,2880,3060", "PAPER,SELL,SHORT,3120,2940",
            "LIVE,BUY,LONG,2880,3060", "LIVE,SELL,SHORT,3120,2940"})
    void confirmedOpenGetsStopsAndLeverage(ExecutionMode mode, SignalType type, PositionSide side,
                                           BigDecimal stop, BigDecimal profit) {
        configure(mode);
        signal(fast, type);
        assertEquals(OrderStatus.PENDING, onlyOrder().getStatus());

        trades().confirmOrder(onlyOrder().getId(), null);

        Position p = fastPosition();
        assertEquals(side, p.getSide());
        assertEquals(0, stop.compareTo(p.getStopLoss()), "止损 " + p.getStopLoss());
        assertEquals(0, profit.compareTo(p.getTakeProfit()), "止盈 " + p.getTakeProfit());
        assertEquals(3, p.getLeverage());
        assertEquals(MarginType.CROSS, p.getMarginType());
        int expected = mode == ExecutionMode.LIVE ? 1 : 0;
        assertEquals(expected, fake.callsTo("/leverage").size());
        assertEquals(expected, fake.callsTo("/marginType").size());
        assertEquals(expected, fake.orderPosts().size());
    }

    /** 策略删掉后没有止损可设，不能裸开仓；订单保持待确认，仍可拒绝 */
    @Test
    void openIsRefusedWhenTheStrategyIsGone() {
        configure(ExecutionMode.LIVE);
        buy();
        h.jdbc.update("UPDATE stg_strategy SET deleted = 1 WHERE id = ?", FAST);

        assertThrows(BizException.class, () -> trades().confirmOrder(onlyOrder().getId(), null));

        assertTrue(fake.orderPosts().isEmpty());
        assertNull(fastPosition());
        assertEquals(OrderStatus.PENDING, onlyOrder().getStatus());
    }

    /** 占住策略锁，让 n 个确认请求都读到 PENDING 并排队，执行 whileQueued 后再放行 */
    private int confirmConcurrently(int n, Runnable whileQueued) throws Exception {
        Long id = onlyOrder().getId();
        ReentrantLock lock = ReflectionTestUtils.invokeMethod(trades(), "getLockForStrategy", FAST);
        ExecutorService pool = Executors.newFixedThreadPool(n);
        List<Future<Boolean>> results = new ArrayList<>();
        lock.lock();
        try {
            for (int i = 0; i < n; i++) {
                results.add(pool.submit(() -> {
                    try {
                        trades().confirmOrder(id, null);
                        return true;
                    } catch (BizException e) {
                        return false;
                    }
                }));
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (lock.getQueueLength() < n) {
                assertTrue(System.nanoTime() < deadline, "确认请求没有排队");
                Thread.sleep(5);
            }
            whileQueued.run();
        } finally {
            lock.unlock();
        }
        int succeeded = 0;
        for (Future<Boolean> result : results) if (result.get(20, TimeUnit.SECONDS)) succeeded++;
        pool.shutdown();
        return succeeded;
    }

    @ParameterizedTest
    @EnumSource(ExecutionMode.class)
    void doubleConfirmOpensOnlyOnce(ExecutionMode mode) throws Exception {
        configure(mode);
        buy();
        BigDecimal quantity = onlyOrder().getQuantity();

        assertEquals(1, confirmConcurrently(2, () -> {}));

        assertEquals(mode == ExecutionMode.LIVE ? 1 : 0, fake.orderPosts().size());
        assertTrue(fastPosition().getQuantity().compareTo(quantity) <= 0, "仓位翻倍 " + fastPosition().getQuantity());
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"REJECTED", "CANCELLED"})
    void confirmLosesToRejectOrCancel(OrderStatus closed) throws Exception {
        configure(ExecutionMode.LIVE);
        buy();
        Long id = onlyOrder().getId();

        assertEquals(0, confirmConcurrently(1, () -> {
            if (closed == OrderStatus.REJECTED) trades().rejectOrder(id);
            else h.bean(OrderServiceImpl.class).cancel(id);
        }));

        assertTrue(fake.orderPosts().isEmpty());
        assertNull(fastPosition());
        assertEquals(closed, onlyOrder().getStatus());
    }
}
