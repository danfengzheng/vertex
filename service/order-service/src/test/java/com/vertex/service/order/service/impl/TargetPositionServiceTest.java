package com.vertex.service.order.service.impl;

import com.vertex.api.trading.TargetBarLevel;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.strategy.TargetRebalance;
import com.vertex.model.entity.strategy.TargetState;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.support.InMemoryDb;
import com.vertex.service.order.task.StopLossChecker;
import com.vertex.service.order.config.TradingProperties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.vertex.service.order.service.impl.TargetTestFixture.BAR;
import static com.vertex.service.order.service.impl.TargetTestFixture.H4;
import static com.vertex.service.order.service.impl.TargetTestFixture.STRATEGY_ID;
import static com.vertex.service.order.service.impl.TargetTestFixture.ACCOUNT_ID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/** TARGET（4h 通道档位）模拟盘调仓：内存替身 + 真实的 TargetPositionService / PositionManagementService */
class TargetPositionServiceTest {

    private static final BigDecimal TWO = BigDecimal.valueOf(2);

    @BeforeAll
    static void initTables() {
        TargetTestFixture.initTables();
    }

    private final TargetTestFixture f = new TargetTestFixture();

    private static TargetBarLevel bar(int offset, int level) {
        return new TargetBarLevel(BAR + offset * H4, level);
    }

    // ─── 加仓、减仓、全平、不变 ───────────────────────────────────

    @Test
    void firstTargetOpensPositionBooksFeeAndSetsStop() {
        f.process(bar(0, 3));

        // 10000 × 0.26 × 2 × 0.98 × (1 − 0.0005) × 3 / 4 / 3000
        BigDecimal quantity = new BigDecimal("1.273363");
        assertEquals(1, f.positions().size());
        Position position = f.positions().get(0);
        assertEquals(PositionSide.LONG, position.getSide());
        assertEquals(PositionStatus.OPEN, position.getStatus());
        assertEquals(MarketType.USDM, position.getMarketType());
        assertEquals(ExecutionMode.PAPER, position.getTradeMode());
        assertEquals(2, position.getLeverage());
        assertEquals(MarginType.ISOLATED, position.getMarginType());
        assertDecimal(quantity, position.getQuantity());
        assertDecimal("3000", position.getEntryPrice());
        // 开仓手续费 = 1.273363 × 3000 × 0.0005，记入已实现盈亏
        assertDecimal("-1.9100445", position.getRealizedPnl());
        // 止损 = 均价 × (1 − 8%)；不设止盈
        assertDecimal("2760", position.getStopLoss());
        assertNull(position.getTakeProfit());
        // 现有开仓路径把 takeProfitStage 初始化为 0（与回测的“没有止盈阶段”一致）
        assertEquals(0, position.getTakeProfitStage());

        assertEquals(1, f.orders().size());
        Order order = f.orders().get(0);
        assertEquals(OrderSide.BUY, order.getSide());
        assertEquals(OrderType.MARKET, order.getOrderType());
        assertFalse(order.isReduceOnly());
        assertEquals(OrderStatus.SIMULATED, order.getStatus());
        assertEquals(ExecutionMode.PAPER, order.getTradeMode());
        assertEquals(MarketType.USDM, order.getMarketType());
        assertEquals(STRATEGY_ID, order.getStrategyId());
        assertDecimal(quantity, order.getQuantity());
        assertDecimal("3000", order.getFilledPrice());
        assertDecimal("1.9100445", order.getFee());

        TargetState state = f.state();
        assertNotNull(state);
        assertEquals(3, state.getExecutedLevel());
        assertEquals(Boolean.FALSE, state.getStopLocked());
        assertEquals(BAR, state.getLastBarTime());
        assertEquals(1, f.db.rows(TargetState.class).size());

        assertEquals(1, f.rebalances().size());
        TargetRebalance record = f.rebalances().get(0);
        assertEquals(BAR, record.getBarTime());
        assertEquals("REBALANCE", record.getReason());
        assertEquals(0, record.getFromLevel());
        assertEquals(3, record.getTargetLevel());
        assertEquals(3, record.getToLevel());
        assertDecimal(quantity, record.getQuantity());
        assertDecimal("3000", record.getPrice());
        assertDecimal("10000", record.getEquity());
        assertEquals(order.getId(), record.getOrderId());
        assertEquals("SUCCESS", record.getStatus());
        verify(f.notifier).notifyOrderFilled(order);
    }

    @Test
    void stopIsNotSetWhenStopLossRatioIsZeroOrNull() {
        f.strategy.setStopLossPct(BigDecimal.ZERO);
        f.process(bar(0, 1));
        assertNull(f.positions().get(0).getStopLoss());

        f.strategy.setStopLossPct(null);
        f.process(bar(1, 2));
        assertNull(f.positions().get(0).getStopLoss());
    }

