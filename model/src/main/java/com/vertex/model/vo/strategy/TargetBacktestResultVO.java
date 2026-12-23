package com.vertex.model.vo.strategy;

import lombok.Builder;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.List;

/**
 * 慢腿（4h 通道档位）回测结果。
 */
@Data
@Builder
public class TargetBacktestResultVO implements Serializable {

    private String exchange;
    private String symbol;
    private Long startTime;
    private Long endTime;

    private BigDecimal initialCapital;
    private BigDecimal finalCapital;
    private BigDecimal totalProfit;

    /** 收益率 (%) */
    private BigDecimal returnRate;
    /** 最大回撤 (%) */
    private BigDecimal maxDrawdown;
    /** 年化收益率 (%)，按 365 天年复利计算 */
    private BigDecimal annualizedReturn;

    /** 目标档位变化调仓次数（含起始建仓，不含止损与结束平仓） */
    private Integer rebalanceCount;
    /** 止损次数 */
    private Integer stopLossCount;

    /** 手续费合计 */
    private BigDecimal totalFee;
    /** 资金费合计，正数为支出 */
    private BigDecimal totalFunding;

    /** 成交价来源：FUTURES / SPOT_FALLBACK */
    private String priceSource;
    /** 5m 区间内部短缺口补齐的 K 线根数（使用上一根收盘价，成交量 0） */
    private Integer filledBars;

    private BigDecimal positionRatio;
    private Integer leverage;
    private BigDecimal feeRate;
    private BigDecimal slippageRate;
    private BigDecimal stopLossRatio;

    /** 逐笔调仓/平仓记录 */
    private List<RebalanceRecord> rebalances;
    /** 逐日权益（UTC 日终，最后一条为结束清算后的权益） */
    private List<BacktestResultVO.EquityPoint> dailyEquity;

    @Data
    @Builder
    public static class RebalanceRecord implements Serializable {
        /** 成交时间（UTC 毫秒） */
        private Long time;
        /** INITIAL | REBALANCE | STOP_LOSS | END_OF_BACKTEST */
        private String reason;
        /** 调仓前已执行档数 */
        private Integer fromLevel;
        /** 调仓后目标档数 */
        private Integer toLevel;
        /** 签名数量变化：正数为加仓/买入，负数为减仓/卖出 */
        private BigDecimal quantity;
        /** 成交后的持仓数量 */
        private BigDecimal positionAfter;
        /** 成交价 */
        private BigDecimal price;
        /** 成交后总权益（按成交价 Mark） */
        private BigDecimal equityAfter;
    }
}
