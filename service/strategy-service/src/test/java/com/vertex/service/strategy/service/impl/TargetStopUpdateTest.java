package com.vertex.service.strategy.service.impl;

import com.vertex.model.dto.strategy.StrategyUpdateDTO;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionStatus;
import com.vertex.model.vo.strategy.StrategyUpdateResultVO;
import com.vertex.service.order.support.FakeBinance.Call;
import com.vertex.service.order.support.LiveHarness;
import com.vertex.service.order.task.StopLossChecker;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

class TargetStopUpdateTest extends TargetStopUpdateTestBase {

    private StrategyUpdateResultVO save(String pct) {
        return service.update(edit(SLOW, pct));
    }

    private StrategyUpdateResultVO confirm(String pct) {
        StrategyUpdateDTO dto = edit(SLOW, pct);
        dto.setConfirmStopTrigger(true);
        return service.update(dto);
    }

    @Test
    void smallerAndLargerRatioUseTheSpotBaseAndReportTheNewStop() {
        submit(1, 2);
        StrategyUpdateResultVO result = save("5");
        assertFalse(result.isConfirmRequired());
        assertTrue(result.isStopUpdated());
        assertNum("2821.5", result.getStopLoss());
        assertNum("2821.5", position().getStopLoss());
        assertNum("5", storedPct());

        assertTrue(save("12").isStopUpdated());
        assertNum("2613.6", position().getStopLoss());
    }

    @Test
    void zeroOrEmptyReallyWritesNullAndTurningItBackOnSetsItAgain() {
        submit(1, 2);
        for (String off : new String[]{"0", null}) {
            StrategyUpdateResultVO result = save(off);
            assertTrue(result.isStopUpdated());
            assertNull(result.getStopLoss());
            assertNull(position().getStopLoss());
            assertNull(h.jdbc.queryForObject("SELECT stop_loss FROM trd_position", BigDecimal.class));
            assertTrue(save("8").isStopUpdated());
            assertNum("2732.4", position().getStopLoss());
        }
    }

    @Test
    void savingOtherFieldsWithTheSameRatioLeavesTheStopAlone() {
        submit(1, 2);
        h.jdbc.update("UPDATE trd_position SET stop_loss = 2500");
        StrategyUpdateDTO dto = edit(SLOW, "8.00");
        dto.setDescription("改备注");
        dto.setPositionRatio(new BigDecimal("0.20"));
        assertFalse(service.update(dto).isStopUpdated());
        assertNum("2500", position().getStopLoss());
        assertEquals("改备注", strategies.selectById(SLOW).getDescription());
    }

    @Test
    void legacyPositionUsesEntryPriceAsBase() {
        submit(1, 2);
        h.jdbc.update("UPDATE trd_position SET spot_ref_price = NULL, stop_loss = 2760");
        save("5");
        assertNum("2850", position().getStopLoss());
    }

    @Test
    void immediateTriggerNeedsConfirmationAndSavesNothingUntilThen() {
        submit(1, 2);
        h.spotPrice = new BigDecimal("2800");
        StrategyUpdateDTO dto = edit(SLOW, "5");
        dto.setDescription("不应保存");
        StrategyUpdateResultVO result = service.update(dto);
        assertTrue(result.isConfirmRequired());
        assertFalse(result.isStopUpdated());
        assertNum("2800", result.getCurrentPrice());
        assertNum("2821.5", result.getStopLoss());
        assertNum("8", storedPct());
        assertNull(strategies.selectById(SLOW).getDescription());
        assertNum("2732.4", position().getStopLoss());

        assertTrue(confirm("5").isStopUpdated());
        assertNum("5", storedPct());
        assertNum("2821.5", position().getStopLoss());
    }

    @Test
    void stopEqualToCurrentPriceAlsoNeedsConfirmation() {
        submit(1, 2);
        h.spotPrice = new BigDecimal("2821.5");
        assertTrue(save("5").isConfirmRequired());
    }

    @Test
    void missingPriceNeedsConfirmation() {
        submit(1, 2);
        h.spotMissing = true;
        StrategyUpdateResultVO result = save("5");
        assertTrue(result.isConfirmRequired());
        assertNull(result.getCurrentPrice());
        assertNum("8", storedPct());
        assertTrue(confirm("5").isStopUpdated());
        assertNum("2821.5", position().getStopLoss());
        // 关闭止损不需要价格
        assertFalse(save("0").isConfirmRequired());
        assertNull(position().getStopLoss());
    }

    @Test
    void noPositionOrClosedPositionSavesWithoutTouchingPositions() {
        h.spotPrice = new BigDecimal("2800");
        assertFalse(save("5").isStopUpdated());
        assertNum("5", storedPct());

        h.spotPrice = new BigDecimal("2970");
        submit(1, 2);
        submit(2, 0);
        assertEquals(PositionStatus.CLOSED, position().getStatus());
        BigDecimal before = position().getStopLoss();
        h.spotPrice = new BigDecimal("1000");
        StrategyUpdateResultVO result = save("12");
        assertFalse(result.isConfirmRequired());
        assertFalse(result.isStopUpdated());
        assertNum(before.toPlainString(), position().getStopLoss());
        assertNum("12", storedPct());
    }

