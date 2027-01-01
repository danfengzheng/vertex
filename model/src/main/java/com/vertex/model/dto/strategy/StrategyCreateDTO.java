package com.vertex.model.dto.strategy;

import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.CapitalBase;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.MarginType;
import com.vertex.model.entity.trading.PositionSizing;
import com.vertex.model.entity.trading.TradeMode;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 策略创建参数
 */
@Data
public class StrategyCreateDTO {

    @NotBlank(message = "策略名称不能为空")
    private String name;

    private String description;

    @NotBlank(message = "交易所不能为空")
    private String exchange;

    @NotBlank(message = "交易对不能为空")
    private String symbol;

    @NotNull(message = "K线周期不能为空")
    private KLineInterval interval;

    /** 策略类型 SIGNAL / TARGET，不传按 SIGNAL */
    private StrategyType strategyType;

    /**
     * 指标配置。SIGNAL 策略必填（由 StrategyServiceImpl 校验，报“指标配置不能为空”）；
     * TARGET 策略不使用指标，存 []。
     */
    private List<StrategyIndicatorConfig> indicatorConfigs;

    /** 出场指标配置（可选，为空则仅使用止损止盈方式平仓） */
    private List<StrategyIndicatorConfig> exitIndicatorConfigs;

    /** 最大持仓K线根数，超过后强制平仓（可选，null=不限） */
    private Integer maxHoldingBars;

    // ─── 交易配置（可选） ───────────────────────────
    /** 是否开启自动交易 */
    private Integer autoTrade;
    /** 自动交易最低信号强度门槛（0-100） */
    private Integer minSignalStrength;
    /** 交易模式 AUTO/MANUAL */
    private TradeMode tradeMode;
    /** 执行模式 LIVE/PAPER */
    private ExecutionMode executionMode;
    /** 关联交易账户ID */
    private Long accountId;
    /** 仓位计算模式 FIXED/PERCENT */
    private PositionSizing positionSizing;
    /** 资金基数 AVAILABLE/EQUITY（仅 LIVE + PERCENT 生效，默认 AVAILABLE） */
    private CapitalBase capitalBase;
    /** 每次交易数量（FIXED 模式） */
    private BigDecimal tradeQuantity;
    /** 仓位比例 0-1（PERCENT 模式，默认 1.0 = 全仓） */
    private BigDecimal positionRatio;
    /** 模拟初始资金（PERCENT + PAPER 模式） */
    private BigDecimal initialCapital;
    /** 止损百分比 */
    private BigDecimal stopLossPct;
    /** 止盈百分比 */
    private BigDecimal takeProfitPct;
    /** 手续费率 */
    private BigDecimal feeRate;

    // ─── 合约配置（可选） ───────────────────────────
    /** 杠杆倍数（合约账户生效，1-125） */
    private Integer leverage;
    /** 保证金模式 ISOLATED/CROSS */
    private MarginType marginType;

    // ─── 止损止盈配置（可选） ─────────────────────────
    /** ATR 止损倍数（如 2.0），设置后优先于固定止损百分比 */
    private BigDecimal atrStopMultiplier;
    /** ATR 止盈倍数（如 3.0），设置后优先于固定止盈百分比 */
    private BigDecimal atrTakeProfitMultiplier;

    // ─── 分阶段止盈（固定3档；size1>0 即启用，启用后与 takeProfitPct/atrTakeProfitMultiplier 互斥） ──
    /** 第 1 档触发价百分比（相对入场价；多 +X% / 空 -X%）。size1>0 时必填 */
    private BigDecimal takeProfitPct1;
    /** 第 1 档平仓比例（0-100）。>0 即启用分阶段 */
    private BigDecimal takeProfitSize1;
    /** 第 2 档触发价百分比（可选，null/0=不启用该档） */
    private BigDecimal takeProfitPct2;
    /** 第 2 档平仓比例（可选） */
    private BigDecimal takeProfitSize2;
    /** 第 3 档触发价百分比（可选） */
    private BigDecimal takeProfitPct3;
    /** 第 3 档平仓比例（可选） */
    private BigDecimal takeProfitSize3;
    /** 触发指定档后将止损上移到入场价（保本退出）：取值 1/2/3；0/null=不启用 */
    private Integer moveStopToBreakevenAfterStage;

    // ─── 移动ATR止损配置（四参数联动） ────────────────────
    /** 阶段1：初始止损倍数（如 3.5） */
    private BigDecimal initialStopMultiplier;
    /** 阶段2：激活保本的ATR距离倍数（如 1.8） */
    private BigDecimal breakevenActivationMultiplier;
    /** 阶段3：激活追踪的ATR距离倍数（如 2.5） */
    private BigDecimal trailingActivationMultiplier;
    /** 阶段4：追踪距离倍数（如 2.0） */
    private BigDecimal trailingDistanceMultiplier;

    /** ATR止损专用K线周期（留空则使用策略默认周期） */
    private KLineInterval atrInterval;

    /** 峰值回撤止损百分比（如 5.0 = 5%），从最高价(多)/最低价(空)回撤超过此值时止损，null=不启用 */
    private BigDecimal trailingDropPct;

    /** SuperTrend 动态止损偏移百分比（如 1.0 = 1%），null/<=0=不启用 */
    private BigDecimal superTrendSlOffsetPct;

    /** NEUTRAL 信号时反向指标占比 ≥ 该值即平仓（0-1；null=不启用；不算权重、不算 FILTER） */
    private BigDecimal exitOnOppositeVoteRatio;

    /** 止损熔断开关（true=启用），止损触发且亏损时暂停开仓 24 小时 */
    private Boolean pauseOnStopLoss;

    // ─── EMA_TRAIL 动态止损（4 参数，任一非空即启用）─────────
    /** EMA 周期，默认 21 */
    private Integer emaTrailPeriod;
    /** 取最近 N 根 EMA 极值 */
    private Integer emaTrailLookback;
    /** buffer 百分比 */
    private BigDecimal emaTrailBufferPct;
    /** trailing 是否只朝有利方向 */
    private Integer emaTrailingEnabled;

    /** 合约实盘：把固定止盈改成挂单（只做 maker）。null=不修改（新建时即关闭） */
    private Boolean tpMakerEnabled;
    /** 挂单费率，仅在取不到成交明细时用于估算；null=不修改（默认 0.0002） */
    private java.math.BigDecimal tpMakerFeeRate;
}
