package com.vertex.service.order.task;

import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionSide;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.service.impl.PositionManagementService;
import com.vertex.service.order.service.impl.TradeExecutionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 单个持仓的止损判断与平仓，由轮询（{@link StopLossTakeProfitTask}）和
 * 实时检查（{@link RealtimeStopLossMonitor}）共用。
 * <p>仅在止损专用线程上调用，非线程安全。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "vertex.trading", name = "enabled", havingValue = "true")
public class StopLossChecker {

    private final PositionManagementService positionManagementService;
    private final TradeExecutionService tradeExecutionService;
    private final StrategyRefMapper strategyRefMapper;
    private final TradingProperties tradingProperties;

    /** positionId → 最近一次止损平仓尝试结束的时间（nanoTime） */
    private final Map<Long, Long> lastAttempt = new HashMap<>();

    /**
     * 刷新持仓的当前价与未实现盈亏（仅内存），并依次检查各类止损，触发则平仓。
     *
     * @param currentPrice 最新价
     * @param worstPrice   需要覆盖的最不利价格（SHORT 为最高价，LONG 为最低价），
     *                     仅用于固定止损和 SuperTrend 止损；轮询时等于 currentPrice
     * @return true 表示已触及止损，调用方不应再处理止盈
     */
    public boolean checkStops(Position position, BigDecimal currentPrice, BigDecimal worstPrice) {
        boolean isShort = position.getSide() == PositionSide.SHORT;
        boolean triggered = false;
        refreshUnrealizedPnl(position, currentPrice, isShort);

        // ── ① 固定止损（固定百分比 / ATR）── 优先级最高 ──────────────
        // LONG：价格下跌触达止损（worstPrice <= stopLoss）
        // SHORT：价格上涨触达止损（worstPrice >= stopLoss）
        if (!triggered && position.getStopLoss() != null) {
            boolean slTriggered = isShort
                    ? worstPrice.compareTo(position.getStopLoss()) >= 0
                    : worstPrice.compareTo(position.getStopLoss()) <= 0;
            if (slTriggered) {
                log.info("[SL/TP Task] Stop loss triggered: {} {} side={} currentPrice={} worstPrice={} stopLoss={}",
                        position.getExchange(), position.getSymbol(), position.getSide(),
                        currentPrice, worstPrice, position.getStopLoss());
                close(position, worstPrice);
                triggered = true;
            }
        }

        // ── ② SuperTrend 动态止损 ── 优先级次之 ──────────────────────
        // 由 StrategyEngineService 在每根 K 线收盘后写入，null / <= 0 表示未启用。
        // LONG：worstPrice <= superTrendStopLoss 触发
        // SHORT：worstPrice >= superTrendStopLoss 触发
        if (!triggered && position.getSuperTrendStopLoss() != null
                && position.getSuperTrendStopLoss().compareTo(BigDecimal.ZERO) > 0) {
            boolean stTriggered = isShort
                    ? worstPrice.compareTo(position.getSuperTrendStopLoss()) >= 0
                    : worstPrice.compareTo(position.getSuperTrendStopLoss()) <= 0;
            if (stTriggered) {
                log.info("[SL/TP Task] SuperTrend stop triggered: {} {} side={} currentPrice={} worstPrice={} superTrendStopLoss={}",
                        position.getExchange(), position.getSymbol(), position.getSide(),
                        currentPrice, worstPrice, position.getSuperTrendStopLoss());
                close(position, worstPrice);
                triggered = true;
            }
        }

        // ── ③ 峰值回撤止损（trailingDropPct）── 优先级最低 ───────────
        // 每次价格刷新时：多头追踪最高价，空头追踪最低价；
        // 从峰值回撤超过 trailingDropPct% 时触发平仓。
        if (!triggered && position.getStrategyId() != null) {
            Strategy strategy = strategyRefMapper.selectById(position.getStrategyId());
            if (strategy != null && strategy.getTrailingDropPct() != null
                    && strategy.getTrailingDropPct().compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal dropPct = strategy.getTrailingDropPct()
                        .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
                boolean peakUpdated = false;
                if (!isShort) {
                    // LONG：追踪最高价
                    BigDecimal peak = position.getHighestPrice() != null
                            ? position.getHighestPrice() : position.triggerBasePrice();
                    if (currentPrice.compareTo(peak) > 0) {
                        position.setHighestPrice(currentPrice);
                        peak = currentPrice;
                        peakUpdated = true;
                    }
                    BigDecimal dropTrigger = peak.multiply(BigDecimal.ONE.subtract(dropPct));
                    if (currentPrice.compareTo(dropTrigger) <= 0) {
                        log.info("[Peak Drop SL] LONG triggered: {} {} peak={} dropPct={}% currentPrice={}",
                                position.getExchange(), position.getSymbol(),
                                peak, strategy.getTrailingDropPct(), currentPrice);
                        close(position, currentPrice);
                        triggered = true;
                    }
                } else {
                    // SHORT：追踪最低价
                    BigDecimal trough = position.getLowestPrice() != null
                            ? position.getLowestPrice() : position.triggerBasePrice();
                    if (currentPrice.compareTo(trough) < 0) {
                        position.setLowestPrice(currentPrice);
                        trough = currentPrice;
                        peakUpdated = true;
                    }
                    BigDecimal dropTrigger = trough.multiply(BigDecimal.ONE.add(dropPct));
                    if (currentPrice.compareTo(dropTrigger) >= 0) {
                        log.info("[Peak Drop SL] SHORT triggered: {} {} trough={} dropPct={}% currentPrice={}",
                                position.getExchange(), position.getSymbol(),
                                trough, strategy.getTrailingDropPct(), currentPrice);
                        close(position, currentPrice);
                        triggered = true;
                    }
                }
                // 峰值更新但未触发止损：持久化新峰值
                if (!triggered && peakUpdated) {
                    positionManagementService.updateCurrentPrice(position);
                }
            }
        }

        return triggered;
    }

