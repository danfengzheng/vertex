package com.vertex.service.order.live;

import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.support.FakeBinance;
import com.vertex.service.order.support.FakeBinance.Kind;
import com.vertex.service.order.support.SimulatedCrash;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 平仓的每次写库和每次交易所调用前后各中断一次，用全新的服务对象恢复。
 * 同账户另有一条同为多头的快腿，数量必须始终不变。结果与不中断时完全相同（含手续费与已实现盈亏）。
 */
class LiveCloseCrashTest extends SignalTestBase {

    private static final long OTHER = 9L;

    private record Snapshot(String exchangeLong, String exchangeShort, String local, String pnl, String stop,
                            Integer stage, long fills) {
    }

    private record Scenario(String name, Runnable setup, Runnable action, Runnable retry) {
    }

    private Long fastPositionId;

    private void prepare(Scenario scenario) {
        resetFast();
        h.jdbc.update("UPDATE stg_strategy SET take_profit_pct1 = 5, take_profit_size1 = 40, "
                + "take_profit_pct2 = 10, take_profit_size2 = 60, move_stop_to_breakeven_after_stage = 1 "
                + "WHERE id = ?", FAST);
        Strategy other = insertFast(OTHER);
        signal(other, SignalType.BUY);
        buy();
        fastPositionId = fastPosition().getId();
        scenario.setup().run();
    }

    private Position target() {
        return h.bean(PositionMapper.class).selectById(fastPositionId);
    }

    private void ifOpen(java.util.function.Consumer<Position> action) {
        Position position = target();
        if (position.getStatus() == PositionStatus.OPEN) action.accept(position);
    }

    private List<Scenario> scenarios() {
        Runnable close = () -> ifOpen(p -> trades().executeClose(p));
        Runnable stop = () -> ifOpen(p -> {
            p.setStopTriggerPrice(qty("2700"));
            trades().executeStopLossClose(p);
        });
        // 价格涨到第 1 档止盈价（3150）之上，保本后的止损价 3000 不会被触发
        Runnable priceUp = () -> fake.price = qty("3200");
        Runnable partial = () -> ifOpen(p -> trades().executePartialClose(p, qty("0.6788"), 1));
        Runnable reverse = this::sell;
        Runnable nothing = () -> {};
        Runnable unresolvedClose = () -> {
            fake.next(Kind.TIMEOUT_FILLED);
            fake.lookupFails = true;
            close.run();
            fake.lookupFails = false;
        };
        return List.of(
                new Scenario("close", nothing, close, close),
                new Scenario("stop", nothing, stop, stop),
                new Scenario("partial-tp", priceUp, partial, partial),
                new Scenario("reverse", nothing, reverse, reverse),
                new Scenario("reconcile", unresolvedClose, this::poll, close));
    }

    private void recover(Scenario scenario) {
        for (int round = 0; round < 3; round++) {
            h.ageOrders();
            clearRecheck();
            poll();
            scenario.retry().run();
        }
        h.ageOrders();
        poll();
    }

    private void clearRecheck() {
        ((java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(
                (Object) trades(), "closeRecheckAfter")).clear();
    }

    private Snapshot snapshot() {
        Position p = target();
        return new Snapshot(fake.longQty().stripTrailingZeros().toPlainString(),
                fake.shortQty().stripTrailingZeros().toPlainString(),
                p.getStatus() == PositionStatus.OPEN ? p.getQuantity().stripTrailingZeros().toPlainString() : "0",
                p.getRealizedPnl().stripTrailingZeros().toPlainString(),
                p.getStopLoss().stripTrailingZeros().toPlainString(), p.getTakeProfitStage(),
                fake.orders.stream().filter(o -> o.executed.signum() > 0).count());
    }

    private void verify(Snapshot expected, String at) {
        assertEquals(expected, snapshot(), () -> at + " " + fake.orders.stream()
                .map(o -> o.clientOrderId.substring(0, 3) + " " + o.side + " " + o.quantity + " " + o.executed + " " + o.status)
                .toList() + orders().stream().map(o -> o.getSide() + " " + o.getQuantity() + " " + o.getStatus()
                + " partial=" + o.isPartialClose() + " stage=" + o.getTakeProfitStage() + " " + o.getErrorMsg()).toList()
                + " writes=" + h.crash.statements + " positions=" + h.bean(PositionMapper.class).selectList(null).stream()
                .map(q -> q.getId() + "/" + q.getStrategyId() + " " + q.getQuantity() + " " + q.getStatus() + " s="
                        + q.getTakeProfitStage()).toList() + " target=" + fastPositionId);
        assertQty("1.697", local(OTHER));
        assertEquals(0, orders().stream().filter(o -> o.getStatus() == OrderStatus.SUBMITTED).count(), at);
        assertEquals(0, orders().stream().filter(o -> Boolean.TRUE.equals(o.getFeePending())).count(), at);
    }

    private Snapshot baseline(Scenario scenario) {
        prepare(scenario);
        scenario.action().run();
        recover(scenario);
        Snapshot expected = snapshot();
        if (scenario.name().equals("partial-tp")) {
            assertEquals("1.019", expected.local());
            assertEquals(1, expected.stage());
            assertEquals("3000", expected.stop(), "保本上移");
        } else {
            assertEquals("0", expected.local());
        }
        return expected;
    }

    private int sweep(boolean database) {
        int points = 0;
        for (Scenario scenario : scenarios()) {
            Snapshot expected = baseline(scenario);
            for (int i = 0; ; i++) {
                boolean reached = false;
                for (boolean after : new boolean[]{false, true}) {
                    prepare(scenario);
                    if (database) {
                        h.crash.arm(i, after);
                    } else {
                        AtomicInteger n = new AtomicInteger();
                        int index = i;
                        java.util.function.Consumer<FakeBinance.Call> hook = c -> {
                            if (n.getAndIncrement() == index) throw new SimulatedCrash("call " + index);
                        };
                        if (after) fake.afterHandle = hook;
                        else fake.beforeHandle = hook;
                    }
                    try {
                        scenario.action().run();
                    } catch (SimulatedCrash crash) {
                        reached = true;
                        points++;
                        h.restart();
                    }
                    h.crash.arm(-1, false);
                    fake.beforeHandle = c -> {};
                    fake.afterHandle = c -> {};
                    recover(scenario);
                    verify(expected, scenario.name() + (database ? " write " : " call ") + i + (after ? " after" : " before"));
                }
                if (!reached) break;
            }
        }
        return points;
    }

    @Test
    void crashAroundEveryDatabaseWrite() {
        int points = sweep(true);
        assertTrue(points > 30, "中断点太少: " + points);
        System.out.println("CRASH3B_CLOSE_DB_POINTS " + points);
    }

    @Test
    void crashAroundEveryExchangeCall() {
        int points = sweep(false);
        assertTrue(points > 10, "中断点太少: " + points);
        System.out.println("CRASH3B_CLOSE_HTTP_POINTS " + points);
    }

    @Test
    void pollerStopThreadAndManualSyncBookAnUnresolvedCloseOnce() {
        Scenario scenario = scenarios().get(4);
        Snapshot expected = baseline(scenario);
        prepare(scenario);
        clearRecheck();
        Order pending = lastOrder();
        java.util.concurrent.CompletableFuture.allOf(
                java.util.concurrent.CompletableFuture.runAsync(this::poll),
                java.util.concurrent.CompletableFuture.runAsync(() -> trades().reconcileCloseOrder(pending)),
                java.util.concurrent.CompletableFuture.runAsync(scenario.retry())).join();
        recover(scenario);
        verify(expected, "concurrent");
    }
}
