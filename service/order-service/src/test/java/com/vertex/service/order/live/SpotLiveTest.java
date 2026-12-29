package com.vertex.service.order.live;

import com.vertex.api.trading.IPositionService;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.notify.CompositeTradeNotifier;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.service.impl.OrderServiceImpl;
import com.vertex.service.order.service.impl.TradeExecutionService;
import com.vertex.service.order.support.FakeBinance.Call;
import com.vertex.service.order.support.FakeBinance.Kind;
import com.vertex.service.order.task.FuturesOrderFillTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.ReflectionUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/** 现货实盘：买入 0.5 ETH、价格 3000、止损 8%、步长 0.001、费率 0.1% */
class SpotLiveTest extends SignalTestBase {

    /** 限频用的时钟（毫秒），测试里手动拨动 */
    private final AtomicLong now = new AtomicLong(1_000_000);

    private void useTestClock() {
        if (ReflectionUtils.findField(TradeExecutionService.class, "clock") != null) {
            ReflectionTestUtils.setField(trades(), "clock", (LongSupplier) now::get);
        }
    }

    private void advance(long millis) {
        now.addAndGet(millis);
    }

    @BeforeEach
    void spotAccount() {
        useTestClock();
        h.jdbc.update("UPDATE trd_exchange_account SET market_type = 'SPOT'");
        change(s -> {
            s.setPositionSizing(PositionSizing.FIXED);
            s.setTradeQuantity(qty("0.5"));
        });
    }

    private void change(Consumer<Strategy> c) {
        Strategy s = reload(fast);
        c.accept(s);
        h.bean(StrategyRefMapper.class).updateById(s);
    }

    private List<Call> spotPosts() {
        return fake.calls.stream().filter(c -> c.method().equals("POST") && c.path().equals("/api/v3/order")).toList();
    }

    private Position latestPosition() {
        List<Position> all = h.bean(PositionMapper.class).selectList(null);
        return all.isEmpty() ? null : all.get(all.size() - 1);
    }

    private void stopOut() {
        Position p = fastPosition();
        if (p != null) trades().executeStopLossClose(p);
    }

    private void recover() {
        h.ageOrders();
        poll();
    }

    private long count(String stage) {
        return h.notifications.stream().filter(n -> n.startsWith(stage + ":")).count();
    }

