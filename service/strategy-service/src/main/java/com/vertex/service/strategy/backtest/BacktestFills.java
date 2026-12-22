package com.vertex.service.strategy.backtest;

import com.vertex.model.entity.quote.KLine;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.util.NavigableMap;

/**
 * 回测成交价与资金费。
 * <p>
 * 与实盘一致：信号和止损止盈触发看现货，成交按合约。成交价 = 现货触发价 + 当根 K 线的
 * 合约/现货价差，再向不利方向加滑点。没有合约数据时价差为 0。
 * </p>
 */
final class BacktestFills {

    private final BigDecimal slippage;
    private final Map<Long, BigDecimal> futuresCloses;
    private final NavigableMap<Long, BigDecimal> fundingRates;
    private final long intervalMillis;
    private BigDecimal basis = BigDecimal.ZERO;

    BacktestFills(BigDecimal slippage, Map<Long, BigDecimal> futuresCloses,
                  NavigableMap<Long, BigDecimal> fundingRates, long intervalMillis) {
        this.slippage = slippage;
        this.futuresCloses = futuresCloses;
        this.fundingRates = fundingRates;
        this.intervalMillis = intervalMillis;
    }

    /** 切换到当前 K 线；缺少合约价时沿用上一根的价差 */
    void advance(KLine kline) {
        BigDecimal futures = futuresCloses.get(kline.getOpenTime());
        if (futures != null) basis = futures.subtract(kline.getClose());
    }

    BigDecimal mark(BigDecimal spotPrice) {
        return spotPrice.add(basis);
    }

    BigDecimal entry(BigDecimal spotPrice, boolean isShort) {
        return fill(spotPrice, !isShort);
    }

    BigDecimal exit(BigDecimal spotPrice, boolean isShort) {
        return fill(spotPrice, isShort);
    }

    /** 开盘已越过止损价时按开盘价成交 */
    static BigDecimal stopWithGap(BigDecimal stop, KLine kline, boolean isShort) {
        BigDecimal open = kline.getOpen();
        if (open == null) return stop;
        return isShort ? stop.max(open) : stop.min(open);
    }

    /**
     * 当根 K 线内应付的资金费（负数为收入）。
     *
     * @param entryBarOpen 开仓信号所在 K 线的开盘时间；成交在其收盘时刻，恰好在该时刻的结算不计
     */
    BigDecimal funding(KLine kline, long entryBarOpen, BigDecimal quantity, boolean isShort) {
        BigDecimal total = BigDecimal.ZERO;
        if (fundingRates.isEmpty()) return total;
        long open = kline.getOpenTime();
        BigDecimal notional = quantity.multiply(mark(kline.getOpen() != null ? kline.getOpen() : kline.getClose()));
        for (Map.Entry<Long, BigDecimal> e : fundingRates.subMap(open, true, open + intervalMillis, false).entrySet()) {
            if (e.getKey() == entryBarOpen + intervalMillis) continue;
            total = total.add(notional.multiply(e.getValue()));
        }
        return isShort ? total.negate() : total;
    }

    private BigDecimal fill(BigDecimal spotPrice, boolean buy) {
        BigDecimal factor = buy ? BigDecimal.ONE.add(slippage) : BigDecimal.ONE.subtract(slippage);
        return mark(spotPrice).multiply(factor).setScale(8, RoundingMode.HALF_UP);
    }
}
