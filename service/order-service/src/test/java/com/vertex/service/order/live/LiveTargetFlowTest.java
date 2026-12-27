package com.vertex.service.order.live;

import com.vertex.common.core.exception.BizException;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.service.impl.LiveTargetRebalanceService;
import com.vertex.service.order.service.impl.LiveTargetRebalanceTransaction;
import com.vertex.service.order.service.impl.OrderServiceImpl;
import com.vertex.service.order.support.FakeBinance.Call;
import com.vertex.service.order.support.FakeBinance.Kind;
import com.vertex.service.order.support.LiveHarness;
import com.vertex.service.order.task.FuturesOrderFillTask;
import com.vertex.service.order.task.StopLossTakeProfitTask;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 请求参数、成交结果矩阵、规则表，以及第一轮复核的 A / B 各条 */
class LiveTargetFlowTest extends LiveTestBase {

    // ─── A：启动与首次开仓 ──────────────────────────────

    @Test
    void contextStartsWithoutCircularReferenceIncludingScheduledTasks() {
        assertNotNull(h.bean(LiveTargetRebalanceService.class));
        assertNotNull(h.bean(LiveTargetRebalanceTransaction.class));
        assertNotNull(h.bean(FuturesOrderFillTask.class));
        assertNotNull(h.bean(StopLossTakeProfitTask.class));
    }

    @Test
    void firstOpenSettlesOnceWithStopFeeAndOwner() {
        submit(1, 3);

        assertThreeWay("1.273", 3);
        assertEquals(bar(1), state().getLastBarTime());
        assertNull(state().getPendingOrderId());
        assertNull(state().getPendingBarTime(), "清空的 pending 要真的写成 NULL");
        assertNull(state().getPendingPrePositionId());
        assertEquals(1, fake.orderPosts().size());
        Position position = open(SLOW);
        assertQty("2760", position.getStopLoss());
        assertEquals(1L, position.getCreateBy());
        assertEquals(2, position.getLeverage());
        assertEquals(MarginType.ISOLATED, position.getMarginType());
        // 开仓手续费 = 1.273 × 3000 × 0.0005，事务后记入
        assertQty("-1.9095", position.getRealizedPnl());
        assertEquals("SUCCESS", rebalance(1).getStatus());
    }

    @Test
    void paperTargetStillWorksAgainstTheNewColumns() {
        h.jdbc.update("UPDATE stg_strategy SET execution_mode = 'PAPER'");
        submit(1, 3);
        submit(2, 4);
        submit(3, 0);
        assertEquals(0, state().getExecutedLevel());
        assertEquals(3, orders().size());
        assertTrue(fake.orderPosts().isEmpty(), "模拟盘不向交易所下单");
    }

    @Test
    void bookingFailureAfterAFillIsNeverTreatedAsARejection() {
        fake.afterHandle = call -> {
            if (call.isOrderPost()) h.jdbc.execute("ALTER TABLE stg_target_rebalance RENAME TO hidden_rebalance");
        };
        submit(1, 3);
        fake.afterHandle = call -> {};
        assertEquals(OrderStatus.SUBMITTED, lastOrder().getStatus(), "整个入账事务回滚，订单仍待核实");
        assertQty("0", local(SLOW));
        h.jdbc.execute("ALTER TABLE hidden_rebalance RENAME TO stg_target_rebalance");
        poll();
        assertThreeWay("1.273", 3);
        assertEquals(1, fake.orderPosts().size());
    }

    // ─── 请求参数 ──────────────────────────────────────

    @Test
    void hedgeModeRequestsCarrySideAndPositionSideWithoutReduceOnly() {
        submit(1, 3);
        submit(2, 4);
        submit(3, 1);
        submit(4, 0);

        List<Call> posts = fake.orderPosts();
        assertEquals(4, posts.size());
        assertRequest(posts.get(0), "BUY", "1.273");
        assertRequest(posts.get(1), "BUY", "0.424");
        // 差额向下对齐：1.697 - 0.42445 = 1.27255 → 1.272，剩 0.425
        assertRequest(posts.get(2), "SELL", "1.272");
        assertRequest(posts.get(3), "SELL", "0.425");
        assertThreeWay("0", 0);
        assertEquals(PositionStatus.CLOSED, h.bean(com.vertex.service.order.mapper.PositionMapper.class)
                .selectList(null).get(0).getStatus());
        // 加仓前设置杠杆和保证金模式
        assertEquals("2", fake.callsTo("/leverage").get(0).params().get("leverage"));
        assertEquals("ISOLATED", fake.callsTo("/marginType").get(0).params().get("marginType"));
    }

