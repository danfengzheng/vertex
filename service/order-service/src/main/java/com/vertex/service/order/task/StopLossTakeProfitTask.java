package com.vertex.service.order.task;

import com.vertex.model.entity.trading.Position;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.service.impl.PaperTradingService;
import com.vertex.service.order.service.impl.PositionManagementService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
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
 * 两次轮询之间的止损止盈由 {@link RealtimeStopLossMonitor} 按行情推送检查，本任务作为兜底。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "vertex.trading", name = "enabled", havingValue = "true")
public class StopLossTakeProfitTask {

    /** 交易设置表的覆盖值；未部署时全部用 yaml */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.api.config.ITradingConfig tradingConfig = com.vertex.api.config.ITradingConfig.YAML_ONLY;

    private final PositionManagementService positionManagementService;
    private final PaperTradingService paperTradingService;
    private final StopLossChecker stopLossChecker;
    private final TakeProfitChecker takeProfitChecker;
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
        // 实时检查始终调度，开关由监控器每次执行时判断，可以热切换
        long tickMs = tradingProperties.getRealtimeStopInterval();
        executor.scheduleWithFixedDelay(guarded("realtime", realtimeStopLossMonitor::processPending),
                0, tickMs, TimeUnit.MILLISECONDS);
        log.info("[SL/TP Task] started: pollMs={} realtimeEnabled={} realtimeMs={}", pollMs,
                tradingConfig.current().realtimeStop(tradingProperties.isRealtimeStopEnabled()), tickMs);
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
        takeProfitChecker.retainOnly(openPositions);
        if (openPositions.isEmpty()) {
            return;
        }

        for (Position position : openPositions) {
            try {
                // 获取当前价格
                BigDecimal currentPrice = paperTradingService.getCurrentPrice(
                        position.getExchange(), position.getSymbol());
                if (currentPrice == null) {
                    continue;
                }

                // 止损优先于止盈
                boolean triggered = stopLossChecker.checkStops(position, currentPrice, currentPrice)
                        || takeProfitChecker.checkTakeProfit(position, currentPrice, currentPrice);

                // 未触发止盈止损 → 持久化价格更新到数据库
                if (!triggered) {
                    positionManagementService.updateCurrentPrice(position);
                }

            } catch (Exception e) {
                log.error("[SL/TP Task] Error checking position {}: {}",
                        position.getId(), e.getMessage(), e);
            }
        }
    }
}
