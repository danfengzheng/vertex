package com.vertex.service.order.live;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.trading.OrderCreateDTO;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.client.BinanceTradeClient;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.service.impl.OrderServiceImpl;
import com.vertex.service.order.support.FakeBinance.Kind;
import com.vertex.service.order.task.FuturesOrderFillTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 实盘持仓安全：杠杆设置、止损回退与告警、入账失败告警、手动确认、加仓杠杆、手动建单 */
class LivePositionSafetyTest extends SignalTestBase {

    private void change(long id, Consumer<Strategy> c) {
        Strategy s = h.bean(StrategyRefMapper.class).selectById(id);
        c.accept(s);
        h.bean(StrategyRefMapper.class).updateById(s);
    }

    private long count(String stage) {
        return h.notifications.stream().filter(n -> n.startsWith(stage + ":")).count();
    }

    /** 告警走异步线程池：等到至少一条，再多等一会儿看有没有重复 */
    private long alerts(String stage, boolean expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (expected && count(stage) == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10);
        Thread.sleep(300);
        return count(stage);
    }

    /** 每根高低差 100 的 K 线：ATR = 100 */
    private void klines() {
        h.klineHistory = Collections.nCopies(50, KLine.builder()
                .high(qty("3050")).low(qty("2950")).close(qty("3000")).build());
    }

    private static void assertPrice(String expected, BigDecimal actual) {
        assertNotNull(actual, "expected " + expected);
        assertEquals(0, qty(expected).compareTo(actual), "expected " + expected + " got " + actual);
    }

    // ─── 杠杆和保证金模式 ───────────────────────────────────

    @Test
    void leverageAndMarginTypeAreSetBeforeEveryOpen() {
        buy();
        trades().executeClose(open(FAST));
        buy();
        assertEquals(2, fake.callsTo("/leverage").size());
        assertEquals(2, fake.callsTo("/marginType").size());
    }

    @ParameterizedTest
    @CsvSource({"-4028,0", "0,-4048"})
    void setupFailureAfterAnEarlierSuccessStillDoesNotOpen(int leverageError, int marginError) {
        buy();
        trades().executeClose(open(FAST));
        int posts = fake.orderPosts().size();
        fake.leverageErrorCode = leverageError;
        fake.marginTypeErrorCode = marginError;
        fake.positionMarginType = "cross"; // 与目标逐仓不一致，-4048 不能放行
        buy();
        assertEquals(posts, fake.orderPosts().size());
        assertNull(open(FAST));
        assertEquals(OrderStatus.REJECTED, lastOrder().getStatus());
    }

    @Test
    void unchangedMarginTypeErrorCountsAsSuccess() {
        fake.marginTypeErrorCode = -4046;
        buy();
        assertNotNull(open(FAST));
    }

    // ─── ATR 取不到 ─────────────────────────────────────────

    @ParameterizedTest
    @CsvSource({"BUY,2760,3240", "SELL,3240,2760"})
    void fixedAtrWithoutKlinesFallsBackToPercent(SignalType type, String stop, String profit) throws Exception {
        change(FAST, s -> {
            s.setAtrStopMultiplier(qty("2"));
            s.setAtrTakeProfitMultiplier(qty("3"));
            s.setStopLossPct(qty("8"));
            s.setTakeProfitPct(qty("8"));
        });
        signal(fast, type);
        assertPrice(stop, open(FAST).getStopLoss());
        assertPrice(profit, open(FAST).getTakeProfit());
        assertNull(open(FAST).getStopLossStage());
        assertEquals(0, alerts("NO_STOP_LOSS", false));
    }

    @Test
    void atrValuesAreUnchangedWhenKlinesExist() {
        klines();
        change(FAST, s -> {
            s.setAtrStopMultiplier(qty("2"));
            s.setAtrTakeProfitMultiplier(qty("3"));
            s.setStopLossPct(qty("8"));
            s.setTakeProfitPct(qty("8"));
        });
        buy();
        assertPrice("2800", open(FAST).getStopLoss());
        assertPrice("3300", open(FAST).getTakeProfit());
    }