    private static void assertRequest(Call call, String side, String quantity) {
        assertEquals(side, call.params().get("side"));
        assertEquals("LONG", call.params().get("positionSide"));
        assertEquals(quantity, call.params().get("quantity"));
        assertEquals("MARKET", call.params().get("type"));
        assertFalse(call.params().containsKey("reduceOnly"));
        assertFalse(call.params().containsKey("price"));
        String clientId = call.params().get("newClientOrderId");
        assertTrue(clientId.startsWith("vxt") && clientId.length() <= 36, clientId);
    }

    // ─── 加仓的各种结果 ─────────────────────────────────

    @Test
    void increaseExpiredPartialRecordsTargetAndDoesNotTopUp() {
        fake.next(Kind.EXPIRE_PARTIAL, 0.5);
        submit(1, 3);
        submit(1, 3);
        poll();

        assertThreeWay("0.636", 3);
        assertEquals(bar(1), state().getLastBarTime());
        assertEquals(1, fake.orderPosts().size(), "部分成交不补单");
        assertEquals("PARTIAL", rebalance(1).getStatus());
        assertTrue(rebalance(1).getMessage().contains("0.637"), rebalance(1).getMessage());
        awaitAlert("只成交");
    }

    @Test
    void increasePartiallyFilledIsNotTerminalUntilTheOrderEnds() {
        fake.next(Kind.PARTIAL_WORKING, 0.5);
        submit(1, 3);

        assertQty("0.636", fake.longQty());
        assertQty("0", local(SLOW));
        assertEquals(OrderStatus.SUBMITTED, lastOrder().getStatus());
        assertNotNull(state().getPendingOrderId());
        poll();
        submit(1, 3);
        assertEquals(1, fake.orderPosts().size(), "有未确认订单时不下新单");
        awaitAlert("结果未确认");

        fake.finish(lastOrder().getClientOrderId(), "FILLED", 1.0);
        poll();
        assertThreeWay("1.273", 3);
        assertEquals(1, fake.orderPosts().size());
    }

    @Test
    void increaseNewThenCanceledWithoutFillIsARejection() {
        fake.next(Kind.NEW_WORKING);
        submit(1, 3);
        fake.finish(lastOrder().getClientOrderId(), "CANCELED", 0);
        poll();

        assertThreeWay("0", 0);
        assertEquals(OrderStatus.REJECTED, lastOrder().getStatus());
        assertEquals(1, state().getAttempts());
        assertNull(state().getPendingOrderId());
    }

    @Test
    void increaseRejectedThreeTimesThenGivesUpAndNextBarStartsOver() {
        fake.defaultPlan = com.vertex.service.order.support.FakeBinance.Plan.of(Kind.REJECT);
        submit(1, 3);
        assertEquals(OrderStatus.REJECTED, lastOrder().getStatus());
        assertEquals(1, state().getAttempts());
        assertNull(state().getPendingOrderId());
        assertRetryAfterSeconds(60);
        submit(1, 3);
        assertEquals(1, fake.orderPosts().size(), "退避期内不下单");

        h.clearBackoff();
        submit(1, 3);
        assertEquals(2, state().getAttempts());
        assertNull(state().getLastBarTime());
        h.clearBackoff();
        submit(1, 3);
        h.clearBackoff();
        submit(1, 3);

        assertEquals(3, fake.orderPosts().size(), "最多 3 次");
        assertEquals(bar(1), state().getLastBarTime());
        assertEquals(0, state().getExecutedLevel());
        assertEquals("FAILED", rebalance(1).getStatus());
        assertQty("0", fake.longQty());
        awaitAlert("本根 K 线放弃");

        fake.defaultPlan = com.vertex.service.order.support.FakeBinance.Plan.of(Kind.FILL);
        submit(2, 3);
        assertThreeWay("1.273", 3);
        assertEquals(0, state().getAttempts());
    }

    @Test
    void newTargetDuringBackoffIsJudgedImmediatelyAndResetsAttempts() {
        fake.next(Kind.REJECT);
        submit(1, 3);
        fake.next(Kind.REJECT);
        submit(2, 4);

        assertEquals(2, fake.orderPosts().size());
        assertEquals(1, state().getAttempts());
        assertEquals(bar(2), state().getRetryBarTime());
        assertEquals(4, state().getRetryLevel());
        // 目标回到当前档数：不下单，重试上下文清掉
        submit(3, 0);
        assertEquals(2, fake.orderPosts().size());
        assertNull(state().getNextRetryTime());
        assertNull(state().getRetryBarTime());
        assertEquals(bar(3), state().getLastBarTime());
    }

