package com.vertex.service.order.task;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.MarketType;
import com.vertex.model.entity.trading.Order;
import com.vertex.model.entity.trading.OrderSide;
import com.vertex.model.entity.trading.OrderStatus;
import com.vertex.model.entity.trading.PositionSide;
import com.vertex.service.order.client.BinanceFuturesClient;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.service.impl.ExchangeAccountServiceImpl;
import com.vertex.service.order.service.impl.OrderSettlementService;
import com.vertex.service.order.service.impl.PositionManagementService;
import com.vertex.service.order.service.impl.TradeExecutionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 合约挂单成交轮询任务
 * <p>
 * 每 15 秒扫描所有 SUBMITTED 状态的合约实盘订单（即 Binance 返回 NEW 的 GTC 限价单）：
 * 1. 向 Binance 查询最新订单状态
 * 2. 若已成交（FILLED / PARTIALLY_FILLED），更新订单记录并创建或更新持仓
 * 3. 若已撤销或被拒绝，标记为 CANCELLED / REJECTED
 * </p>
 * <p>
 * 背景：applySlippageProtection 会将 MARKET 单转换为限价单以保护滑点，
 * 该限价单理论上应立即成交，但极端行情下可能以 NEW 状态挂单。
 * 本任务作为兜底，确保成交后持仓数据能被正确记录。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "vertex.trading", name = "enabled", havingValue = "true")
public class FuturesOrderFillTask {

    private final OrderMapper orderMapper;
    private final BinanceFuturesClient binanceFuturesClient;
    private final PositionManagementService positionManagementService;
    private final ExchangeAccountServiceImpl accountService;
    private final StrategyRefMapper strategyRefMapper;
    private final TradeExecutionService tradeExecutionService;
    private final OrderSettlementService settlement;

