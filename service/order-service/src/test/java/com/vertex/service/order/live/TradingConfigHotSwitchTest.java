package com.vertex.service.order.live;

import com.vertex.api.config.ITargetLivePositionCounter;
import com.vertex.api.config.TradingOverrides;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.service.impl.TpOrderStatusService;
import com.vertex.service.order.support.Overrides;
import com.vertex.service.order.task.TakeProfitChecker;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 交易设置热切换：止盈挂单开关（不重启） */
class TradingConfigHotSwitchTest extends TpMakerTestBase {

    private boolean marketTakeProfit(Position position) {
        return h.bean(TakeProfitChecker.class)
                .checkTakeProfit(position, new BigDecimal("3061"), new BigDecimal("3061"));
    }

    private String status(Position position) {
        var status = h.bean(TpOrderStatusService.class).statuses(List.of(position)).get(position.getId());
        return status == null ? null : status.status() + "/" + status.reason();
    }

    private long restingPosts() {
        return fake.orderPosts().stream().filter(TpMakerTestBase::isResting).count();
    }

    @Test
    void switchingOffCancelsBooksPartialFillAndRestoresMarketTakeProfit() {
        Position position = openWithTp();
        String clientId = tp().clientOrderId;
        BigDecimal opened = position.getQuantity();
        // 撤单请求在途时又成交了一部分
        fake.beforeHandle = c -> {
            if (c.method().equals("DELETE")) {
                fake.beforeHandle = x -> {};
                fake.fill(clientId, 0.4);
            }
        };
        h.overrides = Overrides.tpMaker(false);
        tick();
        assertFalse(fake.byClientId(clientId).working());
        tick();
        BigDecimal executed = fake.byClientId(clientId).executed;
        assertTrue(executed.signum() > 0, "撤单前应有部分成交");
        assertEquals(0, opened.subtract(executed).compareTo(position(position.getId()).getQuantity()));
        assertBooksMatchExchange();
        assertTrue(tpRows().stream().noneMatch(r -> r.getActiveFlag() != null));
        assertEquals(1, restingPosts(), "开关关闭后不再新挂");

        assertTrue(marketTakeProfit(position(position.getId())));
        assertEquals(1, marketCloses().size(), "市价止盈只平一次");
        assertEquals(0, exchangeNet().signum());
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
    }

    /** 关掉后、对账撤单之前价格到达止盈价：市价止盈马上接手，不能出现没人止盈的空档 */
    @Test
    void marketTakeProfitTakesOverBeforeTheCancelRound() {
        Position position = openWithTp();
        tick();
        assertFalse(marketTakeProfit(position), "开关打开时让位给挂单");
        h.overrides = Overrides.tpMaker(false);
        assertEquals("MARKET/GATE_OFF", status(position));
        assertTrue(marketTakeProfit(position(position.getId())));
        assertEquals(1, marketCloses().size());
        tick();
        assertEquals(0, exchangeNet().signum());
        assertTrue(tpRows().stream().noneMatch(r -> r.getActiveFlag() != null));
    }

    @Test
    void switchingOnStartsPlacingWithoutRestart() {
        h.overrides = Overrides.tpMaker(false);
        buy();
        tick();
        assertEquals(0, restingPosts());
        h.overrides = Overrides.tpMaker(true);
        tick();
        assertEquals(1, restingPosts());
    }

    /** 启动时读不到设置表：不新挂，但已经挂着的不能撤 */
    @Test
    void unknownSettingsAtStartupKeepTheRestingOrder() {
        Position position = openWithTp();
        String clientId = tp().clientOrderId;
        h.overrides = TradingOverrides.UNKNOWN;
        h.restart();
        tick();
        tick();
        assertTrue(fake.byClientId(clientId).working(), "不能因为读不到设置而撤单");
        assertFalse(marketTakeProfit(position(position.getId())), "挂单还在，市价止盈仍让位，不会撤它");
        assertTrue(fake.byClientId(clientId).working());
        assertEquals("RESTING/null", status(position(position.getId())));
        // 加载成功后按表里的值判断
        h.overrides = Overrides.tpMaker(false);
        tick();
        assertFalse(fake.byClientId(clientId).working());
    }

    @Test
    void unknownSettingsDoNotPlaceNewOrders() {
        h.overrides = TradingOverrides.UNKNOWN;
        buy();
        tick();
        assertEquals(0, restingPosts());
    }

    @Test
    void countsOnlyOpenSlowLegLivePositions() {
        ITargetLivePositionCounter counter = h.bean(ITargetLivePositionCounter.class);
        assertEquals(0, counter.countOpen());
        buy();
        assertEquals(0, counter.countOpen(), "信号策略的持仓不算");
        submit(1, 2);
        assertEquals(1, counter.countOpen());
        h.jdbc.update("DELETE FROM stg_strategy WHERE id = ?", SLOW);
        assertThrows(IllegalStateException.class, counter::countOpen, "判断不了时不能少算");
    }
}