    @Test
    void increaseTimeoutButFilledIsBookedByLookupWithoutResending() {
        fake.next(Kind.TIMEOUT_FILLED);
        submit(1, 3);

        assertThreeWay("1.273", 3);
        assertEquals(1, fake.orderPosts().size());
    }

    @Test
    void increaseTimeoutNeverArrivedIsRejectedAfterTwoNotFound() {
        fake.next(Kind.TIMEOUT_LOST);
        submit(1, 3);

        assertThreeWay("0", 0);
        assertEquals(OrderStatus.REJECTED, lastOrder().getStatus());
        assertEquals(1, fake.orderPosts().size(), "结果未知的加仓绝不直接重发");
        assertTrue(fake.callsTo("/order").stream().filter(c -> c.method().equals("GET")).count() >= 2);
        assertEquals(1, state().getAttempts(), "核实为不存在要计一次拒单");
        assertNull(state().getPendingOrderId());
        h.clearBackoff();
        submit(1, 3);
        assertThreeWay("1.273", 3);
    }

    @Test
    void increaseUnresolvedKeepsPendingAlertsOnceAndRecovers() {
        fake.next(Kind.TIMEOUT_FILLED);
        fake.lookupFails = true;
        submit(1, 3);
        for (int i = 0; i < 3; i++) {
            poll();
            submit(1, 3);
            submit(2, 4);
        }

        assertEquals(OrderStatus.SUBMITTED, lastOrder().getStatus());
        assertEquals(1, fake.orderPosts().size());
        assertQty("0", local(SLOW));
        awaitAlert("结果未确认");
        assertEquals(1, alerts("结果未确认"), "同一原因只告警一次");

        fake.lookupFails = false;
        poll();
        assertThreeWay("1.273", 3);
        assertEquals(bar(1), state().getLastBarTime());
    }

    @Test
    void notFoundWithinTenSecondsOfCreationIsNotConclusive() {
        fake.next(Kind.TIMEOUT_LOST);
        fake.lookupFails = true;
        submit(1, 3);
        fake.lookupFails = false;

        poll();
        assertEquals(OrderStatus.SUBMITTED, lastOrder().getStatus());
        h.ageOrders();
        poll();
        assertEquals(OrderStatus.REJECTED, lastOrder().getStatus());
        assertEquals(1, state().getAttempts(), "核实为拒单要计次");
        assertNull(state().getPendingOrderId());
    }

    // ─── 减仓 / 全平 ────────────────────────────────────

    @Test
    void reducePartialKeepsLevelThenFinishesAndAccumulatesOneRecord() {
        submit(1, 3);
        fake.next(Kind.EXPIRE_PARTIAL, 0.5);
        submit(2, 1);

        assertThreeWay("0.849", 3);
        assertEquals(bar(1), state().getLastBarTime());
        assertEquals("PARTIAL", rebalance(2).getStatus());
        assertEquals(3, rebalance(2).getToLevel());

        submit(2, 1);
        assertThreeWay("0.425", 1);
        assertEquals(bar(2), state().getLastBarTime());
        assertEquals("SUCCESS", rebalance(2).getStatus());
        assertEquals(1, rebalance(2).getToLevel());
        assertQty("-0.848", rebalance(2).getQuantity());
        assertQty("3000", rebalance(2).getPrice());
        assertEquals(lastOrder().getId(), rebalance(2).getOrderId());
        assertTrue(lastOrder().isPartialClose());
        // 减仓到位后下一次提交不再动作
        submit(2, 1);
        assertEquals(3, fake.orderPosts().size());
    }

    @Test
    void fullClosePartialKeepsLevelAndClosesTheRestNextTime() {
        submit(1, 3);
        fake.next(Kind.EXPIRE_PARTIAL, 0.5);
        submit(2, 0);

        assertThreeWay("0.637", 3);
        assertEquals(bar(1), state().getLastBarTime());
        assertFalse(lastOrder().isPartialClose());
        submit(2, 0);
        assertThreeWay("0", 0);
    }

    @Test
    void closePartiallyFilledWaitsForTheTerminalState() {
        submit(1, 3);
        fake.next(Kind.PARTIAL_WORKING, 0.5);
        submit(2, 0);
        assertQty("1.273", local(SLOW));
        assertEquals(OrderStatus.SUBMITTED, lastOrder().getStatus());

        fake.finish(lastOrder().getClientOrderId(), "FILLED", 1.0);
        poll();
        assertThreeWay("0", 0);
        assertEquals(2, fake.orderPosts().size());
    }

