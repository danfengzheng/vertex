package com.vertex.service.order.task;

import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionSide;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.service.impl.PaperTradingService;
import com.vertex.service.order.service.impl.PositionManagementService;
import com.vertex.service.order.service.impl.TradeExecutionService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 持仓价格刷新 & 止盈止损检查定时任务
 * <p>
 * 每 10 秒扫描所有 OPEN 持仓：
 * 1. 刷新 currentPrice、unrealizedPnl 并持久化到数据库
 * 2. 检查是否触达止损价或止盈价，触发后自动平仓
 * 两次轮询之间的止损由 {@link RealtimeStopLossMonitor} 按行情推送检查，本任务作为兜底。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "vertex.trading", name = "enabled", havingValue = "true")
public class StopLossTakeProfitTask {

    private final PositionManagementService positionManagementService;
    private final PaperTradingService paperTradingService;
    private final TradeExecutionService tradeExecutionService;
    private final StrategyRefMapper strategyRefMapper;

    private final StopLossChecker stopLossChecker;
    private final RealtimeStopLossMonitor realtimeStopLossMonitor;
    private final TradingProperties tradingProperties;

    /**
     * 止损专用线程，与 @Scheduled 共享线程池隔离，避免被其他耗时任务占满后停摆。
     * <p>
     * 轮询与实时检查共用这一个线程，天然串行，不会互相覆盖峰值价或重复平仓。
     * 刻意不注册为 Spring Bean：容器中出现第二个 TaskScheduler / ScheduledExecutorService
     * 会改变其他 @Scheduled 任务的调度器选择。
     * </p>
     */
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sl-tp-check");
        t.setDaemon(true);
        return t;
    });

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        long pollMs = tradingProperties.getSlTpCheckInterval();
        executor.scheduleWithFixedDelay(guarded("poll", this::checkStopLossTakeProfit),
                0, pollMs, TimeUnit.MILLISECONDS);
        if (tradingProperties.isRealtimeStopEnabled()) {
            long tickMs = tradingProperties.getRealtimeStopInterval();
            executor.scheduleWithFixedDelay(guarded("realtime", realtimeStopLossMonitor::processPending),
                    0, tickMs, TimeUnit.MILLISECONDS);
        }
        log.info("[SL/TP Task] started: pollMs={} realtimeEnabled={} realtimeMs={}", pollMs,
                tradingProperties.isRealtimeStopEnabled(), tradingProperties.getRealtimeStopInterval());
    }

    @PreDestroy
    public void stop() {
        executor.shutdown();
        try {
            // 等待进行中的平仓完成
            if (!executor.awaitTermination(15, TimeUnit.SECONDS)) {
                log.warn("[SL/TP Task] still running after 15s, giving up waiting");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** ScheduledExecutorService 的任务一旦抛异常就不再执行，必须兜住（如 DB 短暂不可用） */
    static Runnable guarded(String name, Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (Throwable t) {
                log.error("[SL/TP Task] {} check failed, will retry next round: {}", name, t.getMessage(), t);
            }
        };
    }

    public void checkStopLossTakeProfit() {
        List<Position> openPositions = positionManagementService.findAllOpenPositions();
        stopLossChecker.retainOnly(openPositions);
        if (openPositions.isEmpty()) {
            return;
        }

        for (Position position : openPositions) {
            // mid-bar close 标志：本任务与 RealtimeStopLossMonitor 是实盘 mid-bar 的平仓入口，
            // 任何触发 close 都应启动策略冷静期，和回测的 closedByStopOrTp 行为对齐。
            PositionManagementService.markMidBarClose();
            try {
                // 获取当前价格
                BigDecimal currentPrice = paperTradingService.getCurrentPrice(
                        position.getExchange(), position.getSymbol());
                if (currentPrice == null) {
                    continue;
                }

                boolean isShort = position.getSide() == PositionSide.SHORT;
                // 止损优先于止盈
                boolean triggered = stopLossChecker.checkStops(position, currentPrice, currentPrice);

                // 止盈检查（区分方向 + 分阶段优先）
                // ── 分阶段止盈（size1>0 即启用）：按 takeProfitStage 推进，
                //    Σ size = 100% → 末档扫尾全平；Σ size < 100% → 末档部分平剩 runner，
                //    runner 由后续止损族（固定止损 / SuperTrend / 峰值回撤）接管退出。
                // ── 单级止盈（旧逻辑）：分阶段未启用时保留向后兼容。
                if (!triggered) {
                    Strategy stratForTp = position.getStrategyId() != null
                            ? strategyRefMapper.selectById(position.getStrategyId()) : null;
                    if (stratForTp != null && isStagedTpEnabled(stratForTp)) {
                        triggered = handleStagedTakeProfit(position, currentPrice, isShort, stratForTp);
                    } else if (position.getTakeProfit() != null) {
                        boolean tpTriggered = isShort
                                ? currentPrice.compareTo(position.getTakeProfit()) <= 0
                                : currentPrice.compareTo(position.getTakeProfit()) >= 0;
                        if (tpTriggered) {
                            log.info("[SL/TP Task] Take profit triggered: {} {} side={} currentPrice={} takeProfit={}",
                                    position.getExchange(), position.getSymbol(), position.getSide(),
                                    currentPrice, position.getTakeProfit());
                            tradeExecutionService.executeClose(position);
                            triggered = true;
                        }
                    }
                }

                // 未触发止盈止损 → 持久化价格更新到数据库
                if (!triggered) {
                    positionManagementService.updateCurrentPrice(position);
                }

            } catch (Exception e) {
                log.error("[SL/TP Task] Error checking position {}: {}",
                        position.getId(), e.getMessage(), e);
            } finally {
                // 清理 mid-bar close 标志，避免线程池复用时标志泄露到其他任务
                PositionManagementService.clearMidBarCloseMark();
            }
        }
    }

    /**
     * 是否启用了分阶段止盈：size1 > 0 即启用，启用后与 takeProfitPct / atrTakeProfitMultiplier 互斥。
     */
    private boolean isStagedTpEnabled(Strategy s) {
        return s.getTakeProfitSize1() != null
                && s.getTakeProfitSize1().compareTo(BigDecimal.ZERO) > 0
                && s.getTakeProfitPct1() != null
                && s.getTakeProfitPct1().compareTo(BigDecimal.ZERO) > 0;
    }

    /**
     * 处理分阶段止盈：检查下一档是否触达，若触达则部分平 / 末档扫尾。
     * 「一次扫描只推进一级」：单根 K 线穿越多档时分多轮处理，避免跨阶段状态耦合。
     *
     * @return 本轮是否触发了平仓动作（true = 已触发，外层 triggered 置 true）
     */
    private boolean handleStagedTakeProfit(Position position, BigDecimal currentPrice,
                                            boolean isShort, Strategy strategy) {
        int currentStage = position.getTakeProfitStage() == null ? 0 : position.getTakeProfitStage();
        // 收集已配置的档（pct & size 均 > 0，且必须是连续前缀）
        java.util.List<BigDecimal> pcts  = new java.util.ArrayList<>(3);
        java.util.List<BigDecimal> sizes = new java.util.ArrayList<>(3);
        appendStageIfConfigured(pcts, sizes, strategy.getTakeProfitPct1(), strategy.getTakeProfitSize1());
        if (!pcts.isEmpty()) {
            appendStageIfConfigured(pcts, sizes, strategy.getTakeProfitPct2(), strategy.getTakeProfitSize2());
        }
        if (pcts.size() == 2) {
            appendStageIfConfigured(pcts, sizes, strategy.getTakeProfitPct3(), strategy.getTakeProfitSize3());
        }
        int totalStages = pcts.size();
        if (currentStage >= totalStages) return false;   // 全部档已触发完毕（理论上仓位已平）

        int nextStage = currentStage + 1;
        BigDecimal nextPct = pcts.get(currentStage)
                .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
        BigDecimal entry = position.getEntryPrice();
        BigDecimal trigger = isShort
                ? entry.multiply(BigDecimal.ONE.subtract(nextPct))
                : entry.multiply(BigDecimal.ONE.add(nextPct));

        boolean hit = isShort
                ? currentPrice.compareTo(trigger) <= 0
                : currentPrice.compareTo(trigger) >= 0;
        if (!hit) return false;

        boolean isLastConfigured = (nextStage == totalStages);
        BigDecimal sumSize = BigDecimal.ZERO;
        for (BigDecimal s : sizes) sumSize = sumSize.add(s);
        boolean sumIsFull = sumSize.compareTo(BigDecimal.valueOf(100)) >= 0;

        // 末档扫尾条件：是最后已配置档 + Σ ≥ 100% → 调 executeClose 平剩余全部；
        // 否则按 size_i × initialQuantity 计算 partialQty 走 executePartialClose
        if (isLastConfigured && sumIsFull) {
            log.info("[Staged TP] Last stage sweep: position={} stage {}->{} price={} trigger={}",
                    position.getId(), currentStage, nextStage, currentPrice, trigger);
            tradeExecutionService.executeClose(position);
            return true;
        }

        BigDecimal initialQty = position.getInitialQuantity() != null
                ? position.getInitialQuantity() : position.getQuantity();
        BigDecimal sizePct = sizes.get(currentStage)
                .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
        BigDecimal partialQty = initialQty.multiply(sizePct)
                .setScale(10, RoundingMode.HALF_UP);

        log.info("[Staged TP] Stage {}->{} triggered: position={} pct={}% size={}% price={} trigger={} partialQty={}",
                currentStage, nextStage, position.getId(),
                pcts.get(currentStage), sizes.get(currentStage),
                currentPrice, trigger, partialQty);

        tradeExecutionService.executePartialClose(position, partialQty, nextStage);
        return true;
    }

    private void appendStageIfConfigured(java.util.List<BigDecimal> pcts, java.util.List<BigDecimal> sizes,
                                          BigDecimal pct, BigDecimal size) {
        if (pct != null && pct.compareTo(BigDecimal.ZERO) > 0
                && size != null && size.compareTo(BigDecimal.ZERO) > 0) {
            pcts.add(pct);
            sizes.add(size);
        }
    }
}
