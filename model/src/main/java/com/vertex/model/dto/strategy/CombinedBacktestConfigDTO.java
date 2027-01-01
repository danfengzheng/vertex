package com.vertex.model.dto.strategy;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * 快慢两腿合并回测配置。
 * <p>
 * 快腿使用现有策略（strategyId）及其 5 分钟信号，仓位比例/手续费率/滑点不传时沿用策略配置；
 * 慢腿使用下面的仓位比例、杠杆、手续费、滑点和止损参数。两腿共用同一份初始资金与总权益。
 * </p>
 */
@Data
public class CombinedBacktestConfigDTO implements Serializable {

    /** 快腿策略 ID */
    @NotNull(message = "策略ID不能为空")
    private Long strategyId;

    /** 交易所，默认 binance，须与快腿策略一致 */
    private String exchange = "binance";

    @NotBlank(message = "交易对不能为空")
    private String symbol;

    @NotNull(message = "开始时间不能为空")
    private Long startTime;

    @NotNull(message = "结束时间不能为空")
    private Long endTime;

    /** 共用初始资金，默认 10000 USDT */
    @DecimalMin(value = "0", inclusive = false, message = "初始资金必须大于 0")
    private BigDecimal initialCapital = new BigDecimal("10000");

    /** 快腿仓位比例覆盖，不传则取策略配置 */
    @DecimalMin(value = "0", message = "快腿仓位比例不能小于 0")
    @DecimalMax(value = "1", message = "快腿仓位比例不能大于 1")
    private BigDecimal fastPositionRatio;

    /** 快腿手续费率覆盖，不传则取策略配置 */
    @DecimalMin(value = "0", message = "快腿手续费率不能小于 0")
    @DecimalMax(value = "1", message = "快腿手续费率不能大于 1")
    private BigDecimal fastFeeRate;

    /** 快腿滑点覆盖，不传默认 0.0002 */
    @DecimalMin(value = "0", message = "快腿滑点不能小于 0")
    @DecimalMax(value = "1", message = "快腿滑点不能大于 1")
    private BigDecimal fastSlippageRate;

    /** 快腿止盈按挂单回测，含义同 {@link BacktestConfigDTO#getTpMaker()} */
    private Boolean tpMaker;

    /** 快腿挂单手续费率 0～0.01 */
    private BigDecimal makerFeeRate;

    /** 慢腿仓位比例 0～1 */
    @NotNull(message = "慢腿仓位比例不能为空")
    @DecimalMin(value = "0", message = "慢腿仓位比例不能小于 0")
    @DecimalMax(value = "1", message = "慢腿仓位比例不能大于 1")
    private BigDecimal positionRatio;

    /** 慢腿杠杆 >= 1 */
    @NotNull(message = "慢腿杠杆不能为空")
    @Min(value = 1, message = "慢腿杠杆必须大于等于 1")
    private Integer leverage;

    /** 慢腿手续费率，默认 0.0005 */
    @DecimalMin(value = "0", message = "慢腿手续费率不能小于 0")
    @DecimalMax(value = "1", message = "慢腿手续费率不能大于 1")
    private BigDecimal feeRate = new BigDecimal("0.0005");

    /** 慢腿滑点率，默认 0.0002 */
    @DecimalMin(value = "0", message = "慢腿滑点不能小于 0")
    @DecimalMax(value = "1", message = "慢腿滑点不能大于 1")
    private BigDecimal slippageRate = new BigDecimal("0.0002");

    /** 慢腿止损比例，可空或 0 表示关闭；最大 0.5 */
    @DecimalMin(value = "0", message = "慢腿止损比例不能小于 0")
    @DecimalMax(value = "0.5", message = "慢腿止损比例不能大于 0.5")
    private BigDecimal stopLossRatio;
}
