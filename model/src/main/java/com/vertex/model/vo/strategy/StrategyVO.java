package com.vertex.model.vo.strategy;

import com.vertex.model.dto.strategy.StrategyIndicatorConfig;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.CapitalBase;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.MarginType;
import com.vertex.model.entity.trading.PositionSizing;
import com.vertex.model.entity.trading.TradeMode;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 策略 VO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StrategyVO implements Serializable {

    private Long id;
    private String name;
    private String description;
    private String exchange;
    private String symbol;
    private KLineInterval interval;
    /** 策略类型 SIGNAL / TARGET */
    private StrategyType strategyType;
    private List<StrategyIndicatorConfig> indicatorConfigs;
    /** 出场指标配置 */
    private List<StrategyIndicatorConfig> exitIndicatorConfigs;
    /** 最大持仓K线根数，超过后强制平仓，null=不限 */
    private Integer maxHoldingBars;
    private Integer enabled;

    // ─── 交易配置 ───────────────────────────────────
    private Integer autoTrade;
    /** 自动交易最低信号强度门槛（0-100） */
    private Integer minSignalStrength;
    private TradeMode tradeMode;
    private ExecutionMode executionMode;
    private Long accountId;
    private PositionSizing positionSizing;
    /** 资金基数 AVAILABLE/EQUITY（仅 LIVE + PERCENT 生效） */
    private CapitalBase capitalBase;
    private BigDecimal tradeQuantity;
    private BigDecimal positionRatio;
    private BigDecimal initialCapital;
    private BigDecimal stopLossPct;
    private BigDecimal takeProfitPct;
    private BigDecimal feeRate;

    // ─── 合约配置 ───────────────────────────────────
    private Integer leverage;
    private MarginType marginType;

    // ─── 止损止盈配置 ────────────────────────────────
    /** ATR 止损倍数（如 2.0），设置后优先于固定止损百分比 */
    private BigDecimal atrStopMultiplier;
    /** ATR 止盈倍数（如 3.0），设置后优先于固定止盈百分比 */
    private BigDecimal atrTakeProfitMultiplier;

    // ─── 分阶段止盈配置（固定 3 档；size1>0 即启用，与单级 TP 互斥） ─────
    private BigDecimal takeProfitPct1;
    private BigDecimal takeProfitSize1;
    private BigDecimal takeProfitPct2;
    private BigDecimal takeProfitSize2;
    private BigDecimal takeProfitPct3;
    private BigDecimal takeProfitSize3;
    /** 触发指定档后将止损上移到入场价（保本退出），取值 1/2/3；0/null=不启用 */
    private Integer moveStopToBreakevenAfterStage;

    // ─── 移动ATR止损配置 ──────────────────────────────
    private BigDecimal initialStopMultiplier;
    private BigDecimal breakevenActivationMultiplier;
    private BigDecimal trailingActivationMultiplier;
    private BigDecimal trailingDistanceMultiplier;

    /** ATR止损专用K线周期（留空则使用策略默认周期） */
    private KLineInterval atrInterval;

    /** 峰值回撤止损百分比（如 5.0 = 5%），从最高价(多)/最低价(空)回撤超过此值时止损，null=不启用 */
    private BigDecimal trailingDropPct;

    /** SuperTrend 动态止损偏移百分比（如 1.0 = 1%），需同时配置 SUPERTREND 指标，null/<=0=不启用 */
    private BigDecimal superTrendSlOffsetPct;

    /** NEUTRAL 信号时反向指标占比 ≥ 该值即平仓（0-1；null=不启用；不算权重、不算 FILTER） */
    private BigDecimal exitOnOppositeVoteRatio;

    /** 止损熔断开关（1=启用，0/null=关闭） */
    private Integer pauseOnStopLoss;

    /** 交易暂停截止时间（UTC），用于前端展示"暂停中"状态，null=未暂停 */
    private LocalDateTime tradingPausedUntil;

    // ─── EMA_TRAIL 动态止损 ─────────────────────────
    /** EMA 周期，默认 21；null=不启用 */
    private Integer emaTrailPeriod;
    /** 取最近 N 根 EMA 极值，默认 20 */
    private Integer emaTrailLookback;
    /** buffer 百分比 */
    private BigDecimal emaTrailBufferPct;
    /** 1=只朝有利方向移动；0=每根 K 线重算允许倒退 */
    private Integer emaTrailingEnabled;

    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    /** 止盈挂单开关 */
    private Boolean tpMakerEnabled;
    private java.math.BigDecimal tpMakerFeeRate;
}
