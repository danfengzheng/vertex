package com.vertex.model.entity.strategy;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 慢腿目标档位调仓记录（表 stg_target_rebalance）。
 * <p>
 * (strategy_id, bar_time) 唯一：同一根 4h K 线最多调仓一次。
 * 不继承 BaseEntity：时间在代码里显式写入（UTC）。
 * </p>
 */
@Data
@TableName("stg_target_rebalance")
public class TargetRebalance implements Serializable {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long strategyId;

    /** 触发本次调仓的 4h K 线开盘时间（毫秒） */
    private Long barTime;

    /** 原因，目前只有 REBALANCE */
    private String reason;

    /** 调仓前已执行档数 */
    private Integer fromLevel;

    /** 该根 K 线计算出的档数 */
    private Integer targetLevel;

    /** 调仓后已执行档数 */
    private Integer toLevel;

    /** 成交数量：正数加仓，负数减仓 */
    private BigDecimal quantity;

    /** 成交价 */
    private BigDecimal price;

    /** 调仓时的总权益 */
    private BigDecimal equity;

    /** 对应的订单 ID（trd_order.id） */
    private Long orderId;

    /** 状态：SUCCESS */
    private String status;

    private String message;

    private LocalDateTime createTime;
}
