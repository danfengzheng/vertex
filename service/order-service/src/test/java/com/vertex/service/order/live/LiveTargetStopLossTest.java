package com.vertex.service.order.live;

import com.vertex.model.entity.trading.*;
import com.vertex.service.order.support.FakeBinance.Call;
import com.vertex.service.order.support.FakeBinance.Kind;
import com.vertex.service.order.support.FakeBinance.Plan;
import com.vertex.service.order.task.StopLossChecker;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 止损 / 人工平仓与未确认订单的各种先后次序（PHASE3 4.5） */
class LiveTargetStopLossTest extends LiveTestBase {

    /** 止损线程的动作：拿持仓对象、带上触发价平仓 */
    private void stop(Position position, String trigger) {
        position.setStopTriggerPrice(qty(trigger));
        trades().executeStopLossClose(position);
    }

    private void stop() {
        stop(open(SLOW), "2700");
    }

    private long closeOrders() {
        return orders().stream().filter(o -> o.getClientOrderId().startsWith("vxc")).count();
    }

    private void assertLockedAndFlat() {
        assertQty("0", fake.longQty());
        assertQty("0", local(SLOW));
        submit(3, 3);
        assertQty("0", fake.longQty());
        assertEquals(0, state().getExecutedLevel());
        assertTrue(state().getStopLocked(), "止损后保持锁定直到档数归零");
    }

    @Test
    void stopLossThenLockedUntilLevelZeroAndNoCooldown() {
        h.jdbc.update("UPDATE stg_strategy SET pause_on_stop_loss = 1");
        submit(1, 3);
        h.bean(StopLossChecker.class).checkStops(open(SLOW), qty("2700"), qty("2700"));
        trades().applyShortCooldown(SLOW);
        assertLockedAndFlat();
        assertNull(h.bean(com.vertex.service.order.mapper.StrategyRefMapper.class)
                .selectById(SLOW).getTradingPausedUntil());
        submit(4, 0);
        assertFalse(state().getStopLocked());
        submit(5, 3);
        assertThreeWay("1.273", 3);
    }

    // ─── 未确认的减仓单 ─────────────────────────────

    @Test
    void stopReconcilesFinishedReduceBooksLevelThenClosesTheRest() {
        submit(1, 3);
        fake.next(Kind.TIMEOUT_FILLED);
        fake.lookupFails = true;
        submit(2, 1);
        fake.lookupFails = false;

        stop();

        // 止损线程自己把减仓入账并收尾档数，不依赖调仓线程
        assertEquals(1, state().getExecutedLevel());
        assertEquals(bar(2), state().getLastBarTime());
        assertNull(state().getPendingOrderId());
        assertEquals("SUCCESS", rebalance(2).getStatus());
        assertEquals("0.425", fake.orderPosts().get(2).params().get("quantity"));
        assertLockedAndFlat();
    }

    @Test
    void stopDoesNotPlaceASecondCloseWhileReduceIsUnresolved() {
        submit(1, 3);
        fake.next(Kind.TIMEOUT_FILLED);
        fake.lookupFails = true;
        submit(2, 1);

        stop();
        stop();
        assertEquals(2, fake.orderPosts().size(), "核实不了就不发新平仓单");
        assertEquals(0, closeOrders());

        fake.lookupFails = false;
        stop();
        assertEquals(1, closeOrders());
        assertLockedAndFlat();
    }

    @Test
    void stopBooksPartiallyFilledReduceWithoutAdvancingThenClosesRest() {
        submit(1, 3);
        fake.next(Kind.PARTIAL_WORKING, 0.5);
        submit(2, 0);
        fake.finish(lastOrder().getClientOrderId(), "EXPIRED", 0.5);

        stop();
        assertEquals("PARTIAL", rebalance(2).getStatus());
        assertLockedAndFlat();
    }

    @Test
    void stopSkipsWhileTheReduceRequestIsInFlight() throws Exception {
        submit(1, 3);
        Gate gate = holdNext("SELL");
        Thread rebalance = new Thread(() -> submit(2, 0));
        rebalance.start();
        gate.awaitArrival();

        stop();
        assertEquals(0, closeOrders(), "减仓在途时止损不得再发单");
        gate.release.countDown();
        rebalance.join(10_000);
        assertThreeWay("0", 0);
    }

    // ─── 未确认的加仓单 ─────────────────────────────

    @Test
    void stopDoesNotWaitForAnInFlightAddAndTheExtraFillIsClosed() throws Exception {
        submit(1, 3);
        Gate gate = holdNext("BUY");
        Thread rebalance = new Thread(() -> submit(2, 4));
        rebalance.start();
        gate.awaitArrival();

        stop();
        assertQty("0", local(SLOW));
        assertQty("0", fake.longQty());
        gate.release.countDown();
        rebalance.join(10_000);

        assertThreeWay("0", 0);
        assertFalse(state().getCloseExtra());
        assertTrue(state().getStopLocked());
        assertEquals(4, fake.orderPosts().size(), "开仓、加仓、止损、全平多出的仓位");
        assertLockedAndFlat();
    }

    @Test
    void stopWhileAddIsWorkingThenAddFillsLater() {
        submit(1, 3);
        fake.next(Kind.NEW_WORKING);
        submit(2, 4);
        stop();
        assertQty("0", local(SLOW));

        fake.finish(lastOrder().getClientOrderId().startsWith("vxt") ? lastOrder().getClientOrderId()
                : orders().get(1).getClientOrderId(), "FILLED", 1.0);
        poll();

        assertThreeWay("0", 0);
        assertLockedAndFlat();
    }

