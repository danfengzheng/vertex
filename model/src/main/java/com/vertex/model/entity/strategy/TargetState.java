package com.vertex.model.entity.strategy;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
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

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