    @Test
    void increaseAveragesPriceMovesStopAndBooksAddFee() {
        f.price.set(new BigDecimal("2000"));
        f.process(bar(0, 2));
        Position position = f.positions().get(0);
        BigDecimal firstQuantity = new BigDecimal("1.273363");
        assertDecimal("1840", position.getStopLoss());

        f.price.set(new BigDecimal("2100"));
        f.process(bar(1, 3));

        // 总权益 = 初始资金 − 开仓手续费 + (2100 − 2000) × 持仓
        BigDecimal equity = new BigDecimal("10000").subtract(new BigDecimal("1.273363"))
                .add(new BigDecimal("127.3363"));
        assertDecimal("10126.062937", equity);
        BigDecimal targetQuantity = TargetTestFixture.qty(equity, 3, new BigDecimal("2100"));
        BigDecimal added = TargetTestFixture.orderQuantity(targetQuantity.subtract(firstQuantity));

        assertDecimal(firstQuantity.add(added), position.getQuantity());
        BigDecimal average = firstQuantity.multiply(new BigDecimal("2000")).add(added.multiply(new BigDecimal("2100")))
                .divide(position.getQuantity(), 10, RoundingMode.HALF_UP);
        assertDecimal(average, position.getEntryPrice());
        // 加仓后止损 = 新均价 × (1 − 8%)
        assertDecimal(average.multiply(new BigDecimal("0.92")).setScale(8, RoundingMode.HALF_UP),
                position.getStopLoss());
        // 已实现盈亏 = −开仓手续费 − 加仓手续费
        BigDecimal addFee = TargetTestFixture.fee(added, new BigDecimal("2100"));
        assertDecimal(new BigDecimal("-1.273363").subtract(addFee), position.getRealizedPnl());

        assertEquals(2, f.orders().size());
        Order order = f.orders().get(1);
        assertEquals(OrderSide.BUY, order.getSide());
        assertFalse(order.isReduceOnly());
        assertDecimal(added, order.getQuantity());
        assertDecimal(addFee, order.getFee());
        assertDecimal(equity, f.rebalances().get(1).getEquity());
        assertEquals(3, f.state().getExecutedLevel());
    }

    @Test
    void reduceIsAPartialCloseThatKeepsStopAndStage() {
        f.process(bar(0, 4));
        Position position = f.positions().get(0);
        BigDecimal fullQuantity = TargetTestFixture.orderQuantity(qty(new BigDecimal("10000"), 4, new BigDecimal("3000")));
        assertDecimal(fullQuantity, position.getQuantity());
        assertDecimal("-" + TargetTestFixture.fee(fullQuantity, new BigDecimal("3000")).toPlainString(),
                position.getRealizedPnl());
        BigDecimal stopBefore = position.getStopLoss();
        BigDecimal realizedBefore = position.getRealizedPnl();

        f.process(bar(1, 2));

        // 价格没变，未实现盈亏为 0：权益 = 10000 − 开仓手续费
        BigDecimal equity = new BigDecimal("10000").add(realizedBefore);
        BigDecimal sold = TargetTestFixture.orderQuantity(
                fullQuantity.subtract(TargetTestFixture.qty(equity, 2, new BigDecimal("3000"))));
        Order order = f.orders().get(1);
        assertEquals(OrderSide.SELL, order.getSide());
        assertTrue(order.isReduceOnly());
        assertDecimal(sold, order.getQuantity());
        assertEquals(PositionStatus.OPEN, position.getStatus());
        assertDecimal(fullQuantity.subtract(sold), position.getQuantity());
        assertDecimal("3000", position.getEntryPrice());
        // 减仓后止损不变，不改动 takeProfitStage，也不触发保本
        assertDecimal(stopBefore, position.getStopLoss());
        assertEquals(0, position.getTakeProfitStage());
        assertNull(position.getStopLossStage());
        assertDecimal(realizedBefore.subtract(TargetTestFixture.fee(sold, new BigDecimal("3000"))),
                position.getRealizedPnl());
        assertEquals(2, f.state().getExecutedLevel());
    }