    /** 策略先写、持仓后写：持仓写入前后失败，已经写过的策略比例也要回滚 */
    @Test
    void failureWritingThePositionRollsBackTheStrategyToo() {
        submit(1, 2);
        for (boolean after : new boolean[]{false, true}) {
            h.crash.arm(0, after);
            assertThrows(Throwable.class, () -> save("5"));
            assertEquals(java.util.List.of("PositionMapper.update"), h.crash.statements);
            h.crash.arm(-1, false);
            assertNum("8", storedPct());
            assertNum("2732.4", position().getStopLoss());
        }
        assertTrue(save("5").isStopUpdated());
    }

    @Test
    void signalStrategyKeepsItsOpenPositionStop() {
        Strategy fast = LiveHarness.liveTarget(8L);
        fast.setName("fast");
        fast.setStrategyType(StrategyType.SIGNAL);
        fast.setIndicatorConfigs("[{}]");
        h.insert(fast);
        submit(1, 2);
        h.jdbc.update("UPDATE trd_position SET strategy_id = 8");
        StrategyUpdateDTO dto = edit(8L, "1");
        StrategyUpdateResultVO result = service.update(dto);
        assertFalse(result.isConfirmRequired());
        assertFalse(result.isStopUpdated());
        assertNum("1", strategies.selectById(8L).getStopLossPct());
        assertNum("2732.4", h.jdbc.queryForObject("SELECT stop_loss FROM trd_position", BigDecimal.class));
    }

    /** 加仓单在途（持有策略锁）时保存：保存要等它入账，最终止损按新比例和加权后的基准价 */
    @Test
    void saveWaitsForAnInFlightAddAndDoesNotGetOverwritten() throws Exception {
        submit(1, 2);
        CountDownLatch sent = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.fake.afterHandle = block(sent, release);
        CompletableFuture<Void> add = CompletableFuture.runAsync(() -> submit(2, 4));
        assertTrue(sent.await(5, TimeUnit.SECONDS));

        CompletableFuture<StrategyUpdateResultVO> update = CompletableFuture.supplyAsync(() -> save("5"));
        assertThrows(TimeoutException.class, () -> update.get(300, TimeUnit.MILLISECONDS));
        release.countDown();
        add.get(5, TimeUnit.SECONDS);
        assertTrue(update.get(5, TimeUnit.SECONDS).isStopUpdated());

        Position p = position();
        assertEquals(4, h.jdbc.queryForObject("SELECT executed_level FROM stg_target_state", Integer.class));
        assertNum(p.triggerBasePrice().multiply(new BigDecimal("0.95"))
                .setScale(8, java.math.RoundingMode.HALF_UP).toPlainString(), p.getStopLoss());
    }

    /** 止损正在平仓（持有持仓锁）时保存：等平完后不再给已平仓的持仓写值 */
    @Test
    void saveDuringAStopCloseDoesNotWriteTheClosedPosition() throws Exception {
        submit(1, 2);
        CountDownLatch sent = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.fake.afterHandle = block(sent, release);
        Position triggered = position();
        triggered.setStopTriggerPrice(new BigDecimal("2700"));
        CompletableFuture<Void> close = CompletableFuture.runAsync(() -> trades().executeStopLossClose(triggered));
        assertTrue(sent.await(5, TimeUnit.SECONDS));

        CompletableFuture<StrategyUpdateResultVO> update = CompletableFuture.supplyAsync(() -> save("5"));
        assertThrows(TimeoutException.class, () -> update.get(300, TimeUnit.MILLISECONDS));
        release.countDown();
        close.get(5, TimeUnit.SECONDS);
        assertFalse(update.get(5, TimeUnit.SECONDS).isStopUpdated());
        assertEquals(PositionStatus.CLOSED, position().getStatus());
        assertNum("2732.4", position().getStopLoss());
    }

    /** 止损线程手里还是改之前的持仓对象：锁内按新止损价复核，放宽或关闭后不平仓 */
    @Test
    void staleStopThreadObjectDoesNotCloseAfterTheStopWasWidenedOrRemoved() {
        for (String pct : new String[]{"12", "0"}) {
            submit(1 + (pct.equals("0") ? 1 : 0), 2);
            Position stale = position();
            save(pct);
            h.spotPrice = new BigDecimal("2700");
            h.bean(StopLossChecker.class).checkStops(stale, new BigDecimal("2700"), new BigDecimal("2700"));
            assertEquals(PositionStatus.OPEN, position().getStatus(), "比例 " + pct);
            h.spotPrice = new BigDecimal("2970");
            save("8");
        }
    }

    @Test
    void confirmedRatioActuallyClosesOnTheNextStopCheck() {
        submit(1, 2);
        h.spotPrice = new BigDecimal("2800");
        confirm("5");
        h.bean(StopLossChecker.class).checkStops(position(), new BigDecimal("2800"), new BigDecimal("2800"));
        assertEquals(PositionStatus.CLOSED, position().getStatus());
        assertNum("0", h.fake.longQty());
    }

    private static java.util.function.Consumer<Call> block(CountDownLatch sent, CountDownLatch release) {
        return call -> {
            if (!call.isOrderPost()) return;
            sent.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        };
    }
}
