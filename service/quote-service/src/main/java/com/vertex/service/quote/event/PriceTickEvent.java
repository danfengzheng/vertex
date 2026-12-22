package com.vertex.service.quote.event;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;

import java.math.BigDecimal;

/**
 * 实时价格事件：每次 WS 行情推送（含未收盘 K 线）都会发布，供实时止损使用。
 * <p>
 * 与 {@link KLineEvent} 的区别：KLineEvent 只在 K 线收盘时发布，驱动策略计算。
 * 本事件在行情 IO 线程上同步派发，监听方必须立即返回，不得做 DB / 网络操作。
 * </p>
 *
 * @param interval K 线周期；逐笔成交来源为 null，此时 openTime / high / low 无意义
 * @param high     该根 K 线开盘至今的最高价（不是本次推送区间的最高价）
 * @param low      该根 K 线开盘至今的最低价
 */
public record PriceTickEvent(String exchange, String symbol, KLineInterval interval, long openTime,
                             BigDecimal price, BigDecimal high, BigDecimal low) {

    public static PriceTickEvent ofKLine(KLine k) {
        return new PriceTickEvent(k.getExchange(), k.getSymbol(), k.getInterval(), k.getOpenTime(),
                k.getClose(), k.getHigh(), k.getLow());
    }

    public static PriceTickEvent ofTrade(String exchange, String symbol, BigDecimal price) {
        return new PriceTickEvent(exchange, symbol, null, 0L, price, price, price);
    }
}
