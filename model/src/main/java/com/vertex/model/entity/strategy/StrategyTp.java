package com.vertex.model.entity.strategy;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 策略的止盈挂单开关。放在单独的表里：没执行 V57 时策略、持仓查询不受影响。
 */
@Data
@TableName("stg_strategy_tp")
public class StrategyTp {

    @TableId(type = IdType.INPUT)
    private Long strategyId;
    private Integer enabled;
    private BigDecimal makerFeeRate;
    /** 开关打开的时间（毫秒）；此后新开的持仓才挂单 */
    private Long enabledAtMs;
    private LocalDateTime updateTime;
}