    /** 回退后是 INITIAL 阶段：K 线恢复后移动止损照常接管，止损只朝有利方向移动 */
    @ParameterizedTest
    @CsvSource({"BUY,1,2760", "SELL,-1,3240"})
    void trailingStopFallbackIsTakenOverLater(SignalType type, int dir, String fallback) {
        change(FAST, s -> {
            s.setInitialStopMultiplier(qty("2"));
            s.setBreakevenActivationMultiplier(qty("1"));
            s.setTrailingActivationMultiplier(qty("2"));
            s.setTrailingDistanceMultiplier(qty("1"));
            s.setStopLossPct(qty("8"));
        });
        signal(fast, type);
        Position p = open(FAST);
        assertPrice(fallback, p.getStopLoss());
        assertEquals(StopLossStage.INITIAL, p.getStopLossStage());
        assertPrice("3000", p.getHighestPrice());
        assertPrice("3000", p.getLowestPrice());

        BigDecimal previous = p.getStopLoss();
        StopLossStage[] stages = {StopLossStage.BREAKEVEN, StopLossStage.TRAILING,
                StopLossStage.TRAILING, StopLossStage.TRAILING};
        // 朝有利方向 +150、+250、+600，然后回撤
        int[] moves = {150, 250, 600, 100};
        for (int i = 0; i < moves.length; i++) {
            BigDecimal close = BigDecimal.valueOf(3000 + dir * moves[i]);
            trades().updateTrailingStops(reload(fast), qty("100"), List.of(KLine.builder().close(close).build()));
            p = open(FAST);
            assertEquals(stages[i], p.getStopLossStage(), "第 " + i + " 步");
            assertTrue(p.getStopLoss().compareTo(previous) * dir >= 0, previous + " -> " + p.getStopLoss());
            previous = p.getStopLoss();
        }
        // 最优价 ±600，距离 1×100
        assertPrice(String.valueOf(3000 + dir * 500), previous);
    }

    /** 已有止损时（限价单后续成交、页面重置）ATR 取不到仍保留原价，不换成百分比价 */
    @Test
    void existingStopIsKeptWhenAtrBecomesUnavailable() {
        klines();
        change(FAST, s -> {
            s.setInitialStopMultiplier(qty("1"));
            s.setStopLossPct(qty("8"));
        });
        buy();
        h.jdbc.update("UPDATE trd_position SET stop_loss = 2950, stop_loss_stage = 'BREAKEVEN'");
        h.klineHistory = null;
        Order order = new Order();
        order.setStrategyId(FAST);
        order.setAccountId(h.ACCOUNT_ID);
        order.setExchange("binance");
        order.setSymbol("ETHUSDT");
        order.setSide(OrderSide.BUY);
        order.setMarketType(MarketType.USDM);
        trades().setStopLossTakeProfit(order, reload(fast));
        assertPrice("2950", open(FAST).getStopLoss());
        assertEquals(StopLossStage.BREAKEVEN, open(FAST).getStopLossStage());
    }

    @ParameterizedTest
    @CsvSource({"LIVE,BUY,LONG", "LIVE,SELL,SHORT", "PAPER,BUY,LONG"})
    void missingStopIsAlertedOnce(ExecutionMode mode, SignalType type, String side) throws Exception {
        change(FAST, s -> {
            s.setExecutionMode(mode);
            s.setStopLossPct(null);
            s.setInitialStopMultiplier(qty("2"));
        });
        signal(fast, type);
        assertNull(open(FAST).getStopLoss());
        assertEquals(1, alerts("NO_STOP_LOSS", true));
        String message = h.notifications.stream().filter(n -> n.startsWith("NO_STOP_LOSS:")).findFirst().orElseThrow();
        for (String part : new String[]{"fast-8", "ETHUSDT", side, "人工处理"}) {
            assertTrue(message.contains(part), message);
        }
    }

    @Test
    void dynamicStopOnlyStrategyIsNotAlerted() throws Exception {
        change(FAST, s -> {
            s.setStopLossPct(null);
            s.setSuperTrendSlOffsetPct(qty("1"));
            s.setEmaTrailPeriod(20);
            s.setEmaTrailBufferPct(qty("1"));
        });
        buy();
        assertEquals(0, alerts("NO_STOP_LOSS", false));
    }

    // ─── 入账失败 ───────────────────────────────────────────

    /** 回滚的尝试不发无止损告警；入账失败每张订单只告警一次；恢复后照常入账 */
    @Test
    void bookingFailureIsAlertedOnceAndRolledBackAttemptsStaySilent() throws Exception {
        change(FAST, s -> {
            s.setStopLossPct(null);
            s.setAtrStopMultiplier(qty("2"));
        });
        h.jdbc.execute("ALTER TABLE trd_order ADD CONSTRAINT no_booking CHECK (fee_position_id IS NULL)");
        buy();
        h.ageOrders();
        for (int i = 0; i < 3; i++) {
            try {
                poll();
            } catch (Exception ignored) {
            }
        }
        assertNull(open(FAST));
        assertEquals(OrderStatus.SUBMITTED, lastOrder().getStatus());
        assertEquals(1, alerts("BOOKING_FAILED", true));
        assertEquals(0, count("NO_STOP_LOSS"));
        assertTrue(h.notifications.stream().anyMatch(n -> n.contains("暂无持仓和止损") && n.contains("继续重试")),
                h.notifications.toString());

        h.jdbc.execute("ALTER TABLE trd_order DROP CONSTRAINT no_booking");
        poll();
        assertNotNull(open(FAST));
        assertEquals(1, alerts("NO_STOP_LOSS", true));
    }

