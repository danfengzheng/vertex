package com.vertex.service.order.live;

import com.vertex.api.config.TradingOverrides;
import com.vertex.model.entity.trading.Order;
import com.vertex.model.entity.trading.OrderStatus;
import com.vertex.model.entity.trading.OrderType;
import com.vertex.service.order.support.Overrides;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 慢腿实盘开关与滑点参数的热切换 */
class TradingConfigTargetAndSlippageTest extends SignalTestBase {

    @Test
    void targetLiveSwitchAppliesWithoutRestart() {
        h.overrides = Overrides.targetLive(false);
        submit(1, 2);
        assertEquals(0, orders().size());
        h.overrides = TradingOverrides.UNKNOWN;
        submit(1, 2);
        assertEquals(0, orders().size(), "设置未知时按关处理");
        h.overrides = Overrides.targetLive(true);
        submit(1, 2);
        assertEquals(1, orders().size());
        h.overrides = Overrides.targetLive(false);
        submit(2, 4);
        assertEquals(1, orders().size());
    }

    private Order lastBuy(String max, String limit, double signalPrice) {
        h.enableSlippage();
        if (max != null) h.overrides = Overrides.slippage(max, limit);
        com.vertex.model.entity.strategy.Signal signal = new com.vertex.model.entity.strategy.Signal();
        signal.setStrategyId(FAST);
        signal.setSignalType(com.vertex.model.entity.strategy.SignalType.BUY);
        signal.setExchange("binance");
        signal.setSymbol("ETHUSDT");
        signal.setPrice(java.math.BigDecimal.valueOf(signalPrice));
        trades().executeSignal(reload(fast), signal);
        return lastOrder();
    }

    /** 现价 3000、信号价 2950，偏差约 1.69%：yaml 默认 1% 拒绝 */
    @Test
    void yamlSlippageAppliesWhenNothingIsSaved() {
        assertEquals(OrderStatus.REJECTED, lastBuy(null, null, 2950).getStatus());
    }

    @Test
    void savedSlippageAndLimitPriceAreUsed() {
        Order order = lastBuy("2", "1", 2950);
        assertNotEquals(OrderStatus.REJECTED, order.getStatus());
        assertEquals(OrderType.LIMIT, order.getOrderType());
        assertEquals(0, new java.math.BigDecimal("3030").compareTo(order.getPrice()), order.getPrice().toString());
    }
}