    @Test
    void targetZeroClosesTheWholePosition() {
        f.process(bar(0, 2));
        Position position = f.positions().get(0);
        BigDecimal held = position.getQuantity();

        f.process(bar(1, 0));

        assertEquals(PositionStatus.CLOSED, position.getStatus());
        assertDecimal(BigDecimal.ZERO, position.getQuantity());
        assertDecimal("3000", position.getClosePrice());
        assertEquals(BigDecimal.ZERO.compareTo(position.getUnrealizedPnl()), 0);
        // 毛利 0 − 开仓手续费 − 平仓手续费
        BigDecimal fees = TargetTestFixture.fee(held, new BigDecimal("3000"));
        assertDecimal(fees.negate().multiply(TWO), position.getRealizedPnl());
        Order order = f.orders().get(1);
        assertEquals(OrderSide.SELL, order.getSide());
        assertTrue(order.isReduceOnly());
        assertDecimal(held, order.getQuantity());
        assertEquals(0, f.state().getExecutedLevel());
        assertEquals(Boolean.FALSE, f.state().getStopLocked());
        // 全平后已平仓持仓的已实现盈亏进入权益
        f.process(bar(2, 1));
        assertDecimal(new BigDecimal("10000").add(position.getRealizedPnl()), f.rebalances().get(2).getEquity());
    }

    @Test
    void unchangedLevelOnlyAdvancesLastBarTime() {
        f.process(bar(0, 2));
        f.process(bar(1, 2));

        assertEquals(1, f.orders().size());
        assertEquals(1, f.rebalances().size());
        assertEquals(1, f.db.rows(TargetState.class).size());
        assertEquals(BAR + H4, f.state().getLastBarTime());
        assertEquals(2, f.state().getExecutedLevel());
    }

    @Test
    void equityAddsClosedRealizedOpenFeesAndUnrealized() {
        Position closed = new Position();
        closed.setStrategyId(STRATEGY_ID);
        closed.setAccountId(ACCOUNT_ID);
        closed.setStatus(PositionStatus.CLOSED);
        closed.setRealizedPnl(new BigDecimal("500"));
        f.positions.insert(closed);

        f.process(bar(0, 2));
        // 第一次开仓：权益 = 10000 + 500（已平仓持仓的已实现盈亏）
        BigDecimal firstQuantity = TargetTestFixture.orderQuantity(qty(new BigDecimal("10500"), 2, new BigDecimal("3000")));
        BigDecimal openFee = TargetTestFixture.fee(firstQuantity, new BigDecimal("3000"));
        assertDecimal("10500", f.rebalances().get(0).getEquity());
        assertDecimal(firstQuantity, f.positions().get(1).getQuantity());

        f.price.set(new BigDecimal("3300"));
        f.process(bar(1, 4));
        // 第二次：10500 − 开仓手续费 + (3300 − 3000) × 持仓（未实现）
        assertDecimal(new BigDecimal("10500").subtract(openFee)
                .add(new BigDecimal("300").multiply(firstQuantity)), f.rebalances().get(1).getEquity());
    }

    // ─── 止损锁定、人工平仓、解锁、重新进场 ───────────────────────

    @Test
    void positionClosedByStopLossLocksUntilATargetOfZeroUnlocks() {
        f.process(bar(0, 2));
        // 止损线程把持仓平掉（这里只模拟结果：持仓已不存在）
        f.positions().get(0).setStatus(PositionStatus.CLOSED);

        f.process(bar(1, 3));
        TargetState state = f.state();
        assertEquals(0, state.getExecutedLevel());
        assertEquals(Boolean.TRUE, state.getStopLocked());
        assertEquals(1, f.orders().size(), "锁定期间不按新档数开仓");

        f.process(bar(2, 2));
        assertEquals(Boolean.TRUE, f.state().getStopLocked());
        assertEquals(1, f.orders().size());

        // 某根 K 线档数为 0：解锁，但解锁那次不开仓
        f.process(bar(3, 0));
        assertEquals(Boolean.FALSE, f.state().getStopLocked());
        assertEquals(0, f.state().getExecutedLevel());
        assertEquals(1, f.orders().size());

        // 解锁后出现新档数才重新进场
        f.process(bar(4, 2));
        assertEquals(2, f.orders().size());
        assertEquals(2, f.positions().size());
        assertEquals(2, f.state().getExecutedLevel());
        // 止损后已执行档数已经记为 0，重新进场是从 0 档开始
        assertEquals(0, f.rebalances().get(1).getFromLevel());
    }

    @Test
    void manualCloseIsDetectedTheSameWayAsStopLoss() {
        f.process(bar(0, 2));
        Position position = f.positions().get(0);

        f.trades.executeClose(position);   // 人工平仓走现有的平仓入口
        assertEquals(PositionStatus.CLOSED, position.getStatus());

        // 档数没变也不能当作仍然持有 2 档
        f.process(bar(1, 2));
        assertEquals(0, f.state().getExecutedLevel());
        assertEquals(Boolean.TRUE, f.state().getStopLocked());
        assertEquals(1, f.orders().size());
    }

