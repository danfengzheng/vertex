package com.vertex.service.order.support;

import com.vertex.api.config.TradingOverrides;

import java.math.BigDecimal;

/** 测试用：构造只改了某几项的设置快照 */
public final class Overrides {

    private Overrides() {
    }

    public static TradingOverrides tpMaker(boolean on) {
        return new TradingOverrides(on, null, null, null, null, null, null, null, null, false, 0);
    }

    public static TradingOverrides targetLive(boolean on) {
        return new TradingOverrides(null, on, null, null, null, null, null, null, null, false, 0);
    }

    public static TradingOverrides realtime(boolean on, long epoch) {
        return new TradingOverrides(null, null, on, null, null, null, null, null, null, false, epoch);
    }

    public static TradingOverrides pullback(String pct) {
        return new TradingOverrides(null, null, null, new BigDecimal(pct), null, null, null, null, null, false, 0);
    }

    public static TradingOverrides slippage(String max, String limit) {
        return new TradingOverrides(null, null, null, null, new BigDecimal(max), new BigDecimal(limit),
                null, null, null, false, 0);
    }

    public static TradingOverrides telegram(String token, String chatId) {
        return new TradingOverrides(null, null, null, null, null, null, null, token, chatId, false, 0);
    }
}