    /** 清理已平仓持仓的重试记录 */
    void retainOnly(Collection<Position> openPositions) {
        lastAttempt.keySet().retainAll(
                openPositions.stream().map(Position::getId).collect(Collectors.toSet()));
    }

    /**
     * 执行止损平仓。上次尝试后持仓仍未平（失败或成交未回报）时，间隔一个轮询周期再试，
     * 避免实时检查以亚秒级频率重复下单和告警。
     */
    private void close(Position position, BigDecimal stopTriggerPrice) {
        Long last = lastAttempt.get(position.getId());
        long minGapNanos = tradingProperties.getSlTpCheckInterval() * 1_000_000L;
        if (last != null && System.nanoTime() - last < minGapNanos) {
            log.debug("[SL] Position {} close attempted recently, waiting before retry", position.getId());
            return;
        }
        position.setStopTriggerPrice(stopTriggerPrice);
        try {
            tradeExecutionService.executeStopLossClose(position);
            // 必须在平仓之后：executeStopLossClose 发现已有暂停期时会跳过 24h 熔断
            tradeExecutionService.applyShortCooldown(position.getStrategyId());
        } finally {
            lastAttempt.put(position.getId(), System.nanoTime());
        }
    }

    private void refreshUnrealizedPnl(Position position, BigDecimal currentPrice, boolean isShort) {
        position.setCurrentPrice(currentPrice);
        if (position.getEntryPrice() == null || position.getQuantity() == null
                || position.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        // LONG：(当前价 - 入场价) × 数量；SHORT：(入场价 - 当前价) × 数量
        BigDecimal diff = isShort
                ? position.getEntryPrice().subtract(currentPrice)
                : currentPrice.subtract(position.getEntryPrice());
        position.setUnrealizedPnl(diff.multiply(position.getQuantity()).setScale(10, RoundingMode.HALF_UP));
    }
}