    /**
     * 手动同步指定订单的 Binance 成交状态，并补录持仓。
     * 供 Controller 调用，无需等待定时任务触发。
     *
     * @param orderId 系统订单 ID
     * @throws IllegalArgumentException 订单不存在或不满足同步条件
     */
    public void syncOrderById(Long orderId) {
        Order order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new IllegalArgumentException("订单不存在: " + orderId);
        }
        if (order.getStatus() != OrderStatus.SUBMITTED) {
            throw new IllegalArgumentException("订单状态为 " + order.getStatus() + "，仅 SUBMITTED 状态可同步");
        }
        if (order.getClientOrderId() != null && order.getClientOrderId().startsWith("vxs")) {
            tradeExecutionService.reconcileSpotOrder(order);
            return;
        }
        if (order.getExchangeOrderId() == null && !isTrackedClose(order) && !isTargetOrder(order)
                && !isTrackedOpen(order)) {
            throw new IllegalArgumentException("订单尚未提交到交易所，无 exchangeOrderId");
        }
        if (order.getMarketType() == null || !order.getMarketType().isFutures()) {
            throw new IllegalArgumentException("仅支持合约订单（USDM/COINM）");
        }
        log.info("[FillPoller] Manual sync triggered for order {}", orderId);
        pollSingleOrder(order);
    }

    @Scheduled(fixedDelay = 15000)
    public void pollSubmittedFuturesOrders() {
        tradeExecutionService.retryTargetExtraCloses();
        retryPendingFees();
        tradeExecutionService.retryExtraOpenCloses();
        pollSubmittedSpotOrders();
        // 查询所有 SUBMITTED 状态的合约实盘订单（有 exchangeOrderId 说明已提交到 Binance）
        List<Order> orders = orderMapper.selectList(new LambdaQueryWrapper<Order>()
                .eq(Order::getStatus, OrderStatus.SUBMITTED)
                .eq(Order::getTradeMode, ExecutionMode.LIVE)
                .in(Order::getMarketType, MarketType.USDM, MarketType.COINM)
                .and(w -> w.isNotNull(Order::getExchangeOrderId)
                        // 平仓单可能在拿到交易所订单号之前就超时，凭自定义订单号核实
                        .or(c -> c.eq(Order::isReduceOnly, true).isNotNull(Order::getClientOrderId))
                        // TARGET 加仓超时时同样没有交易所订单号
                        .or().likeRight(Order::getClientOrderId, "vxt")
                        // SIGNAL / 人工开仓超时时同样没有交易所订单号
                        .or().likeRight(Order::getClientOrderId, "vxo"))
                .eq(Order::getDeleted, 0));

        if (orders.isEmpty()) {
            return;
        }

        log.debug("[FillPoller] Checking {} submitted futures orders", orders.size());

        for (Order order : orders) {
            try {
                pollSingleOrder(order);
            } catch (Exception e) {
                log.error("[FillPoller] Error polling order {}: {}", order.getId(), e.getMessage(), e);
            }
        }
    }

    /** 结果未知的现货实盘单（买卖都带 vxs 订单号） */
    private void pollSubmittedSpotOrders() {
        List<Order> orders = orderMapper.selectList(new LambdaQueryWrapper<Order>()
                .eq(Order::getStatus, OrderStatus.SUBMITTED)
                .eq(Order::getTradeMode, ExecutionMode.LIVE)
                .likeRight(Order::getClientOrderId, "vxs")
                .eq(Order::getDeleted, 0));
        for (Order order : orders) {
            try {
                tradeExecutionService.reconcileSpotOrder(order);
            } catch (Exception e) {
                log.error("[FillPoller] Error polling spot order {}: {}", order.getId(), e.getMessage(), e);
            }
        }
    }

    /** 已入账但进程退出前没记完手续费的订单 */
    private void retryPendingFees() {
        try {
            List<Order> orders = orderMapper.selectList(new LambdaQueryWrapper<Order>()
                    .eq(Order::getFeePending, true)
                    // 刚结算的订单由结算线程自己查手续费
                    .lt(Order::getCreateTime, LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1))
                    .eq(Order::getDeleted, 0));
            orders.forEach(tradeExecutionService::bookPendingFee);
        } catch (Exception e) {
            log.error("[FillPoller] Retrying pending fees failed: {}", e.getMessage(), e);
        }
    }

    private static boolean isTrackedOpen(Order order) {
        return !order.isReduceOnly() && order.getClientOrderId() != null
                && order.getClientOrderId().startsWith("vxo");
    }

    private static boolean isTrackedClose(Order order) {
        return order.isReduceOnly() && order.getClientOrderId() != null;
    }

    private static boolean isTargetOrder(Order order) {
        return order.getClientOrderId() != null && order.getClientOrderId().startsWith("vxt");
    }

    private void pollSingleOrder(Order order) {
        // TARGET 订单走 TARGET 的核实方法（拿策略锁/持仓锁；部分成交不算终态，也不按旧规则设止损）
        if (isTargetOrder(order)) {
            tradeExecutionService.reconcileTargetOrder(order);
            return;
        }
        if (isTrackedClose(order)) {
            tradeExecutionService.reconcileCloseOrder(order);
            return;
        }
        if (isTrackedOpen(order)) {
            tradeExecutionService.reconcileOpenOrder(order);
            return;
        }
        String[] credentials = accountService.getDecryptedCredentials(order.getAccountId());
        String apiKey    = credentials[0];
        String apiSecret = credentials[1];
        MarketType marketType = order.getMarketType();

        JSONObject result = binanceFuturesClient.queryOrder(
                apiKey, apiSecret, order.getSymbol(), order.getExchangeOrderId(), marketType);

        String status = result.getString("status");

        if ("FILLED".equals(status) || "PARTIALLY_FILLED".equals(status)) {
            processFill(order, result, status);
        } else if ("CANCELED".equals(status) || "EXPIRED".equals(status) || "REJECTED".equals(status)) {
            order.setStatus(OrderStatus.CANCELLED);
            orderMapper.updateById(order);
            log.info("[FillPoller] Order {} marked CANCELLED, Binance status={}", order.getId(), status);
        } else {
            // 仍为 NEW / PENDING_CANCEL 等，继续等待
            log.debug("[FillPoller] Order {} still pending, Binance status={}", order.getId(), status);
        }
    }

    private void processFill(Order order, JSONObject result, String binanceStatus) {
        // 提取成交数量和均价
        BigDecimal executedQty = result.getBigDecimal("executedQty");
        BigDecimal avgPrice    = result.getBigDecimal("avgPrice");

        // avgPrice 为 0 时从 cumQuote 计算
        if ((avgPrice == null || avgPrice.compareTo(BigDecimal.ZERO) == 0)
                && executedQty != null && executedQty.compareTo(BigDecimal.ZERO) > 0) {
            BigDecimal cumQuote = result.getBigDecimal("cumQuote");
            if (cumQuote != null && cumQuote.compareTo(BigDecimal.ZERO) > 0) {
                avgPrice = cumQuote.divide(executedQty, 10, RoundingMode.HALF_UP);
            }
        }

        if (executedQty == null || avgPrice == null
                || executedQty.compareTo(BigDecimal.ZERO) <= 0
                || avgPrice.compareTo(BigDecimal.ZERO) <= 0) {
            log.warn("[FillPoller] Order {} FILLED but missing qty/price, skipping", order.getId());
            return;
        }

        order.setFilledQuantity(executedQty);
        order.setFilledPrice(avgPrice);
        order.setFee(BigDecimal.ZERO);           // 合约手续费单独扣，不计入数量
        order.setStatus("FILLED".equals(binanceStatus) ? OrderStatus.FILLED : OrderStatus.PARTIALLY_FILLED);

        // ── 推断 reduceOnly ──────────────────────────────────────────────────────
        // 有 clientOrderId 的订单 reduceOnly 已持久化，且平仓单不会走到这里，因此一定是开仓。
        // 历史订单没有记录，只能根据是否存在对应方向的持仓来推断：
        //   SELL + 存在 LONG 持仓 → 平多（reduceOnly=true）
        //   BUY  + 存在 SHORT 持仓 → 平空（reduceOnly=true）
        //   否则 → 开仓（reduceOnly=false）
        boolean reduceOnly = false;
        if (order.getClientOrderId() != null) {
            reduceOnly = false;
        } else if (order.getSide() == OrderSide.SELL) {
            reduceOnly = positionManagementService.findOpenPosition(
                    order.getStrategyId(), order.getAccountId(),
                    order.getExchange(), order.getSymbol(), PositionSide.LONG) != null;
        } else if (order.getSide() == OrderSide.BUY) {
            reduceOnly = positionManagementService.findOpenPosition(
                    order.getStrategyId(), order.getAccountId(),
                    order.getExchange(), order.getSymbol(), PositionSide.SHORT) != null;
        }
        order.setReduceOnly(reduceOnly);
        if (reduceOnly) {
            tradeExecutionService.applyLiveFill(order);
        }

        // 开仓时从策略读取杠杆、保证金模式，并设置止损止盈
        Strategy strategy = null;
        if (!reduceOnly && order.getStrategyId() != null) {
            strategy = strategyRefMapper.selectById(order.getStrategyId());
            if (strategy != null) {
                order.setLeverage(strategy.getLeverage());
                order.setMarginType(strategy.getMarginType());
            }
        }

        // 订单终态与持仓同一事务；抢占失败说明已被手动同步或其他线程入账
        if (!settlement.settle(order, () -> {
            positionManagementService.updatePosition(order);
            return null;
        })) {
            log.info("[FillPoller] Order {} already settled, skip", order.getId());
            return;
        }
        // 这条路径的手续费按原有方式记（平仓已含在入账里，开仓见下）
        order.setFeePending(false);
        orderMapper.updateById(order);

        // 开仓后设置止损止盈（与 doExecute 正常流程保持一致）
        if (!reduceOnly && strategy != null) {
            try {
                tradeExecutionService.setStopLossTakeProfit(order, strategy);
                log.info("[FillPoller] SL/TP set for order {}", order.getId());
            } catch (Exception e) {
                log.error("[FillPoller] Failed to set SL/TP for order {}: {}", order.getId(), e.getMessage(), e);
            }
        }

        // 放在止损设置之后，避免查询耗时推迟止损生效
        if (!reduceOnly) {
            tradeExecutionService.recordLiveOpenFee(order);
        }

        log.info("[FillPoller] Order {} processed: side={} qty={} avgPrice={} reduceOnly={}",
                order.getId(), order.getSide(), executedQty, avgPrice, reduceOnly);
    }
}