    @Test
    void missedBarsAreProcessedInOrderAndRebalanceOnlyOnTheLatest() {
        f.process(bar(0, 3));
        f.positions().get(0).setStatus(PositionStatus.CLOSED);   // 停机期间被止损

        // 中间的 0 解锁；只按最后一根的 1 档调仓一次
        f.process(bar(1, 0), bar(2, 3), bar(3, 1));

        assertEquals(2, f.orders().size());
        assertEquals(OrderSide.BUY, f.orders().get(1).getSide());
        TargetState state = f.state();
        assertEquals(1, state.getExecutedLevel());
        assertEquals(Boolean.FALSE, state.getStopLocked());
        assertEquals(BAR + 3 * H4, state.getLastBarTime());
        assertEquals(BAR + 3 * H4, f.rebalances().get(1).getBarTime());
        assertEquals(1, f.rebalances().get(1).getTargetLevel());

        // 中间没有出现过 0：保持锁定，不调仓
        f.positions().get(1).setStatus(PositionStatus.CLOSED);
        f.process(bar(4, 2), bar(5, 4));
        assertEquals(Boolean.TRUE, f.state().getStopLocked());
        assertEquals(0, f.state().getExecutedLevel());
        assertEquals(2, f.orders().size());
        assertEquals(BAR + 5 * H4, f.state().getLastBarTime());
    }

    // ─── 重复、并发、重启 ─────────────────────────────────────────

    @Test
    void sameBarSubmittedAgainOrAfterRestartIsProcessedOnce() {
        f.process(bar(0, 3));
        f.restart();           // 进程重启：状态在表里，服务对象是新的
        f.process(bar(0, 3));
        f.process(bar(0, 3));

        assertEquals(1, f.orders().size());
        assertEquals(1, f.db.rows(TargetState.class).size());

        f.process(bar(1, 1));
        assertEquals(2, f.orders().size());
        assertEquals(OrderSide.SELL, f.orders().get(1).getSide());
    }