    @Test
    void stopAfterAddFilledButNotBooked() {
        submit(1, 3);
        fake.next(Kind.TIMEOUT_FILLED);
        fake.lookupFails = true;
        submit(2, 4);
        stop();
        assertQty("0.424", fake.longQty());

        fake.lookupFails = false;
        poll();
        assertThreeWay("0", 0);
        assertLockedAndFlat();
    }

    @Test
    void stopCloseItselfUnconfirmedWhenTheAddSettles() {
        submit(1, 3);
        fake.next(Kind.NEW_WORKING);
        submit(2, 4);
        String add = lastOrder().getClientOrderId();
        fake.next(Kind.TIMEOUT_FILLED);
        fake.lookupFails = true;
        stop();
        assertQty("1.273", local(SLOW));

        fake.lookupFails = false;
        fake.finish(add, "FILLED", 1.0);
        h.restart();
        for (int i = 0; i < 3; i++) poll();

        assertThreeWay("0", 0);
        assertFalse(state().getCloseExtra());
        assertLockedAndFlat();
    }

    @Test
    void extraCloseIsRetriedByThePollerEvenWhenTheStrategyIsDisabled() {
        submit(1, 3);
        fake.next(Kind.NEW_WORKING);
        submit(2, 4);
        String add = lastOrder().getClientOrderId();
        stop();
        h.jdbc.update("UPDATE stg_strategy SET enabled = 0, auto_trade = 0");
        fake.finish(add, "FILLED", 1.0);
        fake.defaultPlan = Plan.of(Kind.REJECT);
        poll();
        assertQty("0.424", local(SLOW));
        assertTrue(state().getCloseExtra());
        assertEquals(1, state().getAttempts());

        fake.defaultPlan = Plan.of(Kind.FILL);
        h.clearBackoff();
        poll();
        assertThreeWay("0", 0);
        assertFalse(state().getCloseExtra());
    }

    @Test
    void manualCloseBehavesLikeStopWithUnconfirmedAdd() {
        submit(1, 3);
        fake.next(Kind.NEW_WORKING);
        submit(2, 4);
        String add = lastOrder().getClientOrderId();
        trades().executeClose(open(SLOW));
        fake.finish(add, "FILLED", 1.0);
        poll();
        assertThreeWay("0", 0);
        assertLockedAndFlat();
    }

    @Test
    void unconfirmedOpenFromZeroIsBookedNormally() {
        fake.next(Kind.TIMEOUT_FILLED);
        fake.lookupFails = true;
        submit(1, 3);
        fake.lookupFails = false;
        poll();
        assertThreeWay("1.273", 3);
        assertFalse(state().getStopLocked());
    }

    @Test
    void noRebalanceWhileAStopCloseIsUnconfirmed() {
        submit(1, 3);
        fake.next(Kind.TIMEOUT_FILLED);
        fake.lookupFails = true;
        stop();
        int posts = fake.orderPosts().size();
        submit(2, 4);
        assertEquals(posts, fake.orderPosts().size(), "止损单未确认时不得加仓");
    }

    // ─── 止损价在锁内刷新后重新判断 ──────────────────

    @Test
    void staleStopPriceNoLongerHitAfterAddDoesNotClose() {
        submit(1, 3);
        Position stale = open(SLOW);
        assertQty("2760", stale.getStopLoss());
        fake.price = qty("2800");
        submit(2, 4);
        assertTrue(open(SLOW).getStopLoss().compareTo(qty("2740")) < 0, open(SLOW).getStopLoss().toString());

        stop(stale, "2750");
        assertEquals(0, closeOrders(), "新止损价没有被触发价碰到");
        assertEquals(4, state().getExecutedLevel());

        // 人工平仓不带触发价，照常平
        trades().executeClose(open(SLOW));
        assertQty("0", local(SLOW));
    }

    @Test
    void stopAndRebalanceRacingNeverLeaveTheThreeViewsApart() throws Exception {
        for (int round = 0; round < 12; round++) {
            submit(3 * round + 1, 3);
            assertThreeWay("1.273", 3);
            int target = round % 3 == 0 ? 4 : round % 3 == 1 ? 1 : 0;
            int current = 3 * round + 2;
            CountDownLatch go = new CountDownLatch(1);
            Position held = open(SLOW);
            Thread a = new Thread(() -> { await(go); submit(current, target); });
            Thread b = new Thread(() -> { await(go); stop(held, "2700"); });
            a.start();
            b.start();
            go.countDown();
            a.join(10_000);
            b.join(10_000);
            assertFalse(a.isAlive() || b.isAlive(), "死锁");
            poll();
            // 止损可能因为调仓正持有持仓锁而跳过；两种结局下交易所与本地都要一致
            assertEquals(0, fake.longQty().compareTo(local(SLOW)), "round " + round);
            assertNull(state().getPendingOrderId());
            if (open(SLOW) != null) trades().executeClose(open(SLOW));
            submit(3 * round + 3, 0);
            assertThreeWay("0", 0);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class Gate {
        final CountDownLatch arrived = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        void awaitArrival() throws InterruptedException {
            assertTrue(arrived.await(10, TimeUnit.SECONDS), "请求没有发出");
        }
    }

    /** 让下一个 TARGET 下单请求停在交易所门口 */
    private Gate holdNext(String side) {
        Gate gate = new Gate();
        fake.beforeHandle = (Call call) -> {
            if (call.isOrderPost() && side.equals(call.params().get("side"))
                    && call.params().getOrDefault("newClientOrderId", "").startsWith("vxt")) {
                fake.beforeHandle = c -> {};
                gate.arrived.countDown();
                try {
                    gate.release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        return gate;
    }
}
