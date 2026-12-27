package com.vertex.service.order.live;

import com.vertex.model.entity.strategy.TargetState;
import com.vertex.service.order.support.FakeBinance.Kind;
import com.vertex.service.order.support.SimulatedCrash;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 在每一次数据库写入、每一次交易所请求的前后各中断一次，换全新的服务对象（空缓存）恢复，
 * 最终假币安、本地持仓、已执行档数一致，且没有重复成交。
 */
class LiveTargetCrashTest extends LiveTestBase {

    private record Scenario(String name, Runnable setup, Runnable action, int recoverBar, int recoverLevel,
                            String quantity, int level, int expectedFills) {
    }

    private void stopIfOpen() {
        var position = open(SLOW);
        if (position != null) {
            position.setStopTriggerPrice(qty("2700"));
            trades().executeStopLossClose(position);
        }
    }

    private List<Scenario> scenarios() {
        Runnable opened = () -> submit(1, 3);
        return List.of(
                new Scenario("open", () -> {}, () -> submit(1, 3), 1, 3, "1.273", 3, 1),
                new Scenario("add", opened, () -> submit(2, 4), 2, 4, "1.697", 4, 2),
                new Scenario("reduce", opened, () -> submit(2, 1), 2, 1, "0.425", 1, 2),
                new Scenario("close", opened, () -> submit(2, 0), 2, 0, "0", 0, 2),
                new Scenario("add-timeout", opened, () -> {
                    fake.next(Kind.TIMEOUT_FILLED);
                    submit(2, 4);
                }, 2, 4, "1.697", 4, 2),
                new Scenario("reduce-partial", opened, () -> {
                    fake.next(Kind.EXPIRE_PARTIAL, 0.5);
                    submit(2, 1);
                }, 2, 1, "0.425", 1, 3),
                new Scenario("rejected-add", () -> {}, () -> {
                    fake.next(Kind.REJECT);
                    submit(1, 3);
                }, 1, 3, "1.273", 3, 1));
    }

    /** 一直驱动到稳定：定时核实、多出仓位、调仓重新提交 */
    private void recover(Scenario scenario) {
        for (int i = 0; i < 4; i++) {
            h.ageOrders();
            h.clearBackoff();
            poll();
            submit(scenario.recoverBar(), scenario.recoverLevel());
        }
    }

    private void verify(Scenario scenario, String where) {
        String at = scenario.name() + " " + where;
        assertEquals(0, qty(scenario.quantity()).compareTo(fake.longQty()), at + " 交易所 " + fake.longQty());
        assertEquals(0, qty(scenario.quantity()).compareTo(local(SLOW)), at + " 本地 " + local(SLOW));
        TargetState state = state();
        assertEquals(scenario.level(), state.getExecutedLevel(), at + " 档数");
        assertNull(state.getPendingOrderId(), at + " pending");
        assertEquals(scenario.expectedFills(),
                fake.orders.stream().filter(o -> o.executed.signum() > 0).count(), at + " 成交订单数（重复成交）");
        assertEquals(0, orders().stream()
                .filter(o -> o.getStatus() == com.vertex.model.entity.trading.OrderStatus.SUBMITTED).count(), at);
    }

    private void reset() {
        stopHarness();
        startHarness();
    }

    @Test
    void crashAroundEveryDatabaseWrite() {
        int total = 0;
        for (Scenario scenario : scenarios()) {
            reset();
            scenario.setup().run();
            h.crash.arm(-1, false);
            scenario.action().run();
            List<String> writes = new ArrayList<>(h.crash.statements);
            assertTrue(writes.size() >= 4, scenario.name() + writes);
            for (int i = 0; i < writes.size(); i++) {
                for (boolean after : new boolean[]{false, true}) {
                    reset();
                    scenario.setup().run();
                    h.crash.arm(i, after);
                    String where = (after ? "after " : "before ") + "write#" + i + " " + writes.get(i);
                    runExpectingCrash(scenario, where);
                    h.restart();
                    recover(scenario);
                    verify(scenario, where);
                    total++;
                }
            }
            System.out.println("CRASH_DB " + scenario.name() + " " + writes);
        }
        System.out.println("CRASH_DB_POINTS " + total);
    }

