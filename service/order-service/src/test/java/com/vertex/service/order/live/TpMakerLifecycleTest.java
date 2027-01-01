package com.vertex.service.order.live;

import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.support.FakeBinance;
import com.vertex.service.order.support.FakeBinance.Kind;
import com.vertex.service.order.support.SimulatedCrash;
import com.vertex.service.order.task.FuturesOrderFillTask;
import com.vertex.service.order.task.TakeProfitChecker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 设计 9.3 #4、#5、#8、#9、#11、#12：开关、适用条件、拒单、重启、变更、手续费 */
class TpMakerLifecycleTest extends TpMakerTestBase {

    private boolean marketTakeProfit(Position position) {
        return h.bean(TakeProfitChecker.class)
                .checkTakeProfit(position, new BigDecimal("3061"), new BigDecimal("3061"));
    }

    private void change(java.util.function.Consumer<Strategy> c) {
        Strategy s = reload(fast);
        c.accept(s);
        h.bean(StrategyRefMapper.class).updateById(s);
    }

    private void updatePosition(String set, Object... args) {
        h.jdbc.update("UPDATE trd_position SET " + set + " WHERE status = 'OPEN'", args);
    }

    // ─── #4 开关关闭 ─────────────────────────────────────

    /** #4 没执行 V57：启动、开仓、对账、平仓、查询都正常 */
    @Test
    void case04_worksWithoutTheTables() {
        h.jdbc.execute("DROP TABLE trd_tp_order");
        h.jdbc.execute("DROP TABLE stg_strategy_tp");
        h.restart();
        buy();
        tick();
        tick();
        Position position = fastPosition();
        trades().executeClose(position);
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
        assertTrue(fake.restingOrders().isEmpty());
        sell();
        assertNotNull(fastPosition());
    }

    /** 补充要求 2 闸门关且没有活动行：不发任何新请求 */
    @Test
    void case04_gateOffSendsNothing() {
        h.tpMakerGate(false);
        buy();
        int before = fake.calls.size();
        tick();
        h.restart();
        tick();
        advance(400_000);
        tick();
        // 现货侧的交易对同步与本功能无关
        assertEquals(List.of(), fake.calls.subList(before, fake.calls.size()).stream()
                .filter(c -> c.path().startsWith("/fapi/")).toList());
    }

    /** 补充要求 2 闸门关闭但库里还有活动行：启动后撤掉；撤掉前 release 仍有效 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void case11_gateOffWithLeftoverOrder(boolean closeBeforeFirstRound) {
        Position position = openWithTp();
        String clientId = tp().clientOrderId;
        h.tpMakerGate(false);
        h.restart();
        if (closeBeforeFirstRound) {
            trades().executeClose(position);
        } else {
            tick();
        }
        assertFalse(fake.byClientId(clientId).working());
        tick();
        assertTrue(tpRows().stream().noneMatch(r -> r.getActiveFlag() != null));
        assertEquals(1, fake.restingOrders().size(), "不再新挂");
    }

    // ─── #5 不适用 ───────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"STAGED", "NO_TP", "TARGET_STRATEGY", "COINM", "SPOT", "OLD_POSITION", "BAD_ID_TIME",
            "OTHER_POSITION", "RISK_MISMATCH", "SUBMITTED_ORDER", "STOP_CROSSED", "MIN_NOTIONAL", "SWITCH_OFF"})
    void case05_notApplicable(String why) {
        buy();
        switch (why) {
            case "STAGED" -> change(s -> {
                s.setTakeProfitPct1(new BigDecimal("1"));
                s.setTakeProfitSize1(new BigDecimal("50"));
            });
            case "NO_TP" -> updatePosition("take_profit = NULL");
            case "TARGET_STRATEGY" -> h.jdbc.update("UPDATE stg_strategy SET strategy_type = 'TARGET' WHERE id = ?", FAST);
            case "COINM" -> updatePosition("market_type = 'COINM'");
            case "SPOT" -> updatePosition("market_type = 'SPOT'");
            case "OLD_POSITION" -> h.jdbc.update("UPDATE stg_strategy_tp SET enabled_at_ms = ?",
                    System.currentTimeMillis() + 60_000);
            case "BAD_ID_TIME" -> updatePosition("create_time = DATEADD('HOUR', -3, create_time)");
            case "OTHER_POSITION" -> {
                Position other = fastPosition();
                other.setId(null);
                other.setStrategyId(99L);
                other.setSide(PositionSide.SHORT);
                h.bean(PositionMapper.class).insert(other);
            }
            case "RISK_MISMATCH" -> fake.setLeg("ETHUSDT", "LONG", new BigDecimal("5"));
            case "SUBMITTED_ORDER" -> h.jdbc.update("UPDATE trd_order SET status = 'SUBMITTED'");
            case "STOP_CROSSED" -> h.spotPrice = new BigDecimal("1000");
            case "MIN_NOTIONAL" -> {
                updatePosition("quantity = 0.001");
                fake.setLeg("ETHUSDT", "LONG", new BigDecimal("0.001"));
            }
            default -> switchOff();
        }
        tick();
        tick();
        assertTrue(fake.restingOrders().isEmpty(), why);
        assertTrue(tpRows().isEmpty(), why);
    }

    // ─── #8 拒单与市价兜底 ───────────────────────────────

    /** #8 挂单有效时市价止盈让位（现货到价合约未到）；核实过期、重启后恢复 */
    @Test
    void case08_marketTakeProfitYieldsOnlyWhileVerified() {
        Position position = openWithTp();
        assertFalse(marketTakeProfit(position));
        advance(16_000);
        assertTrue(marketTakeProfit(position(position.getId())));
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
        assertTrue(fake.workingResting().isEmpty());
    }

