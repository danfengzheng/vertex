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
 * 慢腿（4h 通道档位）回测配置。
 * 时间戳均为 UTC 毫秒；startTime 必须对齐 4h，endTime 为开区间上界。
 */
@Data
public class TargetBacktestConfigDTO implements Serializable {

    /** 交易所，默认 binance */
    private String exchange = "binance";

    @NotBlank(message = "交易对不能为空")
    private String symbol;

    @NotNull(message = "开始时间不能为空")
    private Long startTime;

    @NotNull(message = "结束时间不能为空")
    private Long endTime;

    /** 慢腿仓位比例 0～1 */
    @NotNull(message = "仓位比例不能为空")
    @DecimalMin(value = "0", message = "仓位比例不能小于 0")
    @DecimalMax(value = "1", message = "仓位比例不能大于 1")
    private BigDecimal positionRatio;

    /** 杠杆倍数 >= 1 */
    @NotNull(message = "杠杆不能为空")
    @Min(value = 1, message = "杠杆必须大于等于 1")
    private Integer leverage;

    /** 单边手续费率，默认 0.0005 */
    @DecimalMin(value = "0", message = "手续费率不能小于 0")
    @DecimalMax(value = "1", message = "手续费率不能大于 1")
    private BigDecimal feeRate = new BigDecimal("0.0005");

    /** 滑点率，默认 0.0002 */
    @DecimalMin(value = "0", message = "滑点不能小于 0")
    @DecimalMax(value = "1", message = "滑点不能大于 1")
    private BigDecimal slippageRate = new BigDecimal("0.0002");

    /** 止损比例，可空或 0 表示关闭；最大 0.5 */
    @DecimalMin(value = "0", message = "止损比例不能小于 0")
    @DecimalMax(value = "0.5", message = "止损比例不能大于 0.5")
    private BigDecimal stopLossRatio;

    /** 初始资金，默认 10000 USDT */
    @DecimalMin(value = "0", inclusive = false, message = "初始资金必须大于 0")
    private BigDecimal initialCapital = new BigDecimal("10000");

    /** 慢腿回测不支持止盈挂单，传 true 时报错而不是忽略 */
    private Boolean tpMaker;
}
