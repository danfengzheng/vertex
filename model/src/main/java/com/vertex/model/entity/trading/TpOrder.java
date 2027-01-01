package com.vertex.model.entity.trading;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 止盈挂单：一张交易所的只减仓限价单一行。成交按增量另写 trd_order。
 */
@Data
@TableName("trd_tp_order")
public class TpOrder {

    public enum State {
        /** 意图已落库，请求在途或结果没写回 */
        PLACING,
        /** 交易所确认挂着（含部分成交） */
        RESTING,
        /** 已决定撤，终态未确认 */
        CANCELING,
        /** 状态不明 */
        UNKNOWN,
        DONE,
        REJECTED
    }

    @TableId(type = IdType.INPUT)
    private Long id;
    private Long positionId;
    private Long strategyId;
    private Long accountId;
    private String symbol;
    private OrderSide side;
    private String clientOrderId;
    private String exchangeOrderId;
    private BigDecimal price;
    private BigDecimal quantity;
    /** 挂单时的数量步长：平仓路径上入账时不再为它发请求 */
    private BigDecimal stepSize;
    private BigDecimal bookedQty;
    private BigDecimal bookedQuote;
    private BigDecimal bookedFee;
    private Boolean feePending;
    private Long feeOrderId;
    private State state;
    private String exchangeStatus;
    private String message;
    /** 活动行=1，结束=NULL；(position_id, active_flag) 唯一 */
    private Integer activeFlag;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
