package com.vertex.service.order.live;

import com.vertex.model.entity.strategy.Signal;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.Position;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.support.LiveHarness;

import java.math.BigDecimal;

/** 快腿（SIGNAL）实盘：PERCENT 26%、2 倍、可用 10000、价格 3000，开仓数量见各测试 */
abstract class SignalTestBase extends LiveTestBase {

    static final long FAST = 8L;
    Strategy fast;

    @org.junit.jupiter.api.BeforeEach
    void addFast() {
        fast = insertFast(FAST);
    }

    Strategy insertFast(long id) {
        Strategy s = LiveHarness.liveTarget(id);
        s.setName("fast-" + id);
        s.setStrategyType(StrategyType.SIGNAL);
        return h.insert(s);
    }

    /** 随机测试换一套环境后重新建快腿 */
    void resetFast() {
        stopHarness();
        startHarness();
        fast = insertFast(FAST);
    }

    Strategy reload(Strategy s) {
        return h.bean(StrategyRefMapper.class).selectById(s.getId());
    }

    void signal(Strategy strategy, SignalType type) {
        Signal signal = new Signal();
        signal.setStrategyId(strategy.getId());
        signal.setSignalType(type);
        signal.setExchange("binance");
        signal.setSymbol("ETHUSDT");
        signal.setPrice(fake.price);
        trades().executeSignal(reload(strategy), signal);
    }

    void buy() {
        signal(fast, SignalType.BUY);
    }

    void sell() {
        signal(fast, SignalType.SELL);
    }

    Position fastPosition() {
        return open(FAST);
    }

    BigDecimal fastLocal() {
        Position p = fastPosition();
        if (p == null) return BigDecimal.ZERO;
        return p.getSide() == com.vertex.model.entity.trading.PositionSide.SHORT
                ? p.getQuantity().negate() : p.getQuantity();
    }

    BigDecimal exchangeNet() {
        return fake.longQty().subtract(fake.shortQty());
    }

    static boolean same(BigDecimal a, BigDecimal b) {
        return a.compareTo(b) == 0;
    }
}