    @Test
    void concurrentDuplicateEventsRebalanceOnce() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                // 4h 收盘事件和每分钟补偿同时到达，都走真实的 TradeExecutionService 入口
                futures.add(pool.submit(() -> f.trades.executeTargetLevels(f.strategy, List.of(bar(0, 3)))));
            }
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, f.orders().size());
        assertEquals(1, f.rebalances().size());
        assertDecimal("1.273363", f.positions().get(0).getQuantity());
    }

    @Test
    void rebalanceSkippedWhileStopLossIsClosingAndViceVersa() throws Exception {
        f.process(bar(0, 2));
        Position position = f.positions().get(0);
        BigDecimal opened = position.getQuantity();

        // 止损线程正在平仓（另一个线程持有持仓锁）：调仓跳过，什么都不改，下次再试
        CountDownLatch closing = new CountDownLatch(1);
        CountDownLatch closedByStop = new CountDownLatch(1);
        Thread stopThread = new Thread(() -> {
            f.lock(position.getId()).lock();
            try {
                closing.countDown();
                await(closedByStop);
            } finally {
                f.lock(position.getId()).unlock();
            }
        });
        stopThread.start();
        assertTrue(closing.await(10, TimeUnit.SECONDS));
        f.trades.executeTargetLevels(f.strategy, List.of(bar(1, 3)));
        assertEquals(BAR, f.state().getLastBarTime());
        assertEquals(2, f.state().getExecutedLevel());
        assertEquals(1, f.orders().size());
        closedByStop.countDown();
        stopThread.join(10_000);

        // 调仓进行中：止损线程拿不到持仓锁，不会同时平仓
        CountDownLatch insideRebalance = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        f.db.beforeCall((type, method) -> {
            if (type == Order.class && method.equals("insert")) {
                insideRebalance.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
        });
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> rebalance = pool.submit(() -> f.trades.executeTargetLevels(f.strategy, List.of(bar(1, 3))));
            assertTrue(insideRebalance.await(10, TimeUnit.SECONDS));
            f.trades.executeStopLossClose(position);
            assertEquals(PositionStatus.OPEN, position.getStatus(), "调仓持有持仓锁期间不能平仓");
            assertDecimal(opened, position.getQuantity());
            release.countDown();
            rebalance.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            f.db.beforeCall(null);
        }
        assertEquals(3, f.state().getExecutedLevel());

        // 调仓结束后止损可以平仓，平掉的是加仓后的数量；TARGET 不写冷静期和止损暂停
        BigDecimal afterIncrease = position.getQuantity();
        f.trades.executeStopLossClose(position);
        assertEquals(PositionStatus.CLOSED, position.getStatus());
        assertDecimal(BigDecimal.ZERO, position.getQuantity());
        assertTrue(afterIncrease.compareTo(opened) > 0);
        verify(f.notifier, times(2)).notifyOrderFilled(any());
        verify(f.strategies, never()).update(any(), any());
        assertNull(f.strategy.getTradingPausedUntil());
    }

    // ─── 失败重试 ─────────────────────────────────────────────────

    @Test
    void missingPriceLeavesEverythingUnchangedAndRetryPlacesOneOrder() {
        f.price.set(null);
        f.process(bar(0, 3));
        assertTrue(f.orders().isEmpty());
        assertNull(f.state());
        assertTrue(f.rebalances().isEmpty());

        f.price.set(new BigDecimal("3000"));
        f.process(bar(0, 3));
        assertEquals(1, f.orders().size());
        assertEquals(3, f.state().getExecutedLevel());
    }

    @Test
    void tooSmallQuantityDoesNotAdvanceTheLevel() {
        f.strategy.setInitialCapital(new BigDecimal("0.001"));   // 权益太小，开仓数量过小
        f.process(bar(0, 1));
        assertTrue(f.orders().isEmpty());
        assertNull(f.state());

        f.strategy.setInitialCapital(new BigDecimal("10000"));
        f.process(bar(0, 1));
        assertEquals(1, f.orders().size());
        assertEquals(1, f.state().getExecutedLevel());
    }

    @Test
    void databaseFailureAtEachStepRollsBackAndRetryPlacesOneOrder() {
        List<String> steps = List.of(
                "Order:insert", "Order:updateById", "Position:insert", "Position:update",
                "TargetState:insert", "TargetRebalance:insert");
        for (String step : steps) {
            TargetTestFixture fx = new TargetTestFixture();
            fx.failOnce(step);
            fx.process(bar(0, 3));
            // 事务回滚：订单、持仓、状态、调仓记录都没有留下
            assertTrue(fx.orders().isEmpty(), step);
            assertTrue(fx.positions().isEmpty(), step);
            assertNull(fx.state(), step);
            assertTrue(fx.rebalances().isEmpty(), step);

            fx.process(bar(0, 3));
            assertCompleted(fx, step);
            assertEquals(BAR, fx.state().getLastBarTime(), step);
        }
    }

    @Test
    void withoutTransactionAFailedStepStillDoesNotDuplicateThePosition() {
        List<String> steps = List.of(
                "Order:insert", "Order:updateById", "Position:insert", "Position:update",
                "TargetState:insert", "TargetRebalance:insert");
        for (String step : steps) {
            TargetTestFixture fx = new TargetTestFixture();
            fx.transactional = false;
            fx.restart();
            fx.failOnce(step);
            fx.process(bar(0, 3));
            fx.process(bar(0, 3));

            // 即使没有事务（最坏情况），重试后持仓也只建了一次、数量正确，档位随后推进
            assertEquals(1, fx.positions().size(), step);
            assertTrue(fx.positions().get(0).getQuantity().subtract(new BigDecimal("1.273363")).abs()
                    .compareTo(new BigDecimal("0.000001")) < 0, step + " " + fx.positions().get(0).getQuantity());
            assertEquals(3, fx.state().getExecutedLevel(), step);
            long filled = fx.orders().stream().filter(o -> o.getStatus() == OrderStatus.SIMULATED).count();
            assertTrue(filled >= 1 && filled <= 2, step + " filled=" + filled);
        }
    }

    private static void assertCompleted(TargetTestFixture fx, String step) {
        assertEquals(1, fx.orders().size(), step);
        assertEquals(OrderStatus.SIMULATED, fx.orders().get(0).getStatus(), step);
        assertEquals(1, fx.rebalances().size(), step);
        assertDecimal("1.273363", fx.positions().get(0).getQuantity(), step);
        assertDecimal("2760", fx.positions().get(0).getStopLoss(), step);
        assertEquals(3, fx.state().getExecutedLevel(), step);
    }

    // ─── 平仓使用数据库里的最新持仓 ───────────────────────────────

    @Test
    void stopLossAfterReduceClosesWithTheLatestPosition() {
        f.process(bar(0, 2));
        // 止损线程在调仓前读到的持仓（副本，和内存表里的对象不是同一个）
        Position readBeforeRebalance = (Position) InMemoryDb.copyOf(f.positions().get(0));
        f.price.set(new BigDecimal("3300"));
        f.process(bar(1, 1));
        BigDecimal[] latest = afterRebalance(openedAtLevel2(), 1, new BigDecimal("3300"));
        assertClose(latest[2], f.positions().get(0).getRealizedPnl());

        f.price.set(new BigDecimal("2700"));
        f.trades.executeStopLossClose(readBeforeRebalance);

        // 按调仓后的数量平仓：已实现盈亏 = 减仓后的盈亏 + (2700 − 3000) × 剩余数量 − 平仓手续费
        BigDecimal expected = closed(latest, new BigDecimal("2700"));
        Position stored = f.positions().get(0);
        assertEquals(PositionStatus.CLOSED, stored.getStatus());
        assertDecimal(BigDecimal.ZERO, stored.getQuantity());
        assertClose(expected, stored.getRealizedPnl());
        // 调用方传入的对象同样是最新状态（executeStopLossClose 随后用它判断是否亏损）
        assertEquals(PositionStatus.CLOSED, readBeforeRebalance.getStatus());
        assertClose(expected, readBeforeRebalance.getRealizedPnl());
        assertTrue(expected.doubleValue() > 10 && expected.doubleValue() < 20,
                "复核给出的参考值 14.73，实际 " + expected);

        // 下一次调仓使用的总权益 = 初始资金 + 已平仓持仓的已实现盈亏
        f.price.set(new BigDecimal("3000"));
        f.process(bar(2, 0), bar(3, 1));
        assertClose(new BigDecimal("10000").add(expected), f.rebalances().get(2).getEquity());
    }

    @Test
    void stopLossAfterIncreaseClosesWithTheLatestPosition() {
        f.process(bar(0, 2));
        Position readBeforeRebalance = (Position) InMemoryDb.copyOf(f.positions().get(0));
        f.price.set(new BigDecimal("3300"));
        f.process(bar(1, 4));
        BigDecimal[] latest = afterRebalance(openedAtLevel2(), 4, new BigDecimal("3300"));
        assertClose(latest[0], f.positions().get(0).getQuantity());
        assertClose(latest[1], f.positions().get(0).getEntryPrice());

        f.price.set(new BigDecimal("2700"));
        f.trades.executeStopLossClose(readBeforeRebalance);

        BigDecimal expected = closed(latest, new BigDecimal("2700"));
        Position stored = f.positions().get(0);
        assertEquals(PositionStatus.CLOSED, stored.getStatus());
        assertClose(expected, stored.getRealizedPnl());
        assertClose(expected, readBeforeRebalance.getRealizedPnl());
        assertEquals(PositionStatus.CLOSED, readBeforeRebalance.getStatus());
        assertTrue(expected.doubleValue() < -690 && expected.doubleValue() > -710,
                "复核给出的参考值 -699.50，实际 " + expected);

        f.price.set(new BigDecimal("3000"));
        f.process(bar(2, 0), bar(3, 1));
        assertClose(new BigDecimal("10000").add(expected), f.rebalances().get(2).getEquity());
    }

    @Test
    void manualCloseUsesTheLatestPosition() {
        f.process(bar(0, 2));
        Position readBeforeRebalance = (Position) InMemoryDb.copyOf(f.positions().get(0));
        f.price.set(new BigDecimal("3300"));
        f.process(bar(1, 1));
        BigDecimal[] latest = afterRebalance(openedAtLevel2(), 1, new BigDecimal("3300"));

        // 人工平仓（PositionServiceImpl.close → executeClose）传入的也是调仓前读到的持仓
        f.price.set(new BigDecimal("3200"));
        f.trades.executeClose(readBeforeRebalance);

        BigDecimal expected = closed(latest, new BigDecimal("3200"));
        Position stored = f.positions().get(0);
        assertEquals(PositionStatus.CLOSED, stored.getStatus());
        assertClose(expected, stored.getRealizedPnl());
        assertClose(expected, readBeforeRebalance.getRealizedPnl());
        assertEquals(PositionStatus.CLOSED, readBeforeRebalance.getStatus());

        f.price.set(new BigDecimal("3000"));
        f.process(bar(2, 0), bar(3, 1));
        assertClose(new BigDecimal("10000").add(expected), f.rebalances().get(2).getEquity());
    }

    @Test
    void signalStrategyAndStrategylessPositionsAreClosedWithTheObjectPassedIn() {
        f.strategy.setStrategyType(StrategyType.SIGNAL);
        Position signalPosition = new Position();
        signalPosition.setStrategyId(STRATEGY_ID);
        signalPosition.setAccountId(ACCOUNT_ID);
        signalPosition.setExchange("binance");
        signalPosition.setSymbol("ETHUSDT");
        signalPosition.setSide(PositionSide.LONG);
        signalPosition.setQuantity(BigDecimal.valueOf(2));
        signalPosition.setEntryPrice(new BigDecimal("100"));
        signalPosition.setRealizedPnl(new BigDecimal("-1"));
        signalPosition.setStatus(PositionStatus.OPEN);
        signalPosition.setTradeMode(ExecutionMode.PAPER);
        signalPosition.setMarketType(MarketType.USDM);
        f.positions.insert(signalPosition);
        Position passed = (Position) InMemoryDb.copyOf(signalPosition);
        passed.setQuantity(BigDecimal.ONE);      // 传入的对象数量与数据库不同

        f.price.set(new BigDecimal("110"));
        f.trades.executeClose(passed);

        // SIGNAL 持仓不做刷新：仍然按传入对象的数量计算（与修改前一致）
        BigDecimal expected = new BigDecimal("-1")
                .add(new BigDecimal("110").subtract(new BigDecimal("100")).multiply(BigDecimal.ONE))
                .subtract(TargetTestFixture.fee(BigDecimal.ONE, new BigDecimal("110")));
        assertEquals(PositionStatus.CLOSED, signalPosition.getStatus());
        assertDecimal(expected, signalPosition.getRealizedPnl());

        // 没有关联策略的持仓同样不刷新
        Position free = (Position) InMemoryDb.copyOf(signalPosition);
        free.setId(null);
        free.setStrategyId(null);
        free.setStatus(PositionStatus.OPEN);
        free.setQuantity(BigDecimal.ONE);
        f.positions.insert(free);
        f.price.set(new BigDecimal("120"));
        f.trades.executeClose(free);
        assertEquals(PositionStatus.CLOSED, free.getStatus());
        assertTrue(free.getRealizedPnl().signum() > 0);
    }

    /** 3000 开 2 档后的 {数量, 均价, 已实现盈亏}，独立于被测代码按公式计算 */
    private static BigDecimal[] openedAtLevel2() {
        BigDecimal price = new BigDecimal("3000");
        BigDecimal quantity = TargetTestFixture.orderQuantity(qty(new BigDecimal("10000"), 2, price));
        return new BigDecimal[]{quantity, price, TargetTestFixture.fee(quantity, price).negate()};
    }

    /**
     * 从当前持仓调到 toLevel 档后的 {数量, 均价, 已实现盈亏}：权益 = 10000 + 已实现盈亏 + 未实现盈亏，
     * 数量公式与回测相同，订单数量向下保留 10 位，手续费按订单数量计算。
     */
    private static BigDecimal[] afterRebalance(BigDecimal[] current, int toLevel, BigDecimal price) {
        BigDecimal quantity = current[0];
        BigDecimal entryPrice = current[1];
        BigDecimal realized = current[2];
        BigDecimal equity = new BigDecimal("10000").add(realized)
                .add(price.subtract(entryPrice).multiply(quantity));
        BigDecimal delta = qty(equity, toLevel, price).subtract(quantity);
        if (delta.signum() > 0) {
            BigDecimal added = TargetTestFixture.orderQuantity(delta);
            BigDecimal total = quantity.add(added);
            BigDecimal average = quantity.multiply(entryPrice).add(added.multiply(price))
                    .divide(total, 10, RoundingMode.HALF_UP);
            return new BigDecimal[]{total, average, realized.subtract(TargetTestFixture.fee(added, price))};
        }
        BigDecimal sold = TargetTestFixture.orderQuantity(delta.abs());
        return new BigDecimal[]{quantity.subtract(sold), entryPrice,
                realized.add(price.subtract(entryPrice).multiply(sold))
                        .subtract(TargetTestFixture.fee(sold, price))};
    }

    /** 按 closePosition 的算法：已实现盈亏 + (平仓价 − 均价) × 数量 − 平仓手续费 */
    private static BigDecimal closed(BigDecimal[] current, BigDecimal closePrice) {
        return current[2].add(closePrice.subtract(current[1]).multiply(current[0]))
                .subtract(TargetTestFixture.fee(current[0], closePrice));
    }

    private static void assertClose(BigDecimal expected, BigDecimal actual) {
        assertNotNull(actual);
        assertTrue(expected.subtract(actual).abs().compareTo(new BigDecimal("0.000001")) < 0,
                () -> "期望 " + expected + "，实际 " + actual);
    }

    // ─── 执行处的拦截 ─────────────────────────────────────────────

    @Test
    void liveIsRejectedAtExecution() {
        f.strategy.setExecutionMode(ExecutionMode.LIVE);
        f.process(bar(0, 3));
        assertTrue(f.orders().isEmpty());
        assertNull(f.state());

        // 改回模拟盘后恢复
        f.strategy.setExecutionMode(ExecutionMode.PAPER);
        f.process(bar(0, 3));
        assertEquals(1, f.orders().size());
        assertEquals(ExecutionMode.PAPER, f.orders().get(0).getTradeMode());
        verify(f.futures, never()).placeOrder(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void nothingHappensWhenStrategyIsDisabledNotAutoTradingOrNotTarget() {
        f.strategy.setEnabled(0);
        f.process(bar(0, 3));
        f.strategy.setEnabled(1);

        f.strategy.setAutoTrade(0);
        f.process(bar(0, 3));
        f.strategy.setAutoTrade(1);

        f.strategy.setTradeMode(TradeMode.MANUAL);
        f.process(bar(0, 3));
        f.strategy.setTradeMode(TradeMode.AUTO);

        f.strategy.setStrategyType(StrategyType.SIGNAL);
        f.process(bar(0, 3));

        assertTrue(f.orders().isEmpty());
        assertNull(f.state());

        // 交易模式被改成 AUTO 之外的值时，刚才被跳过的 K 线在恢复后照常处理
        f.strategy.setStrategyType(StrategyType.TARGET);
        f.process(bar(0, 3));
        assertEquals(1, f.orders().size());
    }

    @Test
    void targetStrategyNeverTradesThroughSignals() {
        com.vertex.model.entity.strategy.Signal signal = new com.vertex.model.entity.strategy.Signal();
        signal.setSignalType(com.vertex.model.entity.strategy.SignalType.BUY);
        f.strategy.setExecutionMode(ExecutionMode.LIVE);   // 即使配置被直接改成实盘
        f.trades.executeSignal(f.strategy, signal);
        assertTrue(f.orders().isEmpty());
        assertTrue(f.positions().isEmpty());
    }

    @Test
    void targetStrategyWritesNeitherStopLossPauseNorCooldownWhileSignalStrategyDoes() {
        f.strategy.setPauseOnStopLoss(1);   // 即使被直接打开，TARGET 也不写 24 小时暂停
        f.process(bar(0, 2));
        Position position = f.positions().get(0);
        f.trades.executeStopLossClose(position);
        assertEquals(PositionStatus.CLOSED, position.getStatus());
        assertTrue(position.getRealizedPnl().signum() < 0);
        verify(f.strategies, never()).update(any(), any());
        assertNull(f.strategy.getTradingPausedUntil());

        f.trades.applyShortCooldown(STRATEGY_ID);
        verify(f.strategies, never()).update(any(), any());

        f.strategy.setStrategyType(StrategyType.SIGNAL);
        f.trades.applyShortCooldown(STRATEGY_ID);
        verify(f.strategies).update(isNull(), any());
    }

    @Test
    void existingRealtimeStopLossCheckerClosesTargetPosition() {
        f.process(bar(0, 2));
        Position position = f.positions().get(0);
        StopLossChecker checker = new StopLossChecker(f.positionManagement, f.trades, f.strategies,
                new TradingProperties());

        assertFalse(checker.checkStops(position, new BigDecimal("2800"), new BigDecimal("2770")));
        assertEquals(PositionStatus.OPEN, position.getStatus());

        // 两次推送之间的最低价触及止损价 2760：由现有止损线程平仓
        f.price.set(new BigDecimal("2700"));
        assertTrue(checker.checkStops(position, new BigDecimal("2750"), new BigDecimal("2700")));
        assertEquals(PositionStatus.CLOSED, position.getStatus());
        assertDecimal("2700", position.getClosePrice());
        verify(f.strategies, never()).update(any(), any());

        // 下一次处理 K 线时发现“已执行档数 > 0 但没有持仓”，锁定
        f.process(bar(1, 2));
        assertEquals(0, f.state().getExecutedLevel());
        assertEquals(Boolean.TRUE, f.state().getStopLocked());
    }

    // ─── 工具 ─────────────────────────────────────────────────────

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static BigDecimal qty(BigDecimal equity, int level, BigDecimal price) {
        return TargetTestFixture.qty(equity, level, price);
    }

    private static BigDecimal fee(String quantity) {
        return TargetTestFixture.fee(new BigDecimal(quantity), new BigDecimal("3000"));
    }

    private static void assertDecimal(BigDecimal expected, BigDecimal actual) {
        assertNotNull(actual);
        assertEquals(0, expected.compareTo(actual), () -> "期望 " + expected + "，实际 " + actual);
    }

    private static void assertDecimal(String expected, BigDecimal actual) {
        assertDecimal(new BigDecimal(expected), actual);
    }

    private static void assertDecimal(BigDecimal expected, BigDecimal actual, String message) {
        assertNotNull(actual, message);
        assertEquals(0, expected.compareTo(actual), () -> message + "：期望 " + expected + "，实际 " + actual);
    }

    private static void assertDecimal(String expected, BigDecimal actual, String message) {
        assertDecimal(new BigDecimal(expected), actual, message);
    }
}