    @Test
    void crashAroundEveryExchangeCall() {
        int total = 0;
        for (Scenario scenario : scenarios()) {
            reset();
            scenario.setup().run();
            List<String> seen = new ArrayList<>();
            fake.beforeHandle = c -> seen.add(c.method() + " " + c.path().substring(c.path().lastIndexOf('/') + 1));
            scenario.action().run();
            fake.beforeHandle = c -> {};
            assertFalse(seen.isEmpty());
            for (int i = 0; i < seen.size(); i++) {
                for (boolean after : new boolean[]{false, true}) {
                    reset();
                    scenario.setup().run();
                    AtomicInteger n = new AtomicInteger();
                    int index = i;
                    String where = (after ? "after " : "before ") + "call#" + i + " " + seen.get(i);
                    java.util.function.Consumer<com.vertex.service.order.support.FakeBinance.Call> hook = c -> {
                        if (n.getAndIncrement() == index) throw new SimulatedCrash(where);
                    };
                    if (after) fake.afterHandle = hook;
                    else fake.beforeHandle = hook;
                    runExpectingCrash(scenario, where);
                    h.restart();
                    recover(scenario);
                    verify(scenario, where);
                    total++;
                }
            }
            System.out.println("CRASH_HTTP " + scenario.name() + " " + seen);
        }
        System.out.println("CRASH_HTTP_POINTS " + total);
    }

    private void runExpectingCrash(Scenario scenario, String where) {
        boolean crashed = false;
        try {
            scenario.action().run();
        } catch (SimulatedCrash expected) {
            crashed = true;
        }
        // 少数请求发生在吞掉 Error 的地方之外都应当真的中断
        assertTrue(crashed, "没有在预期位置中断: " + scenario.name() + " " + where);
    }

    // ─── 止损 + 未确认加仓时的中断 ─────────────────────

    @Test
    void crashAroundEveryWriteWhileSettlingAnAddAfterTheStop() {
        Runnable setup = () -> {
            submit(1, 3);
            fake.next(Kind.NEW_WORKING);
            submit(2, 4);
            stopIfOpen();
            fake.finish(orders().get(1).getClientOrderId(), "FILLED", 1.0);
        };
        setup.run();
        h.crash.arm(-1, false);
        poll();
        List<String> writes = new ArrayList<>(h.crash.statements);
        assertTrue(writes.size() > 6, writes.toString());
        assertThreeWay("0", 0);
        for (int i = 0; i < writes.size(); i++) {
            for (boolean after : new boolean[]{false, true}) {
                reset();
                setup.run();
                h.crash.arm(i, after);
                String where = (after ? "after " : "before ") + "write#" + i + " " + writes.get(i);
                try {
                    poll();
                } catch (SimulatedCrash ignored) {
                    // 中断
                }
                h.restart();
                for (int round = 0; round < 3; round++) {
                    h.ageOrders();
                    h.clearBackoff();
                    poll();
                }
                assertEquals(0, fake.longQty().signum(), where + " 交易所 " + fake.longQty());
                assertEquals(0, local(SLOW).signum(), where + " 本地 " + local(SLOW));
                assertEquals(0, state().getExecutedLevel(), where);
                assertTrue(state().getStopLocked(), where);
                assertNull(state().getPendingOrderId(), where);
                assertEquals(4, fake.orders.size(), where + " 订单数");
            }
        }
        System.out.println("CRASH_EXTRA " + writes);
    }

    @Test
    void crashAroundEveryWriteWhileTheStopSettlesAPendingReduce() {
        Runnable setup = () -> {
            submit(1, 3);
            fake.next(Kind.TIMEOUT_FILLED);
            fake.lookupFails = true;
            submit(2, 1);
            fake.lookupFails = false;
        };
        setup.run();
        h.crash.arm(-1, false);
        stopIfOpen();
        List<String> writes = new ArrayList<>(h.crash.statements);
        assertQty("0", local(SLOW));
        for (int i = 0; i < writes.size(); i++) {
            for (boolean after : new boolean[]{false, true}) {
                reset();
                setup.run();
                h.crash.arm(i, after);
                String where = (after ? "after " : "before ") + "write#" + i + " " + writes.get(i);
                try {
                    stopIfOpen();
                } catch (SimulatedCrash ignored) {
                    // 中断
                }
                h.restart();
                h.ageOrders();
                poll();
                stopIfOpen();
                poll();
                submit(3, 3);
                assertEquals(0, fake.longQty().signum(), where + " 交易所 " + fake.longQty());
                assertEquals(0, local(SLOW).signum(), where + " 本地 " + local(SLOW));
                assertEquals(0, state().getExecutedLevel(), where);
                assertTrue(state().getStopLocked(), where);
                assertEquals(3, fake.orders.size(), where + " 订单数");
            }
        }
        System.out.println("CRASH_STOP_REDUCE " + writes);
    }
}
