package com.vertex.service.order.live;

import com.vertex.model.entity.strategy.CapitalBase;
import com.vertex.model.entity.strategy.Signal;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.OrderStatus;
import com.vertex.model.entity.trading.PositionSizing;
import com.vertex.service.order.support.LiveHarness;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/** 资金基数（仅 LIVE + PERCENT）与持仓模式查询对 SIGNAL 的影响 */
class LiveSignalCapitalAndModeTest extends LiveTestBase {

    private Strategy signalStrategy;

    @BeforeEach
    void addSignalStrategy() {
        signalStrategy = LiveHarness.liveTarget(8);
        signalStrategy.setStrategyType(StrategyType.SIGNAL);
        h.insert(signalStrategy);
    }

    private void buy() {
        Signal signal = new Signal();
        signal.setStrategyId(8L);
        signal.setSignalType(SignalType.BUY);
        signal.setExchange("binance");
        signal.setSymbol("ETHUSDT");
        trades().executeSignal(signalStrategy, signal);
    }

    private String sentQuantity(CapitalBase base, String marginBalance, String available) {
        signalStrategy.setCapitalBase(base);
        fake.marginBalance = qty(marginBalance);
        fake.availableBalance = qty(available);
        int before = fake.orderPosts().size();
        buy();
        assertEquals(before + 1, fake.orderPosts().size());
        String quantity = fake.orderPosts().get(before).params().get("quantity");
        trades().executeClose(open(8));
        return quantity;
    }

    @Test
    void availableBaseIsUnchangedAndEquityIgnoresMarginTakenByTheOtherLeg() {
        assertEquals("1.358", sentQuantity(null, "10000", "8000"));
        assertEquals("1.358", sentQuantity(CapitalBase.AVAILABLE, "10000", "8000"));
        assertEquals("1.697", sentQuantity(CapitalBase.EQUITY, "10000", "8000"));
        // 可用余额不足时以可用余额为上限
        assertEquals("0.653", sentQuantity(CapitalBase.EQUITY, "10000", "1000"));
        h.maxTradeCapital = qty("500");
        assertEquals("0.326", sentQuantity(CapitalBase.EQUITY, "10000", "8000"));
    }

    @Test
    void equityQueryFailureSendsNoOrder() {
        signalStrategy.setCapitalBase(CapitalBase.EQUITY);
        fake.accountFails = true;
        buy();
        assertTrue(fake.orderPosts().isEmpty());
        assertTrue(orders().isEmpty());
    }

    @Test
    void fixedSizingAndPaperIgnoreTheCapitalBase() {
        signalStrategy.setCapitalBase(CapitalBase.EQUITY);
        signalStrategy.setPositionSizing(PositionSizing.FIXED);
        signalStrategy.setTradeQuantity(qty("0.2"));
        buy();
        assertTrue(fake.callsTo("/account").isEmpty());
        trades().executeClose(open(8));

        signalStrategy.setPositionSizing(PositionSizing.PERCENT);
        signalStrategy.setExecutionMode(ExecutionMode.PAPER);
        int posts = fake.orderPosts().size();
        buy();
        assertEquals(posts, fake.orderPosts().size());
        assertTrue(fake.callsTo("/account").isEmpty(), "模拟盘不查账户权益");
    }

    @Test
    void capitalBaseColumnDefaultsAndRoundTrips() {
        var mapper = h.bean(com.vertex.service.order.mapper.StrategyRefMapper.class);
        assertEquals(CapitalBase.AVAILABLE, mapper.selectById(8L).getCapitalBase(), "实体为 null 时取数据库默认值");
        Strategy update = mapper.selectById(8L);
        update.setCapitalBase(CapitalBase.EQUITY);
        mapper.updateById(update);
        update.setCapitalBase(null);
        mapper.updateById(update);
        assertEquals(CapitalBase.EQUITY, mapper.selectById(8L).getCapitalBase(), "null 更新不覆盖");
    }

    @Test
    void openIsRefusedWhenPositionModeIsUnknownButCloseStillAttempts() {
        signalStrategy.setPositionSizing(PositionSizing.FIXED);
        signalStrategy.setTradeQuantity(qty("0.2"));
        fake.modeQueryFails = true;
        buy();
        assertTrue(fake.orderPosts().isEmpty(), "开仓不得按猜测的模式发单");
        assertEquals(OrderStatus.REJECTED, lastOrder().getStatus());

        fake.modeQueryFails = false;
        buy();
        assertQty("0.2", fake.longQty());

        // 换一套空缓存的服务：平仓时查询失败按单向尝试（与原来相同），-4061 后重查
        h.restart();
        fake.modeQueryFails = true;
        fake.defaultPlan = com.vertex.service.order.support.FakeBinance.Plan.of(
                com.vertex.service.order.support.FakeBinance.Kind.FILL);
        int before = fake.orderPosts().size();
        trades().executeClose(open(8));
        assertTrue(fake.orderPosts().size() > before);
        assertEquals("true", fake.orderPosts().get(before).params().get("reduceOnly"));
        assertQty("0.2", fake.longQty());

        fake.modeQueryFails = false;
        trades().executeClose(open(8));
        assertQty("0", fake.longQty());
        assertQty("0", local(8));
    }

    @Test
    void stagedTakeProfitBooksTheRealFilledQuantity() {
        signalStrategy.setPositionSizing(PositionSizing.FIXED);
        signalStrategy.setTradeQuantity(qty("1"));
        buy();
        trades().executePartialClose(open(8), qty("0.4"), 1);
        assertTrue(lastOrder().isPartialClose());
        assertQty("0.6", local(8));
        assertQty("0.6", fake.longQty());
    }
}
