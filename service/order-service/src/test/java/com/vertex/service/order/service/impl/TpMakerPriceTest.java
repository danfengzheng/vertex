package com.vertex.service.order.service.impl;

import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionSide;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

/** 设计 9.3 #10 价格与数量对齐、补充要求 6 持仓创建时间 */
class TpMakerPriceTest {

    private static Position position(PositionSide side, String entry, String spot, String takeProfit) {
        Position p = new Position();
        p.setSide(side);
        p.setEntryPrice(new BigDecimal(entry));
        p.setSpotRefPrice(spot == null ? null : new BigDecimal(spot));
        p.setTakeProfit(new BigDecimal(takeProfit));
        return p;
    }

    private static void price(String expected, Position p) {
        BigDecimal actual = TpMakerService.makerPrice(p, new BigDecimal("0.01"));
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "got " + actual);
    }

    @Test
    void case10_tickRoundingAndSpotConversion() {
        price("3060", position(PositionSide.LONG, "3000", null, "3060"));
        price("3060.02", position(PositionSide.LONG, "3000", null, "3060.011"));
        price("2940.01", position(PositionSide.SHORT, "3000", null, "2940.019"));
        // 现货基准 3000、合约开仓 3003：2% 的止盈换算到合约口径
        price("3063.06", position(PositionSide.LONG, "3003", "3000", "3060"));
        price("2942.94", position(PositionSide.SHORT, "3003", "3000", "2940"));
        assertEquals(0, new BigDecimal("1.234")
                .compareTo(TpMakerService.floor(new BigDecimal("1.2349"), new BigDecimal("0.001"))));
    }

    @Test
    void creationTimeMustAgreeWithSnowflakeId() {
        long now = System.currentTimeMillis();
        Position p = new Position();
        p.setId((now - 1288834974657L) << 22);
        p.setCreateTime(LocalDateTime.ofEpochSecond(now / 1000, 0, ZoneOffset.UTC));
        assertEquals(now, TpMakerReconciler.createdAtMs(p));
        p.setId(101L);
        assertNull(TpMakerReconciler.createdAtMs(p));
        p.setCreateTime(null);
        assertNull(TpMakerReconciler.createdAtMs(p));
    }
}
