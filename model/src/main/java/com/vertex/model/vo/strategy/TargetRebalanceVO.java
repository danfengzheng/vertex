package com.vertex.model.vo.strategy;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 4h 趋势分档（TARGET）策略的一条调仓记录（只读），字段与 stg_target_rebalance 一致。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TargetRebalanceVO implements Serializable {

    private Long id;
    private Long strategyId;

    /** 触发本次调仓的 4h K 线开盘时间（毫秒） */
    private Long barTime;

    /** 原因：REBALANCE */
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

    /** 对应订单 ID（trd_order.id） */
    private Long orderId;

    /** 状态：SUCCESS */
    private String status;

    private String message;

    private LocalDateTime createTime;
}
