package com.vertex.service.order.live;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** 设置保证金模式返回 -4047（有挂单）/ -4048（有持仓）时，以交易所当前模式为准 */
class MarginTypeFallbackTest extends SignalTestBase {

    @ParameterizedTest
    @ValueSource(ints = {-4047, -4048})
    void signalOpensWhenCurrentModeAlreadyMatches(int code) {
        fake.marginTypeErrorCode = code;
        buy();
        assertNotNull(open(FAST));
        assertEquals(1, fake.orderPosts().size());
        assertEquals(1, fake.callsTo("/positionRisk").size());
    }

    @ParameterizedTest
    @ValueSource(ints = {-4047, -4048})
    void targetOpensWhenCurrentModeAlreadyMatches(int code) {
        fake.marginTypeErrorCode = code;
        submit(1, 3);
        assertThreeWay("1.273", 3);
    }

    /** 当前全仓 / 只有一腿是全仓 / 没有该字段 / 查询失败 */
    @ParameterizedTest
    @CsvSource({"cross,,false", "isolated,cross,false", ",,false", "isolated,,true"})
    void signalDoesNotOpenWhenModeIsNotConfirmed(String mode, String shortMode, boolean queryFails) {
        unconfirmed(mode, shortMode, queryFails);
        buy();
        assertTrue(fake.orderPosts().isEmpty());
        assertNull(open(FAST));
    }

    @ParameterizedTest
    @CsvSource({"cross,,false", "isolated,,true"})
    void targetDoesNotOpenWhenModeIsNotConfirmed(String mode, String shortMode, boolean queryFails) {
        unconfirmed(mode, shortMode, queryFails);
        submit(1, 3);
        assertTrue(fake.orderPosts().isEmpty());
        assertNull(open(SLOW));
    }

    @Test
    void noExtraQueryWhenMarginTypeIsAccepted() {
        buy();
        assertTrue(fake.callsTo("/positionRisk").isEmpty());
    }

    private void unconfirmed(String mode, String shortMode, boolean queryFails) {
        fake.marginTypeErrorCode = -4048;
        fake.positionMarginType = mode;
        fake.shortMarginType = shortMode;
        fake.positionRiskFails = queryFails;
    }
}