    @Test
    void case08_restartUsesMarketUntilVerifiedAgain() {
        Position position = openWithTp();
        h.restart();
        assertFalse(maker().covers(position));
        tick();
        assertTrue(maker().covers(position(position.getId())));
    }

    /** #8 #9 -5022 / EXPIRED / 拒单 / 超时 / 币安上被撤：市价止盈照常 */
    @ParameterizedTest
    @ValueSource(strings = {"GTX_REJECT", "GTX_EXPIRE", "REJECT", "LOST", "CANCELED_ON_EXCHANGE", "LOOKUP_DOWN"})
    void case08_marketTakeProfitRecovers(String why) {
        buy();
        switch (why) {
            case "GTX_REJECT", "GTX_EXPIRE" -> {
                fake.gtxExpires = why.equals("GTX_EXPIRE");
                h.spotPrice = fake.price;
                fake.price = new BigDecimal("3070");
            }
            case "REJECT" -> fake.nextResting(Kind.REJECT);
            case "LOST" -> fake.nextResting(Kind.TIMEOUT_LOST);
            default -> {}
        }
        tick();
        if (why.equals("CANCELED_ON_EXCHANGE")) {
            fake.finish(tp().clientOrderId, "CANCELED", 0);
            tick();
        }
        if (why.equals("LOOKUP_DOWN")) {
            fake.lookupFails = true;
            tick();
        }
        assertTrue(marketTakeProfit(fastPosition()), why);
        assertNull(fastPosition(), why);
    }

    /** #8 连续被拒：30 秒、2 分钟后重试，第 4 次不再挂，只告警一次 */
    @Test
    void case08_backoffThenStop() throws Exception {
        buy();
        for (int i = 0; i < 10; i++) fake.nextResting(Kind.REJECT);
        tick();
        tick();
        assertEquals(1, restingPosts());
        advance(31_000);
        tick();
        assertEquals(2, restingPosts());
        advance(60_000);
        tick();
        assertEquals(2, restingPosts());
        advance(200_000);
        tick();
        assertEquals(3, restingPosts());
        advance(10_000_000);
        tick();
        tick();
        assertEquals(3, restingPosts());
        assertEquals(1, alertsOf("TP_STOPPED"));
        // 止盈价改了之后重新计数
        updatePosition("take_profit = 3090");
        tick();
        assertEquals(4, restingPosts());
    }

    private long restingPosts() {
        return fake.orderPosts().stream().filter(TpMakerTestBase::isResting).count();
    }

    // ─── #9 重启与外部操作 ───────────────────────────────

    /** #9 插了 PLACING、请求没发就中断：两次查不到且超龄后结束，重新挂 */
    @Test
    void case09_crashBeforeSend() {
        buy();
        h.crash.onWrite = s -> {
            if (s.endsWith("TpOrderMapper.insert")) throw new SimulatedCrash("after insert");
        };
        assertThrows(SimulatedCrash.class, this::tick);
        h.crash.onWrite = s -> {};
        h.restart();
        tick();
        assertEquals(TpOrder.State.PLACING, tpRows().get(0).getState());
        ageTpRows(5);
        tick();
        tick();
        tick();
        assertEquals(TpOrder.State.DONE, tpRows().get(0).getState());
        tp();
    }

