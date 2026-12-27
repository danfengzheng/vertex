package com.vertex.model.entity.strategy;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 慢腿目标档位策略状态（表 stg_target_state，每个策略一行）。
 * <p>
 * 由订单服务在每策略锁内读写；策略服务只读 {@link #lastBarTime} 来判断哪些 4h K 线还没处理。
 * 不继承 BaseEntity：本表没有 create_by / deleted，时间在代码里显式写入（UTC）。
 * </p>
 */
@Data
@TableName("stg_target_state")
public class TargetState implements Serializable {

    @TableId(type = IdType.INPUT)
    private Long strategyId;

    /** 已执行的目标档数 0~4 */
    private Integer executedLevel;

    /** 是否止损锁定：持仓被止损或人工平掉后置位，等某根 4h K 线档数归零后解除 */
    private Boolean stopLocked;

    /** 已处理的最近一根 4h K 线开盘时间（毫秒），null 表示还没处理过任何 K 线 */
    private Long lastBarTime;

    // ─── 未完成调仓（实盘：已下到交易所、结果尚未确认）────────────
    // 这几列清空时要真的写成 NULL，MyBatis-Plus 默认会跳过 null 字段，
    // 所以这里显式 updateStrategy = ALWAYS（否则清空后数据库里仍是旧值）。

    /** 未完成调仓对应的订单 ID（trd_order.id） */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long pendingOrderId;

    /** 未完成调仓的 4h K 线开盘时间（毫秒） */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long pendingBarTime;

    /** 未完成调仓前的已执行档数 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer pendingFromLevel;

    /** 未完成调仓该根 K 线的原始档数 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer pendingRawLevel;

    /** 未完成调仓的目标档数 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer pendingToLevel;

    /** 未完成调仓时的总权益 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private BigDecimal pendingEquity;

    /** 未完成加仓前的持仓 ID（null=当时无持仓；用于判断加仓前的持仓是否已被止损平掉） */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long pendingPrePositionId;

    /** 该根 K 线已被拒次数（拒单重试上限用） */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer attempts;

    /** 下次允许重试的时间（拒单退避） */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private LocalDateTime nextRetryTime;

    /** 未完成调仓解析出的锁定状态（入账时写回 stop_locked） */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Boolean pendingLocked;

    /** 拒单重试上下文：attempts / next_retry_time 针对哪根 K 线；换了 K 线就重新判断 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long retryBarTime;

    /** 拒单重试上下文：目标档数；目标改变就重置次数 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer retryLevel;

    /** true = 加仓成交时原持仓已被止损或人工平掉，多出的仓位必须全平（平完清为 false） */
    private Boolean closeExtra;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