    private long stageAlerts(String stage) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (count(stage) == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10);
        Thread.sleep(300);
        return count(stage);
    }

    private static void assertNum(String expected, BigDecimal actual) {
        assertNotNull(actual, "expected " + expected);
        assertEquals(0, qty(expected).compareTo(actual), "expected " + expected + " got " + actual);
    }

    private void assertHolding(String quantity) {
        Position p = fastPosition();
        assertNotNull(p, "应有持仓: " + orders().stream().map(o -> o.getStatus() + " " + o.getErrorMsg()).toList());
        assertNum(quantity, p.getQuantity());
        assertNum("2760", p.getStopLoss());
    }

    // ─── 买入 ───────────────────────────────────────────────

    @Test
    void marketBuyIsBookedWithStopAndOwnOrderId() {
        buy();
        Order order = lastOrder();
        assertEquals(OrderStatus.FILLED, order.getStatus());
        assertEquals("vxs" + order.getId(), order.getClientOrderId());
        assertEquals(order.getClientOrderId(), spotPosts().get(0).params().get("newClientOrderId"));
        assertEquals(MarketType.SPOT, order.getMarketType());
        assertFalse(order.getFeePending());
        assertHolding("0.499");
    }

    @Test
    void slippageLimitBuyIsImmediateOrCancel() {
        h.enableSlippage();
        buy();
        assertEquals("LIMIT", fake.spot.last().type);
        assertEquals("IOC", fake.spot.last().timeInForce);
        assertHolding("0.499");
    }

    @Test
    void partialBuyIsBookedForTheFilledAmount() {
        h.enableSlippage();
        fake.spot.next(Kind.EXPIRE_PARTIAL, 0.4);
        buy();
        assertEquals(OrderStatus.FILLED, lastOrder().getStatus());
        assertHolding("0.199");
    }

    @Test
    void zeroFillBuyIsCancelledWithoutPosition() {
        h.enableSlippage();
        fake.spot.next(Kind.EXPIRE_PARTIAL, 0);
        buy();
        assertEquals(OrderStatus.CANCELLED, lastOrder().getStatus());
        assertNull(latestPosition());
    }

    @Test
    void exchangeRejectionIsRejected() {
        fake.spot.next(Kind.REJECT);
        buy();
        assertEquals(OrderStatus.REJECTED, lastOrder().getStatus());
        assertNull(latestPosition());
    }

    @Test
    void timeoutAfterFillIsBookedAtOnce() {
        fake.spot.next(Kind.TIMEOUT_FILLED);
        buy();
        assertEquals(OrderStatus.FILLED, lastOrder().getStatus());
        assertHolding("0.499");
    }

    @Test
    void serverErrorIsNotTreatedAsRejection() {
        fake.spot.serverError = true;
        buy();
        assertHolding("0.499");
    }

    @Test
    void lostOrderStaysSubmittedThenRejectedAfterTenSeconds() throws Exception {
        fake.spot.next(Kind.TIMEOUT_LOST);
        buy();
        assertEquals(OrderStatus.SUBMITTED, lastOrder().getStatus());
        buy();
        poll();
        assertEquals(1, spotPosts().size(), "结果未知时不再开新仓");
        assertEquals(OrderStatus.SUBMITTED, lastOrder().getStatus());
        assertEquals(1, stageAlerts("OPEN_UNCONFIRMED"));
        recover();
        assertEquals(OrderStatus.REJECTED, lastOrder().getStatus());
        assertEquals(1, spotPosts().size());
    }

    @Test
    void lookupFailureRecoversAndBooksOnce() {
        fake.spot.next(Kind.TIMEOUT_FILLED);
        fake.spot.lookupFails = true;
        buy();
        assertEquals(OrderStatus.SUBMITTED, lastOrder().getStatus());
        recover();
        assertNull(fastPosition());
        fake.spot.lookupFails = false;
        recover();
        recover();
        assertHolding("0.499");
        assertEquals(1, spotPosts().size());
    }

    @Test
    void missingTradesStillBooksAStoppablePosition() {
        fake.spot.next(Kind.TIMEOUT_FILLED);
        fake.spot.tradesFail = true;
        buy();
        assertHolding("0.499");
        assertTrue(lastOrder().getFeePending());
        fake.spot.tradesFail = false;
        recover();
        assertFalse(lastOrder().getFeePending());
        assertNum("0", fastPosition().getRealizedPnl());
        stopOut();
        assertEquals("CLOSED", latestPosition().getStatus().name());
    }

    @Test
    void localFailureAfterFillStaysSubmittedAndAlertsOnce() throws Exception {
        h.jdbc.execute("ALTER TABLE trd_position ADD CONSTRAINT no_position CHECK (quantity < 0)");
        buy();
        assertEquals(OrderStatus.SUBMITTED, lastOrder().getStatus());
        recover();
        recover();
        assertEquals(1, stageAlerts("BOOKING_FAILED"));
        h.jdbc.execute("ALTER TABLE trd_position DROP CONSTRAINT no_position");
        recover();
        assertHolding("0.499");
        assertEquals(1, spotPosts().size());
    }

    /** 每一次写库前后崩溃，重启后：交易所有币就一定有且只有一笔带止损的持仓 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void crashAtEveryWriteStillBooksExactlyOnce(boolean after) {
        h.crash.arm(-1, after);
        buy();
        int writes = h.crash.statements.size();
        assertTrue(writes >= 4, h.crash.statements.toString());
        for (int i = 0; i < writes; i++) {
            stopHarness();
            startHarness();
            fast = insertFast(FAST);
            spotAccount();
            h.crash.arm(i, after);
            try {
                buy();
            } catch (Throwable ignored) {
                // 模拟进程中断
            }
            String at = (after ? "after " : "before ") + i + " " + h.crash.statements;
            h.crash.arm(-1, after);
            h.restart();
            useTestClock();
            recover();
            recover();
            long positions = h.bean(PositionMapper.class).selectList(null).size();
            if (fake.spot.balance.signum() == 0) {
                assertEquals(0, positions, at);
            } else {
                assertEquals(1, positions, at);
                assertHolding("0.499");
            }
            assertTrue(orders().stream().noneMatch(o -> o.getStatus() == OrderStatus.SUBMITTED
                    || Boolean.TRUE.equals(o.getFeePending())), at);
        }
    }

    @Test
    void pollAndManualSyncAtTheSameTimeBookOnce() throws Exception {
        fake.spot.next(Kind.TIMEOUT_FILLED);
        fake.spot.lookupFails = true;
        buy();
        fake.spot.lookupFails = false;
        h.ageOrders();
        Long id = lastOrder().getId();
        FuturesOrderFillTask task = h.bean(FuturesOrderFillTask.class);
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (Runnable r : List.<Runnable>of(task::pollSubmittedFuturesOrders, () -> task.syncOrderById(id))) {
            Thread t = new Thread(() -> {
                try {
                    go.await();
                    r.run();
                } catch (Exception ignored) {
                    // 另一线程先完成时手动同步会提示状态已变
                }
            });
            t.start();
            threads.add(t);
        }
        go.countDown();
        for (Thread t : threads) t.join(20_000);
        assertEquals(1, h.bean(PositionMapper.class).selectList(null).size());
        assertHolding("0.499");
    }

    // ─── 卖出 ───────────────────────────────────────────────

    @Test
    void sellSignalIsMarketEvenWhenThePriceDrifted() {
        h.enableSlippage();
        buy();
        com.vertex.model.entity.strategy.Signal signal = new com.vertex.model.entity.strategy.Signal();
        signal.setSignalType(SignalType.SELL);
        signal.setPrice(qty("4000"));
        trades().executeSignal(reload(fast), signal);
        assertEquals("MARKET", fake.spot.last().type);
        assertNull(fastPosition());
    }

    @ParameterizedTest
    @ValueSource(strings = {"TIMEOUT_FILLED", "TIMEOUT_LOST"})
    void unconfirmedStopSellIsNotRepeated(Kind kind) throws Exception {
        buy();
        fake.spot.next(kind);
        fake.spot.lookupFails = true;
        stopOut();
        stopOut();
        sell();
        assertEquals(2, spotPosts().size(), "一买一卖");
        assertEquals(1, stageAlerts("CLOSE_UNCONFIRMED"));
        fake.spot.lookupFails = false;
        recover();
        if (kind == Kind.TIMEOUT_LOST) {
            assertHolding("0.499");
            advance(10_000);
            stopOut();
        }
        assertNull(fastPosition());
        assertEquals(kind == Kind.TIMEOUT_LOST ? 3 : 2, spotPosts().size());
    }

    @Test
    void partialSellReducesAndKeepsTheStop() {
        buy();
        fake.spot.next(Kind.EXPIRE_PARTIAL, 0.5);
        stopOut();
        assertHolding("0.25");
        assertEquals(OrderStatus.FILLED, lastOrder().getStatus());
        // 有成交就不限频：剩余部分马上继续止损
        stopOut();
        assertNull(fastPosition());
        assertNum("0", fake.spot.balance.setScale(2, java.math.RoundingMode.DOWN));
    }

    // ─── 手续费 ─────────────────────────────────────────────

    /** 价格不变，盈亏只剩手续费：标的币手续费已从数量扣减，只计卖出的 1.497 */
    @ParameterizedTest
    @CsvSource({"BASE,0.499,-1.497", "USDT,0.5,-3", "BNB,0.5,-3"})
    void feesAreCountedOnceInQuote(String asset, String quantity, String pnl) {
        fake.spot.feeAsset = asset;
        buy();
        assertHolding(quantity);
        stopOut();
        recover();
        assertNum(pnl, latestPosition().getRealizedPnl());
    }

    @Test
    void missingBnbPriceDoesNotDelayTheStop() {
        fake.spot.feeAsset = "BNB";
        fake.spot.tickerFails = true;
        buy();
        assertHolding("0.5");
        assertTrue(lastOrder().getFeePending());
        fake.spot.tickerFails = false;
        recover();
        recover();
        assertNum("-1.5", fastPosition().getRealizedPnl());
        assertFalse(lastOrder().getFeePending());
    }

    // ─── 未确认期间与手动确认 ───────────────────────────────

    @Test
    void unconfirmedSpotOrderCannotBeCancelledLocally() {
        fake.spot.next(Kind.TIMEOUT_LOST);
        buy();
        Long id = lastOrder().getId();
        assertThrows(BizException.class, () -> h.bean(OrderServiceImpl.class).cancel(id));
        assertEquals(OrderStatus.SUBMITTED, h.bean(OrderMapper.class).selectById(id).getStatus());
    }

    @Test
    void manualConfirmBuysAndSellsThroughTheSamePath() {
        change(s -> s.setTradeMode(TradeMode.MANUAL));
        buy();
        buy();
        List<Order> pending = orders();
        fake.spot.next(Kind.TIMEOUT_LOST);
        trades().confirmOrder(pending.get(0).getId(), null);
        assertEquals("vxs" + pending.get(0).getId(), orders().get(0).getClientOrderId());
        assertThrows(BizException.class, () -> trades().confirmOrder(pending.get(1).getId(), null));
        recover();
        trades().confirmOrder(pending.get(1).getId(), null);
        assertHolding("0.499");
        sell();
        sell();
        List<Order> sells = orders().stream().filter(o -> o.getSide() == OrderSide.SELL).toList();
        fake.spot.next(Kind.TIMEOUT_LOST);
        trades().confirmOrder(sells.get(0).getId(), null);
        int posts = spotPosts().size();
        assertThrows(BizException.class, () -> trades().confirmOrder(sells.get(1).getId(), null));
        assertEquals(posts, spotPosts().size());
    }

    // ─── 卖单确定失败：提醒一次、自动卖单限频 ───────────────

    private long sellPosts() {
        return spotPosts().stream().filter(c -> "SELL".equals(c.params().get("side"))).count();
    }

    private long sellFailures() throws InterruptedException {
        return stageAlerts("SPOT_SELL_FAILED");
    }

    private void scan(int times) {
        for (int i = 0; i < times; i++) stopOut();
    }

    /** 币已在 App 里手动卖掉：之后的卖单都返回 -2010 */
    private void sellElsewhere() {
        fake.spot.balance = BigDecimal.ZERO;
    }

    private void restoreBalance() {
        fake.spot.balance = qty("1");
    }

    private Object throttleState(String field) {
        return ReflectionTestUtils.getField((Object) trades(), field);
    }

    private void closeFromPage() {
        h.bean(IPositionService.class).close(fastPosition().getId());
    }

    @Test
    void rejectedStopSellIsThrottledAndAlertedOnce() throws Exception {
        buy();
        sellElsewhere();
        scan(5);
        assertEquals(1, sellPosts());
        advance(9_999);
        scan(5);
        assertEquals(1, sellPosts());
        advance(1);
        scan(5);
        assertEquals(2, sellPosts(), "到期后继续尝试");
        advance(10_000);
        scan(1);
        assertEquals(3, sellPosts());
        assertEquals(1, sellFailures());
        String alert = h.notifications.stream().filter(n -> n.startsWith("SPOT_SELL_FAILED")).findFirst().orElseThrow();
        assertTrue(alert.contains("-2010") && alert.contains("未平仓") && alert.contains("币安"), alert);
        assertHolding("0.499");
    }

    @Test
    void retrySucceedsAfterTheCauseIsFixedAndStateIsCleared() throws Exception {
        buy();
        sellElsewhere();
        scan(3);
        restoreBalance();
        advance(10_000);
        stopOut();
        assertNull(fastPosition());
        assertEquals(1, sellFailures());
        assertTrue(((Map<?, ?>) throttleState("lastAutoSellAt")).isEmpty());
        assertTrue(((Set<?>) throttleState("spotSellAlerted")).isEmpty());
    }

    @Test
    void aFillClearsTheAlertSoTheNextFailureAlertsAgain() throws Exception {
        buy();
        sellElsewhere();
        stopOut();
        assertEquals(1, sellFailures());
        restoreBalance();
        fake.spot.next(Kind.EXPIRE_PARTIAL, 0.5);
        advance(10_000);
        stopOut();
        assertHolding("0.25");
        sellElsewhere();
        stopOut();
        Thread.sleep(300);
        assertEquals(2, sellFailures());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ZERO_FILL", "NOT_SENT", "NOT_FOUND"})
    void otherDefiniteFailuresAreThrottledAndAlertedToo(String kind) throws Exception {
        buy();
        switch (kind) {
            case "ZERO_FILL" -> fake.spot.next(Kind.EXPIRE_PARTIAL, 0);
            // 持仓数量低于最小步长：请求不会发出
            case "NOT_SENT" -> h.jdbc.update("UPDATE trd_position SET quantity = 0.0001");
            default -> fake.spot.next(Kind.TIMEOUT_LOST);
        }
        long orders = orders().size();
        scan(5);
        if (kind.equals("NOT_FOUND")) {
            recover();
            scan(5);
        }
        assertEquals(orders + 1, orders().size());
        assertEquals(1, sellFailures());
        assertNotNull(fastPosition());
    }

    @Test
    void signalAndStagedSellsAreThrottledToo() {
        buy();
        sellElsewhere();
        stopOut();
        sell();
        trades().executePartialClose(fastPosition(), qty("0.2"), 1);
        assertEquals(1, sellPosts());
        advance(10_000);
        sell();
        assertEquals(2, sellPosts());
        advance(10_000);
        trades().executePartialClose(fastPosition(), qty("0.2"), 1);
        assertEquals(3, sellPosts());
    }

    @Test
    void stopRightAfterAStagedTakeProfitIsNotDelayed() {
        buy();
        trades().executePartialClose(fastPosition(), qty("0.2"), 1);
        assertHolding("0.299");
        stopOut();
        assertEquals(2, sellPosts());
        assertNull(fastPosition());
    }

    @Test
    void closingFromThePageIsNeverThrottledAndShowsTheReason() {
        buy();
        sellElsewhere();
        stopOut();
        for (int i = 0; i < 2; i++) {
            BizException e = assertThrows(BizException.class, this::closeFromPage);
            assertTrue(e.getMessage().contains("-2010"), e.getMessage());
        }
        assertEquals(3, sellPosts());
        assertEquals(OrderStatus.REJECTED, lastOrder().getStatus());
        restoreBalance();
        closeFromPage();
        assertNull(fastPosition());
    }

    @Test
    void manualConfirmIsNeverThrottledAndShowsTheReason() {
        buy();
        sellElsewhere();
        stopOut();
        change(s -> s.setTradeMode(TradeMode.MANUAL));
        sell();
        Long pending = lastOrder().getId();
        BizException e = assertThrows(BizException.class, () -> trades().confirmOrder(pending, null));
        assertTrue(e.getMessage().contains("-2010"), e.getMessage());
        assertEquals(2, sellPosts());
    }

    @Test
    void positionsAreThrottledIndependently() throws Exception {
        buy();
        Strategy other = insertFast(9L);
        other.setPositionSizing(PositionSizing.FIXED);
        other.setTradeQuantity(qty("0.3"));
        h.bean(StrategyRefMapper.class).updateById(other);
        signal(other, SignalType.BUY);
        sellElsewhere();
        stopOut();
        trades().executeStopLossClose(open(9L));
        assertEquals(2, sellPosts());
        stopOut();
        trades().executeStopLossClose(open(9L));
        assertEquals(2, sellPosts());
        assertEquals(2, sellFailures());
    }

    @Test
    void aFailingAlertDoesNotBreakBookingOrTheLock() {
        buy();
        CompositeTradeNotifier broken = mock(CompositeTradeNotifier.class);
        doThrow(new IllegalStateException("notify down")).when(broken).notifyCloseFailureAsync(any(), any(), any());
        ReflectionTestUtils.setField(trades(), "compositeTradeNotifier", broken);
        sellElsewhere();
        stopOut();
        assertEquals(OrderStatus.REJECTED, lastOrder().getStatus());
        restoreBalance();
        advance(10_000);
        stopOut();
        assertNull(fastPosition());
    }
}
