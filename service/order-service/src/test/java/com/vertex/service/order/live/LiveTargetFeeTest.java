package com.vertex.service.order.live;

import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.support.FakeBinance.Kind;
import com.vertex.service.order.support.SimulatedCrash;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** TARGET 手续费：订单入账后、手续费记账前中断，由轮询补记，只记一次 */
class LiveTargetFeeTest extends LiveTestBase {

    /** 查成交明细时中断一次，重启后轮询两遍 */
    private void crashAtFeeQuery(Runnable action) {
        fake.afterHandle = c -> {
            if (c.path().endsWith("/userTrades")) throw new SimulatedCrash("fee query");
        };
        assertThrows(SimulatedCrash.class, action::run);
        h.restart();
        assertEquals(1, orders().stream().filter(o -> Boolean.TRUE.equals(o.getFeePending())).count());
        settle();
    }

    private void settle() {
        for (int i = 0; i < 2; i++) {
            LiveFuzzSupport.age(this);
            poll();
        }
    }

    private void stopSlow() {
        Position position = open(SLOW);
        position.setStopTriggerPrice(qty("1"));
        trades().executeStopLossClose(position);
    }

    /** 全部平掉后：已实现盈亏 = 卖出额 − 买入额 − 全部手续费 */
    private void flattenAndCheck() {
        if (open(SLOW) != null) submit(9, 0);
        settle();
        assertQty("0", fake.longQty());
        assertEquals(0, orders().stream().filter(o -> Boolean.TRUE.equals(o.getFeePending())).count());
        BigDecimal expected = BigDecimal.ZERO;
        for (var o : fake.orders) {
            expected = expected.add("SELL".equals(o.side) ? o.quote : o.quote.negate())
                    .subtract(o.quote.multiply(fake.feeRate));
        }
        double actual = h.bean(PositionMapper.class).selectList(null).stream()
                .mapToDouble(p -> p.getRealizedPnl().doubleValue()).sum();
        assertEquals(expected.doubleValue(), actual, 0.001);
    }

    @Test
    void openingAndAdding() {
        crashAtFeeQuery(() -> submit(1, 2));
        crashAtFeeQuery(() -> submit(2, 4));
        flattenAndCheck();
    }

    @Test
    void reducing() {
        submit(1, 4);
        fake.price = qty("3100");
        crashAtFeeQuery(() -> submit(2, 2));
        flattenAndCheck();
    }

    @Test
    void closingAll() {
        submit(1, 4);
        fake.price = qty("3100");
        crashAtFeeQuery(() -> submit(2, 0));
        flattenAndCheck();
    }

    @Test
    void closingTheExtraPosition() {
        submit(1, 2);
        AtomicBoolean once = new AtomicBoolean();
        fake.beforeHandle = c -> {
            if (c.isOrderPost() && once.compareAndSet(false, true)) CompletableFuture.runAsync(this::stopSlow).join();
        };
        // 第一次成交明细查询属于加仓单，第二次属于多出仓位的全平单
        java.util.concurrent.atomic.AtomicInteger queries = new java.util.concurrent.atomic.AtomicInteger();
        fake.afterHandle = c -> {
            if (c.path().endsWith("/userTrades") && Thread.currentThread().getName().equals("Test worker")
                    && queries.incrementAndGet() == 2) {
                throw new SimulatedCrash("extra close fee query");
            }
        };
        assertThrows(SimulatedCrash.class, () -> submit(2, 4));
        h.restart();
        Order extra = lastOrder();
        assertTrue(extra.isReduceOnly() && extra.getClientOrderId().startsWith("vxt") && extra.getFeePending());
        settle();
        flattenAndCheck();
    }

    @Test
    void stopThreadReconcilingAnUnconfirmedClose() {
        submit(1, 4);
        fake.price = qty("3100");
        fake.next(Kind.TIMEOUT_FILLED);
        fake.lookupFails = true;
        submit(2, 2);
        assertEquals(OrderStatus.SUBMITTED, lastOrder().getStatus());
        fake.lookupFails = false;
        crashAtFeeQuery(this::stopSlow);
        stopSlow();
        flattenAndCheck();
    }

    @Test
    void pollerRacingTheSettlingThreadBooksTheFeeOnce() {
        AtomicBoolean once = new AtomicBoolean();
        fake.beforeHandle = c -> {
            if (c.path().endsWith("/userTrades") && once.compareAndSet(false, true)) {
                h.ageOrders();
                CompletableFuture.runAsync(this::poll).join();
            }
        };
        submit(1, 4);
        fake.beforeHandle = c -> {};
        assertTrue(once.get());
        assertEquals(2, fake.callsTo("/userTrades").size(), "两个线程都查了手续费");
        flattenAndCheck();
    }

    /** 一张单的成交明细一直查不到：按费率估算记账，不挡后面的单 */
    @Test
    void anOrderWithoutTradesDoesNotBlockTheOthers() {
        fake.afterHandle = c -> {
            if (c.path().endsWith("/userTrades")) throw new SimulatedCrash("fee query");
        };
        assertThrows(SimulatedCrash.class, () -> submit(1, 2));
        h.restart();
        fake.afterHandle = c -> {
            if (c.path().endsWith("/userTrades")) throw new SimulatedCrash("fee query");
        };
        assertThrows(SimulatedCrash.class, () -> submit(2, 4));
        h.restart();
        String lost = orders().get(0).getExchangeOrderId();
        fake.orders.stream().filter(o -> o.orderId.equals(lost)).forEach(o -> o.orderId = "gone");
        settle();
        flattenAndCheck();
    }
}
