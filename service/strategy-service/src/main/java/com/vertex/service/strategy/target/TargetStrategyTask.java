package com.vertex.service.strategy.target;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * TARGET（4h 通道档位）策略的每分钟补偿任务。
 * <p>
 * 4h 收盘事件可能丢失（事件线程积压、重启、断线），调仓失败后也需要重新提交，
 * 所以每分钟把所有已启用的 TARGET 策略检查一遍：有未处理的已收盘 K 线就重新计算并提交，
 * 顺便检查“最近一根应已收盘的 4h K 线超过 5 分钟仍未入库”的告警。
 * 同一根 K 线被重复提交是安全的：订单服务按 last_bar_time 只处理未处理过的 K 线。
 * 启动后的补跑由 {@code StrategyStartupRecovery} 在数据预热完成后调用。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TargetStrategyTask {

    private final TargetStrategyProcessor processor;

    @Scheduled(fixedRate = 60_000L, initialDelay = 60_000L)
    public void compensate() {
        try {
            processor.processAllEnabled();
        } catch (Exception e) {
            log.error("[Target] 补偿任务执行失败，下一分钟重试: {}", e.getMessage(), e);
        }
    }
}