    @Test
    void closeRejectedNeverGivesUpAndBacksOffOneTwoFive() {
        submit(1, 3);
        fake.defaultPlan = com.vertex.service.order.support.FakeBinance.Plan.of(Kind.REJECT);
        long[] delays = {60, 120, 300, 300, 300};
        for (long delay : delays) {
            submit(2, 0);
            assertRetryAfterSeconds(delay);
            assertThreeWay("1.273", 3);
            assertEquals(bar(1), state().getLastBarTime(), "被拒不推进");
            int posts = fake.orderPosts().size();
            submit(2, 0);
            assertEquals(posts, fake.orderPosts().size(), "退避期内不下单");
            h.clearBackoff();
        }
        awaitAlert("平仓被拒");
        assertEquals(1, alerts("平仓被拒"), "持续告警但不刷屏");
        assertEquals(1, h.notifications.stream().filter(n -> n.startsWith("FINAL_GIVEUP")).count(),
                "重试阶段平仓服务自己的告警不重复发");

        fake.defaultPlan = com.vertex.service.order.support.FakeBinance.Plan.of(Kind.FILL);
        submit(2, 0);
        assertThreeWay("0", 0);
    }

    @Test
    void closeTimeoutButFilledIsBookedOnce() {
        submit(1, 3);
        fake.next(Kind.TIMEOUT_FILLED);
        submit(2, 0);
        assertThreeWay("0", 0);
        assertEquals(2, fake.orderPosts().size());
    }

    @Test
    void closeTimeoutNeverArrivedIsResentBecauseTheExchangeHasNoSuchOrder() {
        submit(1, 3);
        fake.next(Kind.TIMEOUT_LOST);
        submit(2, 0);
        assertThreeWay("0", 0);
        assertEquals(3, fake.orderPosts().size());
    }

    @Test
    void closeUnresolvedIsNotResent() {
        submit(1, 3);
        fake.next(Kind.TIMEOUT_FILLED);
        fake.lookupFails = true;
        submit(2, 0);
        poll();
        submit(2, 0);
        assertEquals(2, fake.orderPosts().size());
        assertQty("1.273", local(SLOW));

        fake.lookupFails = false;
        poll();
        assertThreeWay("0", 0);
    }

    @Test
    void externallyClosedPositionDuringReduceClosesTheWholeLocalPosition() {
        submit(1, 3);
        fake.setLeg("ETHUSDT", "LONG", BigDecimal.ZERO);
        submit(2, 1);
        assertQty("0", local(SLOW));
        submit(3, 1);
        assertEquals(0, state().getExecutedLevel());
        assertTrue(state().getStopLocked());
    }

    @Test
    void reduceBelowMinNotionalCountsAsDoneWithoutAnOrder() {
        fake.marginBalance = qty("100");
        submit(1, 4);
        assertThreeWay("0.016", 4);
        submit(2, 3);
        assertEquals(1, fake.orderPosts().size());
        assertEquals(1, orders().size());
        assertEquals(3, state().getExecutedLevel());
    }

    // ─── 写订单前的判断（B5 / B11 / B12） ───────────────

    @Test
    void increaseBelowMinNotionalWritesSkippedRecordButNoOrder() {
        fake.marginBalance = qty("50");
        submit(1, 1);

        assertTrue(orders().isEmpty());
        assertNull(state().getPendingOrderId());
        assertEquals(bar(1), state().getLastBarTime());
        assertEquals(0, state().getExecutedLevel());
        assertEquals("SKIPPED", rebalance(1).getStatus());
        awaitAlert("最小成交额");
    }

    @Test
    void oneWayAccountRefusesToOpenAndRecoversAfterSwitching() {
        fake.hedge = false;
        submit(1, 3);
        assertTrue(orders().isEmpty());
        assertTrue(fake.orderPosts().isEmpty());
        awaitAlert("不是双向持仓");
        assertEquals(1, state().getAttempts());

        fake.hedge = true;
        h.clearBackoff();
        submit(1, 3);
        assertThreeWay("1.273", 3);
    }

    @Test
    void unknownPositionModeSendsNothingAndWritesNoOrder() {
        fake.modeQueryFails = true;
        submit(1, 3);
        assertTrue(orders().isEmpty());
        assertTrue(fake.orderPosts().isEmpty());
        fake.modeQueryFails = false;
        submit(1, 3);
        assertThreeWay("1.273", 3);
    }

