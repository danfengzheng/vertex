package com.vertex.service.order.live;

import com.vertex.model.entity.strategy.Signal;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.PositionSizing;
import com.vertex.service.order.support.LiveHarness;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

/** 同账户同交易对两条腿：快腿（SIGNAL）与慢腿（TARGET）互不影响 */
class LiveTargetTwoLegsTest extends LiveTestBase {

    static final long FAST = 8L;
    Strategy fast;

    @BeforeEach
    void addFastLeg() {
        fast = LiveHarness.liveTarget(FAST);
        fast.setName("fast");
        fast.setStrategyType(StrategyType.SIGNAL);
        fast.setPositionSizing(PositionSizing.FIXED);
        fast.setTradeQuantity(qty("0.5"));
        fast.setStopLossPct(null);
        h.insert(fast);
    }

    private void signal(SignalType type) {
        Signal signal = new Signal();
        signal.setStrategyId(FAST);
        signal.setSignalType(type);
        signal.setExchange("binance");
        signal.setSymbol("ETHUSDT");
        trades().executeSignal(fast, signal);
    }

    private void assertFast(BigDecimal remote, String quantity) {
        assertQty(quantity, remote);
        assertQty(quantity, local(FAST));
    }

    @Test
    void fastShortAndSlowLongDoNotTouchEachOther() {
        signal(SignalType.SELL);
        assertFast(fake.shortQty(), "0.5");

        submit(1, 3);
        assertThreeWay("1.273", 3);
        assertFast(fake.shortQty(), "0.5");
        submit(2, 4);
        assertFast(fake.shortQty(), "0.5");
        submit(3, 2);
        assertFast(fake.shortQty(), "0.5");
        trades().executeStopLossClose(open(SLOW));
        assertQty("0", local(SLOW));
        assertQty("0", fake.longQty());
        assertFast(fake.shortQty(), "0.5");

        submit(4, 0);
        submit(5, 3);
        trades().executeStopLossClose(open(FAST));
        assertFast(fake.shortQty(), "0");
        assertThreeWay("1.273", 3);
    }

    @Test
    void twoLongsOnOneExchangeLegCloseIndependently() {
        signal(SignalType.BUY);
        submit(1, 3);
        assertQty("1.773", fake.longQty());

        submit(2, 0);
        assertQty("0.5", fake.longQty());
        assertQty("0.5", local(FAST));
        assertQty("0", local(SLOW));

        submit(3, 3);
        trades().executeClose(open(FAST));
        assertQty("1.273", fake.longQty());
        assertThreeWay("1.273", 3);
    }

    @Test
    void oppositeLegDoesNotBlockDetectingAnExternalClose() {
        signal(SignalType.SELL);
        submit(1, 3);
        fake.setLeg("ETHUSDT", "LONG", BigDecimal.ZERO);
        trades().executeClose(open(SLOW));
        assertQty("0", local(SLOW));
        assertFast(fake.shortQty(), "0.5");
    }

    @Test
    void sameSideLegStillBlocksAssumingAnExternalClose() {
        signal(SignalType.BUY);
        submit(1, 3);
        fake.setLeg("ETHUSDT", "LONG", BigDecimal.ZERO);
        trades().executeClose(open(SLOW));
        assertQty("1.273", local(SLOW));
    }
}
