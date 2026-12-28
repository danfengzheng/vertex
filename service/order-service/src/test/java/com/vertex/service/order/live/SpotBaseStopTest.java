package com.vertex.service.order.live;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.service.impl.PositionManagementService;
import com.vertex.service.order.support.FakeBinance.Kind;
import com.vertex.service.order.task.TakeProfitChecker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 现货基准价：合约成交价 3000、现货价 2970 */
class SpotBaseStopTest extends SignalTestBase {

    @BeforeEach
    void basis() {
        h.spotPrice = qty("2970");
    }

    private void configureFast(java.util.function.Consumer<com.vertex.model.entity.strategy.Strategy> change) {
        change.accept(fast);
        h.bean(StrategyRefMapper.class).updateById(fast);
    }

    private void moveMarket(String contract, String spot) {
        fake.price = qty(contract);
        h.spotPrice = qty(spot);
    }

    private Order openOrder() {
        return orders().stream().filter(o -> !o.isReduceOnly()).findFirst().orElseThrow();
    }

    private static BigDecimal weighted(BigDecimal q1, String p1, BigDecimal q2, String p2) {
        return q1.multiply(new BigDecimal(p1)).add(q2.multiply(new BigDecimal(p2)))
                .divide(q1.add(q2), 10, RoundingMode.HALF_UP);
    }

    private static void assertNear(BigDecimal expected, BigDecimal actual) {
        assertEquals(expected.doubleValue(), actual.doubleValue(), 1e-6, "expected " + expected + " got " + actual);
    }

    private static BigDecimal stop8(BigDecimal base) {
        return base.multiply(new BigDecimal("0.92"));
    }

    @Test
    void orderAndPositionKeepSpotReferenceWhileEntryStaysContractPrice() {
        buy();
        assertQty("2970", openOrder().getSpotRefPrice());
        assertQty("2970", fastPosition().getSpotRefPrice());
        assertQty("3000", fastPosition().getEntryPrice());
    }

    @Test
    void stagedTakeProfitAndBreakevenUseSpotBase() {
        configureFast(s -> {
            s.setStopLossPct(qty("8"));
            s.setTakeProfitPct1(qty("5"));
            s.setTakeProfitSize1(qty("50"));
            s.setTakeProfitPct2(qty("10"));
            s.setTakeProfitSize2(qty("40"));
            s.setMoveStopToBreakevenAfterStage(1);
        });
        buy();
        assertQty("3118.5", fastPosition().getTakeProfit());

        // 现货 3120 已过 2970×1.05，未到按均价算的 3150
        moveMarket("3150", "3120");
        h.bean(TakeProfitChecker.class).checkTakeProfit(fastPosition(), qty("3120"), qty("3120"));

        Position p = fastPosition();
        assertEquals(1, p.getTakeProfitStage());
        assertQty("2970", p.getStopLoss());
        assertEquals(StopLossStage.BREAKEVEN, p.getStopLossStage());
        assertQty("3267", p.getTakeProfit());
        // 减仓不改基准价和均价
        assertQty("2970", p.getSpotRefPrice());
        assertQty("3000", p.getEntryPrice());
    }

    @Test
    void trailingBreakevenActivatesAndMovesToSpotBase() {
        buy();
        Position p = fastPosition();
        h.jdbc.update("UPDATE trd_position SET stop_loss_stage = 'INITIAL', stop_loss = 2600 WHERE id = ?", p.getId());
        configureFast(s -> s.setBreakevenActivationMultiplier(qty("0.5")));

        // 阈值 2970 + 50 = 3020；按均价算要到 3050
        trades().updateTrailingStops(reload(fast), qty("100"), List.of(KLine.builder().close(qty("3025")).build()));

        assertQty("2970", fastPosition().getStopLoss());
        assertEquals(StopLossStage.BREAKEVEN, fastPosition().getStopLossStage());
    }

    @Test
    void targetAddWeightsSpotReferenceAndReduceKeepsIt() {
        submit(1, 2);
        BigDecimal first = open(SLOW).getQuantity();
        moveMarket("3100", "3050");
        submit(2, 4);
        Position p = open(SLOW);
        BigDecimal added = p.getQuantity().subtract(first);
        BigDecimal base = weighted(first, "2970", added, "3050");
        assertNear(base, p.getSpotRefPrice());
        assertNear(weighted(first, "3000", added, "3100"), p.getEntryPrice());
        assertNear(stop8(base), p.getStopLoss());

        moveMarket("3200", "3180");
        submit(3, 1);
        Position reduced = open(SLOW);
        assertTrue(reduced.getQuantity().compareTo(p.getQuantity()) < 0);
        assertQty(p.getSpotRefPrice().toPlainString(), reduced.getSpotRefPrice());
        assertQty(p.getStopLoss().toPlainString(), reduced.getStopLoss());
        assertNull(orders().get(orders().size() - 1).getSpotRefPrice(), "减仓单不记基准价");

        // 全平后重新开仓，基准价重新开始
        submit(4, 0);
        moveMarket("2800", "2790");
        submit(5, 2);
        assertQty("2790", open(SLOW).getSpotRefPrice());
    }

