package com.vertex.model.entity.trading;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.vertex.common.core.base.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 交易订单实体
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("trd_order")
public class Order extends BaseEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 关联策略ID */
    private Long strategyId;

    /** 关联账户ID */
    private Long accountId;

    /** 关联信号ID */
    private Long signalId;

    /** 交易所 */
    private String exchange;

    /** 交易对 */
    private String symbol;

    /** 方向 BUY/SELL */
    private OrderSide side;

    /** 订单类型 MARKET/LIMIT */
    private OrderType orderType;

    /** 下单数量 */
    private BigDecimal quantity;

    /** 委托价格（LIMIT 订单） */
    private BigDecimal price;

    /** 成交数量 */
    private BigDecimal filledQuantity;

    /** 成交均价 */
    private BigDecimal filledPrice;

    /** 手续费 */
    private BigDecimal fee;

    /** 合约实盘开仓/加仓单提交时的现货价，作为止损止盈基准；null=没有记录（退回成交均价） */
    private BigDecimal spotRefPrice;

    /** 订单状态 */
    private OrderStatus status;

    /** 交易模式 LIVE/PAPER */
    private ExecutionMode tradeMode;

    /** 交易所订单号 */
    private String exchangeOrderId;

    /** 错误信息 */
    private String errorMsg;

    /** 市场类型 SPOT/USDM/COINM */
    private MarketType marketType;

    /**
     * 自定义订单号，下单前落库。下单超时等结果不明时凭此向交易所查单。
     * null 表示该机制上线前的历史订单。
     */
    private String clientOrderId;

    /** 是否仅减仓（合约平仓专用） */
    private boolean reduceOnly;

    /**
     * 是否减仓单（不是全平）。partial_close=1 表示减仓，0 表示开仓或全平。
     * <p>
     * 与 reduceOnly 的区别：reduceOnly 表示“只能平仓不能开仓”（交易所语义），
     * partial_close 表示“只平一部分，不是把整个持仓平掉”（业务语义）。
     * 全平单 reduceOnly=true 且 partial_close=0；减仓单 reduceOnly=true 且 partial_close=1。
     * </p>
     */
    private boolean partialClose;

    /** 杠杆倍数（合约开仓专用，运行时从策略读取，不持久化）*/
    @TableField(exist = false)
    private Integer leverage;

    /** 保证金模式（合约开仓专用，运行时从策略读取，不持久化）*/
    @TableField(exist = false)
    private MarginType marginType;

    /**
     * 分阶段止盈目标 stage。
     * <p>
     * 由 {@code TradeExecutionService.executePartialClose} 在创建减仓单时写入，
     * 在 {@code PositionManagementService.updatePosition} 的减仓回调中读取，
     * 用于幂等地把持仓的 {@code takeProfitStage} 从 N-1 推进到 N。
     * </p>
     */
    private Integer takeProfitStage;

    /**
     * 合约实盘：已入账、真实手续费尚未记。用包装类型，null 时更新语句不写这一列，
     * 避免内存里的旧对象把它改回去。
     */
    private Boolean feePending;

    /** 手续费应记到的持仓 */
    private Long feePositionId;

    /** 限价开仓单已入账的累计成交量 / 成交额 */
    private BigDecimal bookedQuantity;
    private BigDecimal bookedQuote;

    /** 限价开仓单成交进入的持仓；与首笔入账同一事务写入 */
    private Long openPositionId;

    /** 持仓平掉后又成交的部分待全平 */
    private Boolean closeExtra;
}
