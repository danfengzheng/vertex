package com.vertex.service.order.live;

import com.vertex.model.entity.trading.*;
import com.vertex.service.order.support.FakeBinance;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/** 设计 9.3 #3、#10：挂单、成交入账、价格与数量 */
class TpMakerPlaceAndFillTest extends TpMakerTestBase {

    /** #10 挂一张 GTX 只减仓限价单，价格=开仓价×1.02 */
    @Test
    void case10_placesPostOnlyReduceOnlyAtTakeProfit() {
        openWithTp();
        FakeBinance.FakeOrder order = tp();
        assertEquals("SELL", order.side);
        assertEquals("LONG", order.positionSide);
        assertQty("3060", order.price);
        assertQty(fake.longQty().toPlainString(), order.quantity);
        assertTrue(order.clientOrderId.startsWith("vxp"));
        assertTrue(order.clientOrderId.length() <= 36);
    }

    /** #3 全部成交：持仓关闭、按限价记盈亏、maker 手续费，只记一次 */
    @Test
    void case03_fullFillBooksOnce() {
        Position position = openWithTp();
        BigDecimal before = position.getRealizedPnl();
        BigDecimal quantity = position.getQuantity();
        fake.fill(tp().clientOrderId, 1.0);
        tick();
        tick();
        h.restart();
        tick();
        Position closed = position(position.getId());
        assertEquals(PositionStatus.CLOSED, closed.getStatus());
        assertQty("3060", closed.getClosePrice());
        BigDecimal gross = new BigDecimal("60").multiply(quantity);
        BigDecimal fee = new BigDecimal("3060").multiply(quantity).multiply(new BigDecimal("0.0002"));
        assertEquals(0, before.add(gross).subtract(fee).compareTo(closed.getRealizedPnl()),
                "realizedPnl=" + closed.getRealizedPnl());
        assertEquals(1, orders().stream().filter(o -> o.getClientOrderId().startsWith("vxp")).count());
    }

    /** #3 分两次成交：两条增量记录，数量和盈亏正确；剩余一致时不重挂 */
    @Test
    void case03_twoPartialFills() {
        Position position = openWithTp();
        String clientId = tp().clientOrderId;
        fake.fill(clientId, 0.4);
        tick();
        Position partial = position(position.getId());
        assertEquals(PositionStatus.OPEN, partial.getStatus());
        assertQty(fake.longQty().toPlainString(), partial.getQuantity());
        assertEquals(position.getStopLoss(), partial.getStopLoss());
        assertEquals(position.getTakeProfit(), partial.getTakeProfit());
        assertEquals(position.getLeverage(), partial.getLeverage());
        assertEquals(position.getMarginType(), partial.getMarginType());
        assertEquals(position.getTakeProfitStage(), partial.getTakeProfitStage());
        assertEquals(position.getStopLossStage(), partial.getStopLossStage());
        tick();
        assertEquals(clientId, tp().clientOrderId);
        fake.fill(clientId, 1.0);
        tick();
        assertEquals(PositionStatus.CLOSED, position(position.getId()).getStatus());
        var booked = orders().stream().filter(o -> o.getClientOrderId().startsWith("vxp")).toList();
        assertEquals(2, booked.size());
        assertTrue(booked.get(0).isPartialClose());
        assertFalse(booked.get(1).isPartialClose());
        assertQty(position.getQuantity().toPlainString(),
                booked.get(0).getFilledQuantity().add(booked.get(1).getFilledQuantity()));
    }
}