    @Test
    void leverageRejectionCountsAsRejectionWithoutAnOrder() {
        fake.leverageErrorCode = -4028;
        for (int i = 0; i < 3; i++) {
            submit(1, 3);
            h.clearBackoff();
        }
        submit(1, 3);
        assertTrue(orders().isEmpty());
        assertEquals("FAILED", rebalance(1).getStatus());
        assertEquals(bar(1), state().getLastBarTime());
        assertEquals(3, fake.callsTo("/leverage").size());
    }

    @Test
    void equityQueryFailureSendsNothingButFullCloseStillWorks() {
        fake.accountFails = true;
        submit(1, 3);
        assertTrue(orders().isEmpty());
        fake.accountFails = false;
        submit(1, 3);
        fake.accountFails = true;
        submit(2, 0);
        assertThreeWay("0", 0);
    }

    @Test
    void userMaxTradeCapitalCapsTheMargin() {
        h.maxTradeCapital = qty("1300");
        submit(1, 4);
        assertThreeWay("0.848", 4);
    }

    // ─── 核实的归属与并发（B14）、停用、手动同步、撤单 ──

    @Test
    void disabledStrategyAndSwitchedOffStillBooksThePendingFill() {
        fake.next(Kind.NEW_WORKING);
        submit(1, 3);
        h.jdbc.update("UPDATE stg_strategy SET enabled = 0, auto_trade = 0");
        fake.finish(lastOrder().getClientOrderId(), "FILLED", 1.0);
        poll();
        assertThreeWay("1.273", 3);
    }

    @Test
    void manualSyncUsesTheTargetReconciliationForAnOrderWithoutExchangeId() {
        fake.next(Kind.TIMEOUT_FILLED);
        fake.lookupFails = true;
        submit(1, 3);
        fake.lookupFails = false;
        assertNull(lastOrder().getExchangeOrderId());

        h.bean(FuturesOrderFillTask.class).syncOrderById(lastOrder().getId());
        assertThreeWay("1.273", 3);
    }

    @Test
    void unconfirmedTargetOrderCannotBeCancelledLocally() {
        fake.next(Kind.NEW_WORKING);
        submit(1, 3);
        assertThrows(BizException.class, () -> h.bean(OrderServiceImpl.class).cancel(lastOrder().getId()));
        assertEquals(OrderStatus.SUBMITTED, lastOrder().getStatus());
    }

    @Test
    void fillTaskAndRebalanceReconcilingTogetherBookOnce() throws Exception {
        for (int round = 0; round < 10; round++) {
            fake.next(Kind.NEW_WORKING);
            int level = round % 2 == 0 ? 3 : 0;
            if (level == 0) fake.next(Kind.FILL);
            submit(2 * round + 1, 3);
            fake.finish(lastOrder().getClientOrderId(), "FILLED", 1.0);
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            int current = 2 * round + 1;
            Thread a = new Thread(() -> { await(go); poll(); });
            Thread b = new Thread(() -> { await(go); submit(current, 3); });
            Thread c = new Thread(() -> { await(go); trades().reconcileTargetOrder(lastOrder()); });
            a.start();
            b.start();
            c.start();
            go.countDown();
            a.join();
            b.join();
            c.join();
            assertThreeWay("1.273", 3);
            // 清场，下一轮从空仓开始
            fake.defaultPlan = com.vertex.service.order.support.FakeBinance.Plan.of(Kind.FILL);
            h.jdbc.update("UPDATE stg_target_state SET stop_locked = 0");
            submit(2 * round + 2, 0);
            fake.orders.clear();
            assertThreeWay("0", 0);
        }
    }

    private static void await(java.util.concurrent.CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void settlingAnOrderThatIsNoLongerPendingRollsBackTheClaim() {
        fake.next(Kind.NEW_WORKING);
        submit(1, 3);
        com.vertex.model.entity.trading.Order order = lastOrder();
        h.jdbc.update("UPDATE stg_target_state SET pending_order_id = 1");
        order.setStatus(OrderStatus.REJECTED);
        order.setErrorMsg("x");

        assertThrows(IllegalStateException.class, () -> org.springframework.test.util.ReflectionTestUtils
                .invokeMethod(h.bean(LiveTargetRebalanceTransaction.class), "settle", slow, order));
        assertEquals(OrderStatus.SUBMITTED, lastOrder().getStatus());
    }

    private void assertRetryAfterSeconds(long seconds) {
        LocalDateTime next = state().getNextRetryTime();
        assertNotNull(next);
        long actual = ChronoUnit.SECONDS.between(LocalDateTime.now(ZoneOffset.UTC), next);
        assertTrue(actual > seconds - 10 && actual <= seconds, "重试间隔应约为 " + seconds + " 秒，实际 " + actual);
    }
}