    /** #9 请求已发、没收到响应（含进程中断）：查到后接管，不重复挂 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void case09_noResponse(boolean crash) {
        buy();
        if (crash) {
            fake.afterHandle = c -> {
                if (c.isOrderPost() && isResting(c)) throw new SimulatedCrash("response lost");
            };
            try {
                tick();
            } catch (Throwable expected) {
                // 模拟中断
            }
            h.restart();
        } else {
            fake.nextResting(Kind.TIMEOUT_FILLED);
            tick();
            assertEquals(TpOrder.State.UNKNOWN, tpRows().get(0).getState());
        }
        tick();
        tick();
        assertEquals(1, fake.restingOrders().size());
        assertEquals(TpOrder.State.RESTING, tpRows().get(0).getState());
    }

    /** #9 #3 入账过程中任意一次写库前后中断，重启后恰好记一次（含手续费） */
    @Test
    void case09_crashAnywhereWhileBooking() {
        int points = 0;
        for (boolean after : new boolean[]{false, true}) {
            for (int index = 0; ; index++) {
                resetFast();
                setUpTp();
                Position position = openWithTp();
                BigDecimal before = position.getRealizedPnl();
                fake.fill(tp().clientOrderId, 1.0);
                h.crash.arm(index, after);
                boolean crashed = false;
                try {
                    tick();
                } catch (SimulatedCrash e) {
                    crashed = true;
                }
                h.crash.arm(-1, false);
                if (!crashed) break;
                points++;
                h.restart();
                for (int i = 0; i < 3; i++) tick();
                assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus(), "index " + index);
                assertEquals(1, tpOrders().size(), "index " + index);
                BigDecimal gross = new BigDecimal("60").multiply(position.getQuantity());
                BigDecimal fee = new BigDecimal("3060").multiply(position.getQuantity()).multiply(fake.makerFeeRate);
                assertEquals(0, before.add(gross).subtract(fee)
                        .compareTo(position(position.getId()).getRealizedPnl()), "index " + index + " " + after);
                assertBooksMatchExchange();
            }
        }
        assertTrue(points >= 8, "只覆盖了 " + points);
    }

    /** #9 撤单已发没确认（CANCELING）重启后查清 */
    @Test
    void case09_restartWhileCanceling() {
        Position position = openWithTp();
        String clientId = tp().clientOrderId;
        updatePosition("take_profit = NULL");
        fake.cancelFails = true;
        tick();
        assertEquals(TpOrder.State.CANCELING, tpRows().get(0).getState());
        h.restart();
        fake.cancelFails = false;
        tick();
        assertFalse(fake.byClientId(clientId).working());
        assertEquals(TpOrder.State.DONE, tpRows().get(0).getState());
    }

    /** #3 两个线程同时对账和平仓，只记一次 */
    @Test
    void case03_concurrentBooking() throws Exception {
        for (int round = 0; round < 15; round++) {
            resetFast();
            setUpTp();
            Position position = openWithTp();
            fake.fill(tp().clientOrderId, 0.5);
            Thread a = new Thread(this::tick);
            Thread b = new Thread(() -> trades().executeClose(position));
            a.start();
            b.start();
            a.join();
            b.join();
            trades().executeClose(fastPosition() != null ? fastPosition() : position);
            tick();
            tick();
            assertEquals(1, tpOrders().size());
            assertNull(fastPosition());
            assertBooksMatchExchange();
        }
    }

    /** #3 两个写入方同时给同一段成交入账：booked_qty 条件更新保证只有一个成功 */
    @Test
    void case03_concurrentBookersClaimOnce() throws Exception {
        Position position = openWithTp();
        FakeBinance.FakeOrder order = tp();
        fake.fill(order.clientOrderId, 0.4);
        var remote = new com.alibaba.fastjson2.JSONObject()
                .fluentPut("orderId", order.orderId).fluentPut("status", order.status)
                .fluentPut("executedQty", order.executed.toPlainString())
                .fluentPut("cumQuote", order.quote.toPlainString());
        var booker = h.bean(com.vertex.service.order.service.impl.TpOrderBooker.class);
        Long rowId = tpRows().get(0).getId();
        Thread[] second = new Thread[1];
        h.crash.onWrite = statement -> {
            if (second[0] == null && statement.endsWith("TpOrderMapper.update")) {
                // 第一个事务已占住行、还没提交时，第二个读到的仍是旧值
                second[0] = new Thread(() -> booker.book(rowId, remote));
                second[0].start();
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        booker.book(rowId, remote);
        second[0].join(8000);
        h.crash.onWrite = s -> {};
        assertEquals(1, tpOrders().size());
        assertQty(position.getQuantity().subtract(order.executed).toPlainString(), fastPosition().getQuantity());
    }

    /** #6 对账线程手里的旧状态不能盖掉别人写下的 CANCELING */
    @Test
    void case06_staleStateDoesNotOverrideCanceling() {
        buy();
        fake.beforeHandle = c -> {
            if (c.isOrderPost() && isResting(c)) h.jdbc.update("UPDATE trd_tp_order SET state = 'CANCELING'");
        };
        tick();
        fake.beforeHandle = c -> {};
        assertTrue(fake.workingResting().isEmpty(), "请求返回后应立即撤掉");
        assertEquals(TpOrder.State.DONE, tpRows().get(0).getState());
    }

    /** #9 入账持续失败：只告警一次，恢复后补记一次 */
    @Test
    void case09_persistentBookingFailureAlertsOnce() throws Exception {
        openWithTp();
        fake.fill(tp().clientOrderId, 1.0);
        h.crash.onWrite = statement -> {
            if (statement.endsWith("OrderMapper.insert")) throw new IllegalStateException("db down");
        };
        for (int i = 0; i < 6; i++) tick();
        assertEquals(1, alertsOf("TP_ABNORMAL"));
        h.crash.onWrite = s -> {};
        tick();
        assertEquals(1, tpOrders().size());
        assertBooksMatchExchange();
    }

    /** #9 手工平仓 / 强平：挂单失效，不重挂，本地按现有方式处理 */
    @Test
    void case09_positionClosedOnExchange() {
        openWithTp();
        fake.finish(tp().clientOrderId, "EXPIRED", 0);
        fake.setLeg("ETHUSDT", "LONG", BigDecimal.ZERO);
        tick();
        advance(10_000_000);
        tick();
        assertEquals(1, fake.restingOrders().size());
        assertNotNull(fastPosition());
        trades().executeClose(fastPosition());
        assertNull(fastPosition());
    }

    /** #9 孤儿单：只撤本库已结束的 vxp 单；库里没有的只告警一次；用户自己的单不动 */
    @Test
    void case09_orphans() throws Exception {
        openWithTp();
        FakeBinance.FakeOrder orphan = tp();
        h.jdbc.update("UPDATE trd_tp_order SET active_flag = NULL, state = 'DONE'");
        switchOff();
        h.restart();
        FakeBinance.FakeOrder unknown = foreign("vxp123456");
        FakeBinance.FakeOrder users = foreign("web_user_order");
        FakeBinance.FakeOrder ours = foreign("vxo999");
        tick();
        advance(301_000);
        tick();
        assertFalse(orphan.working());
        assertTrue(unknown.working());
        assertTrue(users.working());
        assertTrue(ours.working());
        assertEquals(1, alertsOf("TP_UNKNOWN_ORDER"));
    }

    private FakeBinance.FakeOrder foreign(String clientId) {
        FakeBinance.FakeOrder order = new FakeBinance.FakeOrder();
        order.orderId = "1" + clientId.hashCode();
        order.clientOrderId = clientId;
        order.symbol = "ETHUSDT";
        order.side = "SELL";
        order.positionSide = "LONG";
        order.quantity = BigDecimal.ONE;
        order.price = new BigDecimal("9000");
        fake.orders.add(order);
        return order;
    }

    // ─── #11 系统内变更 ──────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"TP_CHANGED", "TP_CLEARED", "ADDED", "REDUCED", "SWITCH_OFF", "DISABLED", "DELETED",
            "GATE_OFF", "OTHER_POSITION", "EXCHANGE_MISMATCH"})
    void case11_changes(String change) {
        openWithTp();
        String first = tp().clientOrderId;
        switch (change) {
            case "TP_CHANGED" -> updatePosition("take_profit = 3090");
            case "TP_CLEARED" -> updatePosition("take_profit = NULL");
            case "ADDED" -> {
                updatePosition("quantity = quantity + 0.1");
                fake.setLeg("ETHUSDT", "LONG", fake.longQty().add(new BigDecimal("0.1")));
            }
            case "REDUCED" -> {
                updatePosition("quantity = quantity - 0.1");
                fake.setLeg("ETHUSDT", "LONG", fake.longQty().subtract(new BigDecimal("0.1")));
            }
            case "SWITCH_OFF" -> switchOff();
            case "DISABLED" -> h.jdbc.update("UPDATE stg_strategy SET enabled = 0, auto_trade = 0");
            case "DELETED" -> h.jdbc.update("UPDATE stg_strategy SET deleted = 1 WHERE id = ?", FAST);
            case "GATE_OFF" -> h.tpMakerGate(false);
            case "OTHER_POSITION" -> {
                Position other = fastPosition();
                other.setId(null);
                other.setStrategyId(99L);
                h.bean(PositionMapper.class).insert(other);
            }
            default -> {
                fake.setLeg("ETHUSDT", "LONG", new BigDecimal("0.5"));
                advance(31_000);
            }
        }
        tick();
        tick();
        tick();
        switch (change) {
            case "DISABLED" -> assertEquals(first, tp().clientOrderId);
            case "TP_CHANGED", "ADDED", "REDUCED" -> {
                assertFalse(fake.byClientId(first).working());
                assertNotEquals(first, tp().clientOrderId);
                if (change.equals("TP_CHANGED")) assertQty("3090", tp().price);
                else assertQty(fake.longQty().toPlainString(), tp().quantity);
            }
            default -> {
                assertFalse(fake.byClientId(first).working(), change);
                assertTrue(fake.workingResting().isEmpty(), change);
            }
        }
        assertTrue(tpOrders().isEmpty());
    }

    /** #11 关掉再打开开关：旧持仓不再挂；新持仓（反手）挂，价格向下对齐 */
    @Test
    void case11_reEnableOnlyAppliesToNewPositions() {
        openWithTp();
        switchOff();
        tick();
        h.jdbc.update("UPDATE stg_strategy_tp SET enabled = 1, enabled_at_ms = ?", System.currentTimeMillis() + 5);
        tick();
        assertTrue(fake.workingResting().isEmpty());
        h.jdbc.update("UPDATE stg_strategy_tp SET enabled_at_ms = 0");
        h.jdbc.update("UPDATE stg_strategy SET trading_paused_until = NULL");
        sell();
        tick();
        FakeBinance.FakeOrder order = tp();
        assertEquals("BUY", order.side);
        assertEquals("SHORT", order.positionSide);
        assertQty("2940", order.price);
    }

    /** #11 单向持仓模式也能挂、能撤、能记 */
    @Test
    void case11_oneWayMode() {
        fake.hedge = false;
        Position position = openWithTp();
        assertEquals("BOTH", tp().positionSide);
        fake.fill(tp().clientOrderId, 1.0);
        tick();
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
    }

    /** #11 手动同步、查单任务对增量订单记录没有新的错误路径 */
    @Test
    void case11_existingJobsIgnoreIncrementOrders() {
        openWithTp();
        fake.fill(tp().clientOrderId, 0.4);
        tick();
        Order increment = tpOrders().get(0);
        BigDecimal pnl = fastPosition().getRealizedPnl();
        int calls = fake.calls.size();
        h.ageOrders();
        h.bean(FuturesOrderFillTask.class).pollSubmittedFuturesOrders();
        assertEquals(calls, fake.calls.size());
        assertThrows(IllegalArgumentException.class,
                () -> h.bean(FuturesOrderFillTask.class).syncOrderById(increment.getId()));
        assertEquals(0, pnl.compareTo(fastPosition().getRealizedPnl()));
    }

    // ─── #12 手续费 ──────────────────────────────────────

    /** #12 分两次成交，手续费按累计差额记，不重复 */
    @Test
    void case12_feeDeltaNotDuplicated() {
        Position position = openWithTp();
        BigDecimal before = position.getRealizedPnl();
        String clientId = tp().clientOrderId;
        fake.fill(clientId, 0.4);
        tick();
        tick();
        fake.fill(clientId, 1.0);
        tick();
        tick();
        h.restart();
        tick();
        BigDecimal fee = new BigDecimal("3060").multiply(position.getQuantity()).multiply(fake.makerFeeRate);
        BigDecimal booked = tpOrders().stream().map(Order::getFee).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(0, fee.compareTo(booked), fee + " / " + booked);
        assertEquals(0, before.add(new BigDecimal("60").multiply(position.getQuantity())).subtract(fee)
                .compareTo(position(position.getId()).getRealizedPnl()));
    }

    /** #12 取不到成交明细：10 分钟后按 maker 费率估算 */
    @Test
    void case12_estimatedFee() {
        Position position = openWithTp();
        fake.userTradesFail = true;
        fake.fill(tp().clientOrderId, 1.0);
        tick();
        assertEquals(0, tpOrders().get(0).getFee().signum());
        advance(31_000);
        ageTpRows(11);
        tick();
        BigDecimal fee = new BigDecimal("3060").multiply(position.getQuantity()).multiply(new BigDecimal("0.0002"));
        assertEquals(0, fee.compareTo(tpOrders().get(0).getFee()));
        assertFalse(tpRows().get(0).getFeePending());
    }
}
