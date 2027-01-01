package com.vertex.service.order.live;

import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.support.FakeBinance;
import com.vertex.service.order.support.FakeBinance.Occupancy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 设计 9.3 #1、#2、#6、#7、#15：挂着止盈单时的各种平仓 */
class TpMakerCloseTest extends TpMakerTestBase {

    private void assertClosedCleanly(Position position, String clientId) {
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
        assertEquals(0, fake.longQty().signum());
        assertFalse(fake.byClientId(clientId).working(), "挂单应已撤销");
        tick();
        assertTrue(tpRows().stream().noneMatch(r -> r.getActiveFlag() != null), "不应有活动行");
        assertBooksMatchExchange();
    }

    /** #1 有挂单时止损 / 反手 / 人工 / 出场平仓都发市价单，三种只减仓占用模式各一遍 */
    @ParameterizedTest
    @CsvSource({"STOP,REJECT", "STOP,EXPIRE_RESTING", "STOP,SHRINK",
            "REVERSE,REJECT", "REVERSE,EXPIRE_RESTING", "REVERSE,SHRINK",
            "MANUAL,REJECT", "MANUAL,EXPIRE_RESTING", "MANUAL,SHRINK",
            "EXIT,REJECT", "EXIT,EXPIRE_RESTING", "EXIT,SHRINK"})
    void case01_everyCloseCancelsThenMarketCloses(String trigger, Occupancy occupancy) {
        fake.occupancy = occupancy;
        Position position = openWithTp();
        String clientId = tp().clientOrderId;
        switch (trigger) {
            case "STOP" -> trades().executeStopLossClose(position);
            case "REVERSE" -> sell();
            case "MANUAL" -> trades().executeManualClose(position);
            default -> trades().executeClose(position);
        }
        // 反手时开空也是一张 SELL 市价单
        assertEquals(trigger.equals("REVERSE") ? 2 : 1, marketCloses().size(), fake.calls.toString());
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
        assertFalse(fake.byClientId(clientId).working());
        tick();
        assertEquals(0, tpOrders().size());
        if (!trigger.equals("REVERSE")) assertClosedCleanly(position, clientId);
        else assertEquals(PositionSide.SHORT, fastPosition().getSide());
    }

    /** #2 撤单和查单都超时：release 的等待不超过 1.5 秒（含 DNS 类不可取消的卡顿） */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void case02_releaseIsBoundedWhenCancelAndLookupHang(boolean ignoresCancel) {
        Position position = openWithTp();
        fake.delayIgnoresCancel = ignoresCancel;
        fake.delayMillis = c -> isResting(c) && !c.isOrderPost() ? 6000L : 0L;
        long start = System.nanoTime();
        AtomicLong sentAt = new AtomicLong();
        fake.beforeHandle = c -> {
            if (c.isOrderPost() && "MARKET".equals(c.params().get("type"))) sentAt.set(System.nanoTime());
        };
        trades().executeStopLossClose(position);
        long waited = (sentAt.get() - start) / 1_000_000;
        assertTrue(waited >= 1000, "延迟没有生效: " + waited);
        assertTrue(waited <= 1700, "市价单等了 " + waited + "ms");
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
    }

    /** #2 重启后缓存是空的：release 里补记成交也不能去发没有超时上限的请求 */
    @Test
    void case02_releaseIsBoundedAfterRestartWithColdCaches() {
        Position position = openWithTp();
        fake.fill(tp().clientOrderId, 0.4);
        h.restart();
        fake.delayIgnoresCancel = true;
        fake.delayMillis = c -> c.path().endsWith("/exchangeInfo") && c.path().startsWith("/fapi/") ? 4000L : 0L;
        long start = System.nanoTime();
        assertEquals(com.vertex.service.order.service.impl.TpMakerService.Release.CLEAR,
                maker().release(position));
        long waited = (System.nanoTime() - start) / 1_000_000;
        assertTrue(waited <= 1700, "release 用了 " + waited + "ms");
        assertEquals(1, tpOrders().size());
    }

