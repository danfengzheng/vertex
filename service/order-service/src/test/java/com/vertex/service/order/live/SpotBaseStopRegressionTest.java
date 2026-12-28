package com.vertex.service.order.live;

import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.trading.Position;
import com.vertex.service.order.mapper.StrategyRefMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

/**
 * 合约成交价 3000、现货价 2970。触发看现货价，止损止盈也要按现货价算。
 * 本类只用修复前就有的接口，拿到修复前的代码上会失败。
 */
class SpotBaseStopRegressionTest extends SignalTestBase {

    @BeforeEach
    void basis() {
        h.spotPrice = qty("2970");
    }

    private void percentStops() {
        fast.setStopLossPct(qty("8"));
        fast.setTakeProfitPct(qty("10"));
        h.bean(StrategyRefMapper.class).updateById(fast);
    }

    @Test
    void longPercentStopAndTakeProfitAreBasedOnSpot() {
        percentStops();
        buy();
        Position p = fastPosition();
        assertQty("3000", p.getEntryPrice());
        assertQty("2732.4", p.getStopLoss());
        assertQty("3267", p.getTakeProfit());
    }

    @Test
    void shortPercentStopAndTakeProfitAreBasedOnSpot() {
        percentStops();
        signal(fast, SignalType.SELL);
        Position p = fastPosition();
        assertQty("3000", p.getEntryPrice());
        assertQty("3207.6", p.getStopLoss());
        assertQty("2673", p.getTakeProfit());
    }

    @Test
    void targetStopIsBasedOnSpot() {
        submit(1, 2);
        Position p = open(SLOW);
        assertQty("3000", p.getEntryPrice());
        assertQty("2732.4", p.getStopLoss());
    }
}
