package com.vertex.model.vo.strategy;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 4h 趋势分档（TARGET）策略的当前状态（只读）。
 * <p>
 * 状态表 stg_target_state 尚无该策略的记录时，processed = false、message = "尚未处理"，
 * 其余字段（档数、是否锁定、处理时间）均为 null，调用方不能把 null 当作 0 档或未锁定。
 * </p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TargetStateVO implements Serializable {

    private Long strategyId;

    /** 是否已经处理过 4h K 线（状态表有记录为 true） */
    private Boolean processed;

    /** 提示信息：尚未处理时返回明确说明，已处理时为 null */
    private String message;

    /** 已执行的目标档数 0～4 */
    private Integer executedLevel;

    /** 是否止损锁定（锁定期间目标档数按 0 处理，等某根 4h K 线档数为 0 后解锁） */
    private Boolean stopLocked;

    /** 已处理的最近一根 4h K 线开盘时间（毫秒） */
    private Long lastBarTime;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
