package com.vertex.service.order.service.impl;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.mapper.TpOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * 止盈挂单成交的入账。以挂单行上的 booked_qty 做条件更新，同一段成交只记一次。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TpOrderBooker {

    private final TpOrderMapper tpOrderMapper;
    private final OrderMapper orderMapper;
    private final StrategyRefMapper strategyRefMapper;
    private final PositionManagementService positionManagementService;
    /** 只用来写短冷静期；延迟获取以免循环依赖 */
    private final ObjectProvider<TradeExecutionService> tradeExecutionService;

    /**
     * @param order  本次增量对应的订单记录；orphan 时为 null
     * @param closed 本次入账后持仓是否已平
     * @param orphan 有成交但找不到对应的未平仓持仓
     */
    public record Booked(Long rowId, Order order, boolean closed, boolean orphan) {}

    /** @return 没有新增量时返回 null */
    @Transactional(rollbackFor = Exception.class)
    public Booked book(Long rowId, JSONObject remote) {
        TpOrder row = tpOrderMapper.selectById(rowId);
        if (row == null) return null;
        BigDecimal executed = remote.getBigDecimal("executedQty");
        if (executed == null || executed.compareTo(row.getBookedQty()) <= 0) return null;
        BigDecimal delta = executed.subtract(row.getBookedQty());

        BigDecimal quote = remote.getBigDecimal("cumQuote");
        BigDecimal price = null;
        if (quote != null && quote.compareTo(row.getBookedQuote()) > 0) {
            price = quote.subtract(row.getBookedQuote()).divide(delta, 10, RoundingMode.HALF_UP);
        } else {
            price = remote.getBigDecimal("avgPrice");
            if (price == null || price.signum() <= 0) price = row.getPrice();
        }
        BigDecimal newQuote = row.getBookedQuote().add(price.multiply(delta));

        Position position = positionManagementService.getById(row.getPositionId());
        boolean open = position != null && position.getStatus() == PositionStatus.OPEN;
        if (open) {
            // updatePosition 按策略 + 账户 + 交易对 + 方向找持仓，必须就是挂单时的那一笔
            Position target = positionManagementService.findOpenPosition(row.getStrategyId(), row.getAccountId(),
                    position.getExchange(), position.getSymbol(), position.getSide());
            open = target != null && target.getId().equals(position.getId());
        }

        LambdaUpdateWrapper<TpOrder> claim = new LambdaUpdateWrapper<TpOrder>()
                .eq(TpOrder::getId, rowId)
                .eq(TpOrder::getBookedQty, row.getBookedQty())
                .set(TpOrder::getBookedQty, executed)
                .set(TpOrder::getBookedQuote, newQuote)
                .set(TpOrder::getUpdateTime, LocalDateTime.now(ZoneOffset.UTC));
        if (open) claim.set(TpOrder::getFeePending, true);
        else claim.set(TpOrder::getMessage, "成交 " + delta.toPlainString() + " 但没有对应的未平仓持仓，未入账盈亏");
        if (tpOrderMapper.update(null, claim) == 0) return null;
        if (!open) return new Booked(rowId, null, false, true);

        BigDecimal quantity = delta;
        BigDecimal step = row.getStepSize();
        // 挂单完全成交但本地数量还差不到一个步长：按本地剩余量记，不留残余
        if (quantity.compareTo(position.getQuantity()) > 0
                || ("FILLED".equals(remote.getString("status"))
                && position.getQuantity().subtract(quantity).compareTo(step) < 0)) {
            quantity = position.getQuantity();
        }
        boolean closes = quantity.compareTo(position.getQuantity()) >= 0;

        Long seq = orderMapper.selectCount(new LambdaQueryWrapper<Order>()
                .eq(Order::getExchangeOrderId, remote.getString("orderId"))
                .eq(Order::getAccountId, row.getAccountId()));
        Order order = new Order();
        order.setId(IdWorker.getId());
        order.setStrategyId(row.getStrategyId());
        order.setAccountId(row.getAccountId());
        order.setExchange(position.getExchange());
        order.setSymbol(position.getSymbol());
        order.setSide(row.getSide());
        order.setOrderType(OrderType.LIMIT);
        order.setQuantity(quantity);
        order.setPrice(row.getPrice());
        order.setFilledQuantity(quantity);
        order.setFilledPrice(price);
        order.setFee(BigDecimal.ZERO);
        order.setStatus(OrderStatus.FILLED);
        order.setTradeMode(ExecutionMode.LIVE);
        order.setMarketType(MarketType.USDM);
        order.setExchangeOrderId(remote.getString("orderId"));
        order.setClientOrderId(row.getClientOrderId() + "-" + ((seq == null ? 0 : seq) + 1));
        order.setReduceOnly(true);
        order.setPartialClose(!closes);
        order.setFeePositionId(position.getId());
        order.setFeePending(false);
        orderMapper.insert(order);
        positionManagementService.updatePosition(order);
        tpOrderMapper.update(null, new LambdaUpdateWrapper<TpOrder>()
                .eq(TpOrder::getId, rowId)
                .set(TpOrder::getFeeOrderId, order.getId()));

        if (closes && !stale(row.getStrategyId(), remote)) {
            tradeExecutionService.getObject().applyShortCooldown(row.getStrategyId());
        }
        log.info("[TpMaker] Booked fill: position={} qty={} price={} closed={}",
                position.getId(), quantity, price, closes);
        return new Booked(rowId, order, closes, false);
    }

    /** 停机很久之后才发现的成交不再写冷静期 */
    private boolean stale(Long strategyId, JSONObject remote) {
        Long updated = remote.getLong("updateTime");
        Strategy strategy = strategyRefMapper.selectById(strategyId);
        if (updated == null || strategy == null || strategy.getInterval() == null) return false;
        return System.currentTimeMillis() - updated > 2 * strategy.getInterval().getMillis();
    }

    /**
     * 按累计手续费记差额：挂单行、最近一条增量订单、持仓盈亏同一事务。
     *
     * @param coveredQty 这个累计手续费对应的已入账数量；之后又有新成交时继续待记
     */
    @Transactional(rollbackFor = Exception.class)
    public void bookFee(Long rowId, BigDecimal cumulativeFee, BigDecimal coveredQty) {
        TpOrder row = tpOrderMapper.selectById(rowId);
        if (row == null) return;
        BigDecimal delta = cumulativeFee.subtract(row.getBookedFee());
        int claimed = tpOrderMapper.update(null, new LambdaUpdateWrapper<TpOrder>()
                .eq(TpOrder::getId, rowId)
                .eq(TpOrder::getBookedFee, row.getBookedFee())
                .set(TpOrder::getBookedFee, cumulativeFee)
                .set(TpOrder::getFeePending, row.getBookedQty().compareTo(coveredQty) != 0)
                .set(TpOrder::getUpdateTime, LocalDateTime.now(ZoneOffset.UTC)));
        if (claimed == 0 || delta.signum() == 0 || row.getFeeOrderId() == null) return;
        Order order = orderMapper.selectById(row.getFeeOrderId());
        if (order == null) return;
        orderMapper.update(null, new LambdaUpdateWrapper<Order>()
                .eq(Order::getId, order.getId())
                .set(Order::getFee, (order.getFee() == null ? BigDecimal.ZERO : order.getFee()).add(delta)));
        positionManagementService.deductFee(row.getPositionId(), delta);
    }
}