    @Test
    void legacyPositionWeighsItsOldPartAtEntryPriceAndKeepsItsStopUntilThen() {
        submit(1, 2);
        h.jdbc.update("UPDATE trd_position SET spot_ref_price = NULL, stop_loss = 2760");
        BigDecimal first = open(SLOW).getQuantity();
        assertQty("3000", open(SLOW).triggerBasePrice());

        moveMarket("3100", "3050");
        submit(2, 2);
        assertQty("2760", open(SLOW).getStopLoss());

        submit(3, 4);
        Position p = open(SLOW);
        BigDecimal base = weighted(first, "3000", p.getQuantity().subtract(first), "3050");
        assertNear(base, p.getSpotRefPrice());
        assertNear(stop8(base), p.getStopLoss());
    }

    @Test
    void missingSpotPriceFallsBackToEntryPriceWithoutBlockingTheOrder() {
        configureFast(s -> s.setStopLossPct(qty("8")));
        h.spotMissing = true;
        buy();
        assertNull(openOrder().getSpotRefPrice());
        assertNull(fastPosition().getSpotRefPrice());
        assertQty("2760", fastPosition().getStopLoss());
    }

    /** 加仓单没取到现货价：新增部分按它自己的成交价加权，旧部分仍用原基准价 */
    @Test
    void addWithoutSpotPriceWeighsThatPartAtItsFillPrice() {
        h.enableSlippage();
        fake.next(Kind.FILL);
        buy();
        Position first = fastPosition();
        PositionManagementService positions = h.bean(PositionManagementService.class);
        Order add = new Order();
        add.setStrategyId(FAST);
        add.setAccountId(first.getAccountId());
        add.setExchange("binance");
        add.setSymbol("ETHUSDT");
        add.setSide(OrderSide.BUY);
        add.setMarketType(MarketType.USDM);
        add.setTradeMode(ExecutionMode.LIVE);
        add.setFilledQuantity(first.getQuantity());
        add.setFilledPrice(qty("3100"));
        positions.updatePosition(add);
        assertQty("3035", fastPosition().getSpotRefPrice());   // (2970 + 3100) / 2
        assertQty("3050", fastPosition().getEntryPrice());
    }

    @Test
    void partialLimitFillsAndDelayedFillUseThePriceAtSubmission() {
        h.enableSlippage();
        configureFast(s -> s.setStopLossPct(qty("8")));
        fake.next(Kind.PARTIAL_WORKING, 0.3);
        buy();
        assertQty("2970", fastPosition().getSpotRefPrice());

        h.spotPrice = qty("2900");
        fake.finish(openOrder().getClientOrderId(), "PARTIALLY_FILLED", 0.6);
        poll();
        fake.finish(openOrder().getClientOrderId(), "FILLED", 1.0);
        poll();
        poll();

        Position p = fastPosition();
        assertQty(fake.longQty().toPlainString(), p.getQuantity());
        assertQty("2970", p.getSpotRefPrice());
        assertQty(stop8(qty("2970")).toPlainString(), p.getStopLoss());
    }

    @Test
    void restingOrderFilledLaterByPollingUsesThePriceAtSubmission() {
        h.enableSlippage();
        fake.next(Kind.NEW_WORKING);
        buy();
        assertNull(fastPosition());

        h.spotPrice = qty("2900");
        fake.finish(openOrder().getClientOrderId(), "FILLED", 1.0);
        poll();
        assertQty("2970", fastPosition().getSpotRefPrice());
    }

    @Test
    void recoveryAfterRestartUsesThePriceAtSubmission() {
        configureFast(s -> s.setStopLossPct(qty("8")));
        fake.next(Kind.TIMEOUT_FILLED);
        fake.lookupFails = true;
        buy();
        assertNull(fastPosition());

        h.restart();
        fake.lookupFails = false;
        h.spotPrice = qty("2900");
        h.ageOrders();
        poll();
        assertQty("2970", fastPosition().getSpotRefPrice());
        assertQty(stop8(qty("2970")).toPlainString(), fastPosition().getStopLoss());
    }

    @Test
    void targetRecoveryAfterRestartUsesThePriceAtSubmission() {
        fake.next(Kind.TIMEOUT_FILLED);
        fake.lookupFails = true;
        submit(1, 2);
        assertNull(open(SLOW));

        h.restart();
        fake.lookupFails = false;
        h.spotPrice = qty("2900");
        h.ageOrders();
        poll();
        assertQty("2970", open(SLOW).getSpotRefPrice());
        assertQty("2732.4", open(SLOW).getStopLoss());
    }

    @Test
    void manualConfirmationRecordsThePriceAtSubmissionNotAtCreation() {
        configureFast(s -> s.setTradeMode(TradeMode.MANUAL));
        buy();
        h.spotPrice = qty("2950");
        trades().confirmOrder(openOrder().getId(), reload(fast));
        assertQty("2950", fastPosition().getSpotRefPrice());
    }

    /** 模拟盘按成交价算（它本来就是现货价），不记基准价，行为不变 */
    @Test
    void paperKeepsUsingItsFillPrice() {
        configureFast(s -> {
            s.setExecutionMode(ExecutionMode.PAPER);
            s.setStopLossPct(qty("8"));
            s.setFeeRate(BigDecimal.ZERO);
        });
        fake.price = qty("3000");
        signal(fast, SignalType.BUY);   // 信号价 3000，当前现货价 2970
        Position p = fastPosition();
        assertQty("3000", p.getEntryPrice());
        assertNull(p.getSpotRefPrice());
        assertQty("2760", p.getStopLoss());
        assertNull(openOrder().getSpotRefPrice());
        assertEquals(0, h.bean(PositionMapper.class).selectList(null).stream()
                .filter(x -> x.getSpotRefPrice() != null).count());
    }
}