    @Test
    void limitOrderBookingFailureIsAlerted() throws Exception {
        h.enableSlippage();
        h.jdbc.execute("ALTER TABLE trd_position ADD CONSTRAINT no_position CHECK (quantity < 0)");
        buy();
        h.ageOrders();
        poll();
        assertEquals(1, alerts("BOOKING_FAILED", true));
    }

    // ─── 手动确认 ───────────────────────────────────────────

    private void manual(ExecutionMode mode) {
        change(FAST, s -> {
            s.setTradeMode(TradeMode.MANUAL);
            s.setExecutionMode(mode);
        });
    }

    private void confirm(Order order) {
        trades().confirmOrder(order.getId(), null);
    }

    private void assertRefused(Order order) {
        BizException e = assertThrows(BizException.class, () -> confirm(order));
        assertTrue(e.getMessage().contains("已有持仓"), e.getMessage());
        assertEquals(OrderStatus.PENDING,
                orders().stream().filter(o -> o.getId().equals(order.getId())).findFirst().orElseThrow().getStatus());
        trades().rejectOrder(order.getId());
    }

    @ParameterizedTest
    @CsvSource({"LIVE,BUY,BUY", "PAPER,BUY,BUY", "LIVE,BUY,SELL", "PAPER,BUY,SELL", "LIVE,SELL,BUY"})
    void secondPendingOpenIsRefusedWhileAPositionIsOpen(ExecutionMode mode, SignalType first, SignalType second) {
        manual(mode);
        signal(fast, first);
        signal(fast, second);
        List<Order> pending = orders();
        assertEquals(2, pending.size());
        confirm(pending.get(0));
        BigDecimal quantity = open(FAST).getQuantity();
        int posts = fake.orderPosts().size();

        assertRefused(pending.get(1));

        assertPrice(quantity.toPlainString(), open(FAST).getQuantity());
        assertEquals(posts, fake.orderPosts().size());
    }

    /** 现货客户端整体替换为 mock，不发任何请求 */
    @Test
    void spotBuyIsRefusedWhileAPositionIsOpen() {
        h.jdbc.update("UPDATE trd_exchange_account SET market_type = 'SPOT'");
        change(FAST, s -> {
            s.setPositionSizing(PositionSizing.FIXED);
            s.setTradeQuantity(qty("0.1"));
        });
        manual(ExecutionMode.LIVE);
        BinanceTradeClient spot = mock(BinanceTradeClient.class);
        when(spot.getStepSize(any())).thenReturn(qty("0.0001"));
        when(spot.placeOrder(any(), any(), any(), any(), any(), any(), any())).thenReturn(new JSONObject()
                .fluentPut("orderId", "1").fluentPut("status", "FILLED").fluentPut("executedQty", "0.1")
                .fluentPut("cummulativeQuoteQty", "300").fluentPut("fills", new JSONArray()));
        ReflectionTestUtils.setField(trades(), "binanceTradeClient", spot);
        buy();
        buy();
        List<Order> pending = orders();
        confirm(pending.get(0));

        assertRefused(pending.get(1));

        verify(spot, times(1)).placeOrder(any(), any(), any(), any(), any(), any(), any());
    }

    // ─── 加仓后的杠杆显示 ───────────────────────────────────

    @ParameterizedTest
    @EnumSource(ExecutionMode.class)
    void targetAddUpdatesLeverageAndMarginTypeOnThePosition(ExecutionMode mode) {
        change(SLOW, s -> s.setExecutionMode(mode));
        slow = h.bean(StrategyRefMapper.class).selectById(SLOW);
        submit(1, 2);
        change(SLOW, s -> {
            s.setLeverage(3);
            s.setMarginType(MarginType.CROSS);
        });
        submit(2, 4);
        assertEquals(3, open(SLOW).getLeverage());
        assertEquals(MarginType.CROSS, open(SLOW).getMarginType());
    }

    // ─── 手动建单 ───────────────────────────────────────────

    private static OrderCreateDTO order(ExecutionMode mode) {
        OrderCreateDTO dto = new OrderCreateDTO();
        dto.setAccountId(com.vertex.service.order.support.LiveHarness.ACCOUNT_ID);
        dto.setExchange("binance");
        dto.setSymbol("ETHUSDT");
        dto.setSide(OrderSide.BUY);
        dto.setOrderType(OrderType.MARKET);
        dto.setQuantity(new BigDecimal("0.1"));
        dto.setExecutionMode(mode);
        return dto;
    }

    @Test
    void liveOrdersCannotBeCreatedDirectly() {
        OrderServiceImpl service = h.bean(OrderServiceImpl.class);
        BizException e = assertThrows(BizException.class, () -> service.create(order(ExecutionMode.LIVE)));
        assertTrue(e.getMessage().contains("不支持直接创建实盘订单"), e.getMessage());
        assertTrue(orders().isEmpty());
        assertNotNull(service.create(order(ExecutionMode.PAPER)));
    }
}
