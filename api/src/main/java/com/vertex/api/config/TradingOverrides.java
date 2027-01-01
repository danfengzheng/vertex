package com.vertex.api.config;

import java.math.BigDecimal;

/**
 * 交易设置表里当前生效的覆盖值（不可变快照）。字段为 null 表示表里没有，由使用方取自己的 yaml 值。
 * <p>一次判断内多次用到时，应只取一次快照。</p>
 *
 * @param gatesUnknown      启动后从未加载成功（且不是缺表）：两个实盘开关按关处理，但不能据此撤掉已有挂单
 * @param realtimeStopEpoch 实时止损开关每变化一次加一，监控据此丢弃变化之前的行情
 */
public record TradingOverrides(Boolean tpMakerLive, Boolean targetLive, Boolean realtimeStop,
                               BigDecimal realtimeTpMaxPullbackPct, BigDecimal maxSlippagePct,
                               BigDecimal limitPricePct, Long minEvalIntervalMs,
                               String telegramBotToken, String telegramChatId,
                               boolean gatesUnknown, long realtimeStopEpoch) {

    /** 全部使用 yaml（表不存在，或没有部署交易设置模块） */
    public static final TradingOverrides NONE =
            new TradingOverrides(null, null, null, null, null, null, null, null, null, false, 0);

    /** 尚未加载成功 */
    public static final TradingOverrides UNKNOWN =
            new TradingOverrides(null, null, null, null, null, null, null, null, null, true, 0);

    /** 是否允许新挂止盈单 */
    public boolean tpMakerLive(boolean yaml) {
        return !gatesUnknown && pick(tpMakerLive, yaml);
    }

    /** 确知止盈挂单开关是关的：只有这时才能因为开关撤单 */
    public boolean tpMakerLiveKnownOff(boolean yaml) {
        return !gatesUnknown && !pick(tpMakerLive, yaml);
    }

    public boolean targetLive(boolean yaml) {
        return !gatesUnknown && pick(targetLive, yaml);
    }

    public boolean realtimeStop(boolean yaml) {
        return pick(realtimeStop, yaml);
    }

    public BigDecimal realtimeTpMaxPullbackPct(BigDecimal yaml) {
        return pick(realtimeTpMaxPullbackPct, yaml);
    }

    public BigDecimal maxSlippagePct(BigDecimal yaml) {
        return pick(maxSlippagePct, yaml);
    }

    public BigDecimal limitPricePct(BigDecimal yaml) {
        return pick(limitPricePct, yaml);
    }

    public long minEvalIntervalMs(long yaml) {
        return pick(minEvalIntervalMs, yaml);
    }

    public String botToken(String yaml) {
        return pick(telegramBotToken, yaml);
    }

    public String chatId(String yaml) {
        return pick(telegramChatId, yaml);
    }

    private static <T> T pick(T override, T yaml) {
        return override != null ? override : yaml;
    }

    /** 不输出密钥 */
    @Override
    public String toString() {
        return "TradingOverrides[tpMakerLive=" + tpMakerLive + ", targetLive=" + targetLive
                + ", realtimeStop=" + realtimeStop + ", gatesUnknown=" + gatesUnknown + "]";
    }
}
