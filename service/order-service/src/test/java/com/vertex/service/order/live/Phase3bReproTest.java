package com.vertex.service.order.live;

import com.vertex.service.order.support.FakeBinance.Kind;
import com.vertex.service.order.support.SimulatedCrash;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 第 3B 期两个问题的最小复现。只用改动前就有的接口，可直接在 d2813af 上运行 */
class Phase3bReproTest extends SignalTestBase {

    @Test
    void openThatFilledButTimedOutIsNotLost() {
        fake.next(Kind.TIMEOUT_FILLED);
        buy();
        h.ageOrders();
        poll();
        assertTrue(fake.longQty().signum() > 0);
        assertQty(fake.longQty().toPlainString(), fastLocal());
        assertNotNull(fastPosition().getStopLoss());
    }

    @Test
    void closeInterruptedAfterFillDoesNotLeaveLocalAboveExchange() {
        buy();
        fake.beforeHandle = c -> {
            if (c.path().endsWith("/userTrades")) throw new SimulatedCrash("userTrades");
        };
        assertThrows(SimulatedCrash.class, () -> trades().executeClose(fastPosition()));
        h.restart();
        h.ageOrders();
        poll();
        assertEquals(0, fake.longQty().signum());
        assertQty("0", fastLocal());
    }
}
