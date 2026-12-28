package com.vertex.service.strategy.service.impl;

import org.junit.jupiter.api.Test;

/** 只用修复前就有的接口，拿到修复前的代码上会失败 */
class TargetStopUpdateRegressionTest extends TargetStopUpdateTestBase {

    @Test
    void changingTheRatioMovesTheOpenPositionStop() {
        submit(1, 2);
        service.update(edit(SLOW, "5"));
        assertNum("2821.5", position().getStopLoss());
        service.update(edit(SLOW, "12"));
        assertNum("2613.6", position().getStopLoss());
    }

    @Test
    void ratioThatWouldCloseAtOnceIsNotSavedWithoutConfirmation() {
        submit(1, 2);
        h.spotPrice = new java.math.BigDecimal("2800");
        service.update(edit(SLOW, "5"));   // 新止损 2821.5 ≥ 现价 2800
        assertNum("8", storedPct());
        assertNum("2732.4", position().getStopLoss());
    }
}
