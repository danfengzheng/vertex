package com.vertex.service.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.vertex.model.entity.trading.Order;
import java.math.BigDecimal;
import java.util.function.Supplier;
import com.vertex.model.entity.trading.OrderSide;
import com.vertex.model.entity.trading.OrderStatus;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionSide;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 订单入账的底层支撑（不依赖 {@link TradeExecutionService}，用于打断循环依赖）。
 * <p>
 * 实盘 TARGET 调仓（{@link LiveTargetRebalanceService}/{@link LiveTargetRebalanceTransaction}）与
 * {@link TradeExecutionService} 之间原本通过 TradeExecutionService 互相引用形成环；把「抢占终态、
 * 手续费入账」这些只依赖 Mapper / 持仓服务 / 手续费服务的方法提取到这里，两边都依赖本类即可。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderSettlementService {

    private final OrderMapper orderMapper;
    private final PositionManagementService positionManagementService;
    private final TradeFeeService tradeFeeService;
    private final StrategyRefMapper strategyRefMapper;

    /**
     * 写入下单结果，仅当数据库中仍为 SUBMITTED 时成功。
     * 只有返回 true 的线程可以更新持仓，防止定时轮询与手动同步重复入账。
     */
    public boolean claimResult(Order order) {
        return orderMapper.update(order, new LambdaUpdateWrapper<Order>()
                .eq(Order::getId, order.getId())
                .eq(Order::getStatus, OrderStatus.SUBMITTED)
                .set(order.getErrorMsg() == null, Order::getErrorMsg, null)) == 1;
    }

    /**
     * 订单终态与持仓更新放在同一事务：提交前订单在库里一直是 SUBMITTED，
     * 进程在任何一步退出后都能按订单号重新入账。
     * <p>
     * booking 只能做数据库操作（不得调用交易所），返回手续费应记到的持仓 ID。
     * 有成交时订单同时标记 fee_pending，手续费在事务之后查询（{@link #applyFee}）。
     *
     * @return false 表示订单已被其他线程结算
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean settle(Order order, Supplier<Long> booking) {
        boolean filled = order.getStatus() == OrderStatus.FILLED
                || order.getStatus() == OrderStatus.PARTIALLY_FILLED;
        order.setFeePending(filled ? Boolean.TRUE : null);
        if (!claimResult(order)) {
            order.setFeePending(null);
            return false;
        }
        if (!filled) return true;
        order.setFeePositionId(booking.get());
        if (order.getFeePositionId() != null) {
            orderMapper.update(null, new LambdaUpdateWrapper<Order>()
                    .eq(Order::getId, order.getId())
                    .set(Order::getFeePositionId, order.getFeePositionId()));
        }
        return true;
    }

    /**
     * 限价开仓单的一笔增量成交：订单已入账量与持仓在同一事务里更新。
     * 靠“仍是 SUBMITTED 且已入账量没变”的条件保证只入一次，不依赖任何应用层锁。
     * <p>
     * order 带着本次之后的累计值；booking 更新持仓并返回持仓 ID，需要全平时把 order.closeExtra 置为 true。
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean bookIncrement(Order order, BigDecimal previousBooked, Supplier<Long> booking) {
        int rows = orderMapper.update(null, new LambdaUpdateWrapper<Order>()
                .eq(Order::getId, order.getId())
                .eq(Order::getStatus, OrderStatus.SUBMITTED)
                .eq(Order::getBookedQuantity, previousBooked)
                .set(Order::getStatus, order.getStatus())
                .set(Order::getExchangeOrderId, order.getExchangeOrderId())
                .set(Order::getBookedQuantity, order.getBookedQuantity())
                .set(Order::getBookedQuote, order.getBookedQuote())
                .set(Order::getFilledQuantity, order.getFilledQuantity())
                .set(Order::getFilledPrice, order.getFilledPrice())
                .set(Order::getFeePending, true)
                .set(Order::getErrorMsg, null));
        if (rows == 0) return false;
        Long positionId = booking.get();
        order.setFeePositionId(positionId);
        order.setOpenPositionId(positionId);
        orderMapper.update(null, new LambdaUpdateWrapper<Order>()
                .eq(Order::getId, order.getId())
                .set(Order::getFeePositionId, positionId)
                .set(Order::getOpenPositionId, positionId)
                .set(Boolean.TRUE.equals(order.getCloseExtra()), Order::getCloseExtra, true));
        return true;
    }

    /** 限价开仓单没有新成交时更新状态（到终态或补记交易所订单号），不动持仓 */
    public void updateResting(Order order, BigDecimal booked, OrderStatus status) {
        orderMapper.update(null, new LambdaUpdateWrapper<Order>()
                .eq(Order::getId, order.getId())
                .eq(Order::getStatus, OrderStatus.SUBMITTED)
                .eq(Order::getBookedQuantity, booked)
                .set(Order::getStatus, status)
                .set(Order::getExchangeOrderId, order.getExchangeOrderId())
                .set(Order::getErrorMsg, null));
    }

    /**
     * 把真实手续费（以及平仓的成交明细均价）记到已经入账的订单和持仓上。
     * 靠 fee_pending 的条件更新保证只记一次。
     */
    @Transactional(rollbackFor = Exception.class)
    public void applyFee(Order order, TradeFeeService.LiveFill fill) {
        BigDecimal booked = order.getFilledPrice();
        BigDecimal price = order.isReduceOnly() && fill.avgPrice() != null ? fill.avgPrice() : booked;
        // 成交明细给的是整张订单的累计手续费，只记与已记部分的差额
        BigDecimal recorded = order.getFee();
        BigDecimal fee = fill.fee().subtract(recorded == null ? BigDecimal.ZERO : recorded);
        order.setFeePending(null);
        int rows = orderMapper.update(null, new LambdaUpdateWrapper<Order>()
                .eq(Order::getId, order.getId())
                .eq(Order::getFeePending, true)
                .eq(order.getBookedQuantity() != null, Order::getBookedQuantity, order.getBookedQuantity())
                .set(Order::getFeePending, false)
                .set(Order::getFee, fill.fee())
                .set(Order::getFilledPrice, price));
        if (rows == 0) return;
        order.setFee(fill.fee());
        order.setFilledPrice(price);
        Long positionId = order.getFeePositionId();
        if (positionId == null) return;
        if (order.isReduceOnly()) {
            positionManagementService.adjustClose(positionId, order.getFilledQuantity(),
                    booked, price, fee);
        } else {
            positionManagementService.deductFee(positionId, fee);
        }
    }

    /** 用成交明细写入真实手续费和均价（合约实盘） */
    public void applyLiveFill(Order order) {
        TradeFeeService.LiveFill fill = tradeFeeService.resolveLiveFuturesFill(order);
        order.setFee(fill.fee());
        if (fill.avgPrice() != null) {
            order.setFilledPrice(fill.avgPrice());
        }
    }

    /** 合约实盘开仓：持仓和止损就绪后，查询开仓手续费并计入已实现盈亏（不抛异常） */
    public void recordLiveOpenFee(Order order) {
        try {
            Position position = positionManagementService.findOpenPosition(
                    order.getStrategyId(), order.getAccountId(), order.getExchange(), order.getSymbol(),
                    order.getSide() == OrderSide.BUY ? PositionSide.LONG : PositionSide.SHORT);
            order.setFee(tradeFeeService.resolveLiveFuturesFill(order).fee());
            orderMapper.updateById(order);
            if (position == null) {
                log.warn("[Fee] No open position for order {}, open fee {} not booked", order.getId(), order.getFee());
                return;
            }
            positionManagementService.deductFee(position.getId(), order.getFee());
        } catch (Exception e) {
            log.error("[Fee] Failed to book open fee for order {}: {}", order.getId(), e.getMessage(), e);
        }
    }
}