    /** #2 对账线程卡在查单上并持有挂单锁时，止损仍在限时内发出 */
    @Test
    void case02_releaseIsBoundedWhenReconcilerHoldsTheLock() throws Exception {
        Position position = openWithTp();
        AtomicBoolean first = new AtomicBoolean(true);
        fake.delayIgnoresCancel = true;
        fake.delayMillis = c -> isResting(c) && (first.getAndSet(false) || c.method().equals("DELETE"))
                ? 4000L : 0L;
        Thread reconciler = new Thread(this::tick);
        reconciler.start();
        while (first.get()) Thread.sleep(5);
        AtomicLong sentAt = new AtomicLong();
        fake.beforeHandle = c -> {
            if (c.isOrderPost() && "MARKET".equals(c.params().get("type"))) sentAt.set(System.nanoTime());
        };
        long start = System.nanoTime();
        trades().executeStopLossClose(position);
        assertTrue((sentAt.get() - start) / 1_000_000 <= 1700, "等了 " + (sentAt.get() - start) / 1_000_000);
        reconciler.join();
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
    }

    /** #6 补充要求 1：插行后、请求前、请求中、返回后四个点止损，都看得到这张单 */
    @ParameterizedTest
    @ValueSource(strings = {"AFTER_INSERT", "BEFORE_REQUEST", "IN_FLIGHT", "AFTER_RESPONSE"})
    void case06_stopSeesTheOrderAtEveryPoint(String point) throws Exception {
        buy();
        Position position = fastPosition();
        List<Object> seen = new ArrayList<>();
        AtomicBoolean done = new AtomicBoolean();
        Runnable stop = () -> {
            if (!done.compareAndSet(false, true)) return;
            Thread closer = new Thread(() -> {
                Position copy = position(position.getId());
                if (point.equals("AFTER_INSERT")) {
                    seen.add(maker().release(copy));
                } else {
                    trades().executeStopLossClose(copy);
                    seen.add("closed");
                }
            });
            closer.start();
            try {
                closer.join(8000);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        };
        switch (point) {
            case "AFTER_INSERT" -> h.crash.onWrite = statement -> {
                if (statement.endsWith("TpOrderMapper.insert")) stop.run();
            };
            case "BEFORE_REQUEST" -> fake.beforeHandle = c -> {
                // 插行之后、挂单请求之前的最后一个请求是 positionRisk 之后的持仓模式查询；直接卡在挂单请求发出前
                if (c.isOrderPost() && isResting(c)) stop.run();
            };
            case "IN_FLIGHT" -> {
                AtomicBoolean posted = new AtomicBoolean();
                fake.delayMillis = c -> {
                    if (c.isOrderPost() && isResting(c) && posted.compareAndSet(false, true)) stop.run();
                    return 0L;
                };
            }
            default -> fake.afterHandle = c -> {
                if (c.isOrderPost() && isResting(c)) stop.run();
            };
        }
        tick();
        assertEquals(1, seen.size(), "另一线程应已执行完");
        assertTrue(done.get());
        if (point.equals("AFTER_INSERT")) {
            // 行已登记：release 看得到（不是 CLEAR 的“没有挂单”路径），且请求不再发出
            assertEquals(1, tpRows().size());
            assertTrue(fake.restingOrders().isEmpty(), "发送前应放弃");
        } else {
            assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
        }
        assertTrue(fake.workingResting().isEmpty());
        tick();
        ageTpRows(5);
        tick();
        tick();
        assertTrue(tpRows().stream().noneMatch(r -> r.getActiveFlag() != null), tpRows().toString());
        assertBooksMatchExchange();
    }

    /** #6 对账线程正在入账（持有持仓锁）时，止损等它而不是跳过 */
    @Test
    void case06_closeWaitsForBooking() throws Exception {
        Position position = openWithTp();
        fake.fill(tp().clientOrderId, 0.4);
        Thread[] closer = new Thread[1];
        h.crash.onWrite = statement -> {
            if (closer[0] == null && statement.endsWith("OrderMapper.insert")) {
                closer[0] = new Thread(() -> trades().executeStopLossClose(position));
                closer[0].start();
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        tick();
        closer[0].join(8000);
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
        assertBooksMatchExchange();
    }

    /** #7 #15 撤单返回 -2011 实为已全部成交：补记、不发市价单、不触发熔断、写冷静期、发通知 */
    @Test
    void case07_filledBeforeStop() {
        h.jdbc.update("UPDATE stg_strategy SET pause_on_stop_loss = 1 WHERE id = ?", FAST);
        Position position = openWithTp();
        position.setUnrealizedPnl(new BigDecimal("-100"));
        fake.fill(tp().clientOrderId, 1.0);
        trades().executeStopLossClose(position);
        assertTrue(marketCloses().isEmpty());
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
        var pause = reload(fast).getTradingPausedUntil();
        assertNotNull(pause, "应有短冷静期");
        assertTrue(pause.isBefore(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(9)),
                "不应触发 24 小时熔断: " + pause);
        tick();
        assertEquals(1, h.notifications.stream().filter(n -> n.startsWith("FILLED:vxp")).count());
        assertBooksMatchExchange();
    }

    /** #15 成交已发生还没入账时来反向信号：补记后照常开反向仓；重复对账不再记 */
    @Test
    void case15_filledBeforeReverse() {
        Position position = openWithTp();
        fake.fill(tp().clientOrderId, 1.0);
        h.jdbc.update("UPDATE stg_strategy SET trading_paused_until = NULL");
        sell();
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
        assertTrue(marketCloses().stream().noneMatch(c -> c.params().containsKey("reduceOnly")));
        tick();
        assertEquals(1, tpOrders().size());
    }

    /** #15 部分成交后止损：记增量、市价平剩余；两次部分成交之间止损只记差额 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void case15_stopAfterPartialFills(boolean bookedFirstPart) {
        Position position = openWithTp();
        String clientId = tp().clientOrderId;
        fake.fill(clientId, 0.3);
        if (bookedFirstPart) {
            tick();
            fake.fill(clientId, 0.6);
        }
        trades().executeStopLossClose(position);
        assertEquals(bookedFirstPart ? 2 : 1, tpOrders().size());
        assertTrue(tpOrders().stream().allMatch(Order::isPartialClose));
        assertClosedCleanly(position, clientId);
    }

    /** #15 撤单超时、查单成功：按查到的终态处理 */
    @Test
    void case15_cancelFailsLookupShowsWorking() {
        Position position = openWithTp();
        String clientId = tp().clientOrderId;
        fake.cancelFails = true;
        trades().executeStopLossClose(position);
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
        fake.cancelFails = false;
        tick();
        assertFalse(fake.byClientId(clientId).working());
    }

    /** #7 -2022 后再撤一次并按剩余数量重试 */
    @Test
    void case07_reduceOnlyRejectedThenShrunkRetry() throws Exception {
        Position position = openWithTp();
        fake.fill(tp().clientOrderId, 0.4);
        fake.cancelFails = true;
        fake.lookupFails = true;
        fake.afterHandle = c -> {
            if (c.isOrderPost()) {
                fake.cancelFails = false;
                fake.lookupFails = false;
            }
        };
        trades().executeStopLossClose(position);
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
        assertEquals(2, marketCloses().size());
        assertTrue(new BigDecimal(marketCloses().get(1).params().get("quantity"))
                .compareTo(new BigDecimal(marketCloses().get(0).params().get("quantity"))) < 0);
        assertBooksMatchExchange();
        assertEquals(1, alertsOf("TP_REDUCE_ONLY_RETRY"));
        assertEquals(1, alertsOf("TP_CANCEL_PENDING"));
    }

    /** #7 交易所把超量单缩量成交：按实际成交量记，挂单那部分之后补记 */
    @Test
    void case07_shrunkMarketOrderBookedByExecutedQuantity() {
        Position position = openWithTp();
        String clientId = tp().clientOrderId;
        fake.shrinkOversize = true;
        fake.fill(clientId, 0.4);
        BigDecimal filledByTp = fake.byClientId(clientId).executed;
        fake.cancelFails = true;
        fake.lookupFails = true;
        trades().executeStopLossClose(position);
        assertEquals(0, fake.longQty().signum());
        assertQty(filledByTp.toPlainString(), position(position.getId()).getQuantity());
        fake.cancelFails = false;
        fake.lookupFails = false;
        tick();
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
        assertBooksMatchExchange();
    }

    /** #7 外部平仓守卫：挂单成交未结清时不能按标记价把整笔记成市价平仓（-2022 和其他拒单都一样） */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void case07_externalCloseGuard(boolean otherRejection) {
        Position position = openWithTp();
        fake.fill(tp().clientOrderId, 1.0);
        fake.cancelFails = true;
        fake.lookupFails = true;
        if (otherRejection) fake.planner = c -> FakeBinance.Plan.of(FakeBinance.Kind.REJECT);
        trades().executeStopLossClose(position);
        fake.planner = null;
        assertEquals(PositionStatus.OPEN, position(position.getId()).getStatus());
        assertTrue(orders().stream().noneMatch(o -> o.getOrderType() == OrderType.MARKET && o.isReduceOnly()
                && o.getStatus() == OrderStatus.FILLED));
        fake.cancelFails = false;
        fake.lookupFails = false;
        tick();
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
        assertQty("3060", position(position.getId()).getClosePrice());
        assertBooksMatchExchange();
    }

    /** 撤单接口单独故障且只减仓被拒（接受的残余风险）：告警、不去掉 reduceOnly，恢复后能平 */
    @Test
    void case07_cancelOutageWithRejectingExchange() throws Exception {
        fake.occupancy = Occupancy.REJECT;
        Position position = openWithTp();
        fake.cancelFails = true;
        trades().executeStopLossClose(position);
        assertEquals(PositionStatus.OPEN, position(position.getId()).getStatus());
        assertTrue(marketCloses().stream().allMatch(c -> "LONG".equals(c.params().get("positionSide"))));
        assertEquals(1, alertsOf("TP_CANCEL_PENDING"));
        fake.cancelFails = false;
        trades().executeStopLossClose(position(position.getId()));
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
    }

    /** #15 市价平仓没下成：60 秒静默内不补挂 */
    @Test
    void case15_noReplaceRightAfterFailedClose() {
        Position position = openWithTp();
        fake.planner = c -> FakeBinance.Plan.of(FakeBinance.Kind.REJECT);
        trades().executeStopLossClose(position);
        fake.planner = null;
        tick();
        tick();
        assertTrue(fake.workingResting().isEmpty());
        advance(61_000);
        tick();
        assertEquals(1, fake.workingResting().size());
    }

    /** #15 市价平仓结果未知：不补挂 */
    @Test
    void case15_noReplaceWhileCloseUnknown() {
        Position position = openWithTp();
        fake.next(FakeBinance.Kind.NEW_WORKING);
        trades().executeStopLossClose(position);
        advance(61_000);
        tick();
        assertTrue(fake.workingResting().isEmpty());
    }

    /** #15 全平后撤掉同策略还挂着的限价开仓单 */
    @Test
    void case15_restingOpenOrderCanceledAfterTpClose() {
        h.enableSlippage();
        fake.next(FakeBinance.Kind.PARTIAL_WORKING, 0.5);
        buy();
        String openId = fake.lastOrder().clientOrderId;
        tick();
        assertTrue(fake.restingOrders().isEmpty(), "#5 开仓单没结束不挂");
        h.jdbc.update("UPDATE trd_order SET status = 'FILLED' WHERE client_order_id = ?", openId);
        tick();
        h.jdbc.update("UPDATE trd_order SET status = 'SUBMITTED' WHERE client_order_id = ?", openId);
        fake.fill(tp().clientOrderId, 1.0);
        tick();
        assertNull(fastPosition());
        assertFalse(fake.byClientId(openId).working(), "开仓挂单应被撤");
    }

    /** #4 补充要求 4：挂单全平与市价止盈全平逐字段一致 */
    @Test
    void case04_makerCloseMatchesMarketClose() {
        fake.makerFeeRate = fake.feeRate;
        Position maker = openWithTp();
        fake.fill(tp().clientOrderId, 1.0);
        fake.price = new BigDecimal("3060");
        tick();
        Position a = position(maker.getId());
        var makerPause = reload(fast).getTradingPausedUntil();
        long makerFilled = h.notifications.stream().filter(n -> n.startsWith("FILLED:vxp")).count();

        resetFast();
        setUpTp();
        h.tpMakerGate(false);
        fake.makerFeeRate = fake.feeRate;
        buy();
        Position market = fastPosition();
        fake.price = new BigDecimal("3060");
        h.bean(com.vertex.service.order.task.TakeProfitChecker.class)
                .checkTakeProfit(market, fake.price, fake.price);
        Position b = position(market.getId());

        assertEquals(b.getStatus(), a.getStatus());
        assertEquals(0, b.getQuantity().compareTo(a.getQuantity()));
        assertEquals(0, b.getRealizedPnl().compareTo(a.getRealizedPnl()),
                b.getRealizedPnl() + " / " + a.getRealizedPnl());
        assertEquals(0, b.getUnrealizedPnl().compareTo(a.getUnrealizedPnl()));
        assertEquals(0, b.getClosePrice().compareTo(a.getClosePrice()));
        assertEquals(0, b.getCurrentPrice().compareTo(a.getCurrentPrice()));
        assertEquals(b.getStopLoss(), a.getStopLoss());
        assertEquals(b.getTakeProfit(), a.getTakeProfit());
        assertEquals(b.getTakeProfitStage(), a.getTakeProfitStage());
        assertNotNull(a.getClosedAt());
        assertNotNull(b.getClosedAt());
        assertEquals(makerPause, reload(fast).getTradingPausedUntil());
        assertEquals(1, makerFilled);
        assertEquals(1, h.notifications.stream().filter(n -> n.startsWith("FILLED:vxc")).count());
    }
}
