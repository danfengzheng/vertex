package com.vertex.service.order.live;

import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.MarginType;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionSide;
import com.vertex.model.entity.trading.TradeMode;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 持仓上的杠杆和保证金模式必须来自策略，不能落成数据库默认的 1 倍、逐仓 */
class PositionLeverageTest extends SignalTestBase {

    private void configure(ExecutionMode mode, TradeMode tradeMode) {
        var strategy = reload(fast);
        strategy.setExecutionMode(mode);
        strategy.setTradeMode(tradeMode);
        strategy.setLeverage(3);
        strategy.setMarginType(MarginType.CROSS);
        h.bean(StrategyRefMapper.class).updateById(strategy);
    }

    private void assertFromStrategy(PositionSide side) {
        Position p = fastPosition();
        assertEquals(side, p.getSide());
        assertEquals(3, p.getLeverage());
        assertEquals(MarginType.CROSS, p.getMarginType());
    }

    @ParameterizedTest
    @CsvSource({"PAPER,BUY,LONG", "PAPER,SELL,SHORT", "LIVE,BUY,LONG", "LIVE,SELL,SHORT"})
    void openedPositionCarriesStrategyLeverage(ExecutionMode mode, SignalType type, PositionSide side) {
        configure(mode, TradeMode.AUTO);
        signal(fast, type);
        assertFromStrategy(side);
    }

    @Test
    void manuallyConfirmedPaperPositionCarriesStrategyLeverage() {
        configure(ExecutionMode.PAPER, TradeMode.MANUAL);
        buy();
        Long orderId = h.bean(OrderMapper.class).selectList(null).get(0).getId();
        trades().confirmOrder(orderId, null);   // 与页面接口一致：不传策略
        assertFromStrategy(PositionSide.LONG);
    }
}
