package com.vertex.model.vo.strategy;

import lombok.Builder;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.List;

/**
 * 快慢两腿共用总权益的合并回测结果。
 */
@Data
@Builder
public class CombinedBacktestResultVO implements Serializable {

    private String exchange;
    private String symbol;
    private Long strategyId;
    private String strategyName;
    private Long startTime;
    private Long endTime;

    private BigDecimal initialCapital;
    private BigDecimal finalCapital;
    private BigDecimal totalProfit;

    /** 合并收益率 (%) */
    private BigDecimal returnRate;
    /** 合并最大回撤 (%) */
    private BigDecimal maxDrawdown;
    /** 合并年化收益率 (%)，按 365 天年复利计算 */
    private BigDecimal annualizedReturn;

    /** 两腿手续费合计 */
    private BigDecimal totalFee;
    /** 两腿资金费合计，正数为支出 */
    private BigDecimal totalFunding;

    /** 快腿净盈亏（含手续费、资金费） */
    private BigDecimal fastProfit;
    private BigDecimal fastFee;
    private BigDecimal fastFunding;
    private Integer fastTradeCount;

    /** 慢腿净盈亏（含手续费、资金费） */
    private BigDecimal slowProfit;
    private BigDecimal slowFee;
    private BigDecimal slowFunding;
    private Integer slowRebalanceCount;
    private Integer slowStopLossCount;

    /** 合并成交价来源：任一腿退回现货价则为 SPOT_FALLBACK */
    private String priceSource;
    /** 5m 区间内部短缺口补齐的 K 线根数（使用上一根收盘价，成交量 0） */
    private Integer filledBars;

    private BigDecimal fastPositionRatio;
    private Integer fastLeverage;
    private BigDecimal fastFeeRate;

    /** 快腿按止盈挂单回测时为 true；含义同 {@link BacktestResultVO} 的同名字段 */
    private Boolean tpMaker;
    private BigDecimal makerFeeRate;
    private Integer tpMakerFills;
    private String tpMakerNote;

    private BigDecimal slowPositionRatio;
    private Integer slowLeverage;
    private BigDecimal slowFeeRate;
    private BigDecimal slowStopLossRatio;

    /** 慢腿逐笔调仓/平仓记录（equityAfter 为合并总权益） */
    private List<TargetBacktestResultVO.RebalanceRecord> slowRebalances;
    /** 两腿合并逐日权益（UTC 日终，最后一条为结束清算后的权益） */
    private List<BacktestResultVO.EquityPoint> dailyEquity;
}
