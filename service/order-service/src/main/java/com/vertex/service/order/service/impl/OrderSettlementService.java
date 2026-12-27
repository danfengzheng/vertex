package com.vertex.service.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.vertex.model.entity.trading.Order;
import com.vertex.model.entity.trading.OrderSide;
import com.vertex.model.entity.trading.OrderStatus;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionSide;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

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
