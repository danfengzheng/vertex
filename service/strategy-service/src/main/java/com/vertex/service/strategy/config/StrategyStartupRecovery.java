package com.vertex.service.strategy.config;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.vertex.model.dto.strategy.StrategyIndicatorConfig;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.service.quote.source.QuoteDataSource;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.service.StrategyDataWarmupService;
import com.vertex.service.strategy.service.StrategyDataWarmupService.WarmupHold;
import com.vertex.service.strategy.target.TargetStrategyProcessor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

/**
 * 系统启动时自动恢复已启用策略的行情订阅和数据预热。
 * <p>
 * 当系统重启后，之前启用的策略需要：
 * 1. 重新建立 WebSocket 连接并订阅对应交易对
 * 2. 检查 RocksDB 中的 K 线历史数据是否满足指标计算需求，不足则通过 REST API 自动补全
 * <p>
 * 本组件在 ApplicationReadyEvent 阶段（所有 Bean 初始化完成后）执行恢复逻辑。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StrategyStartupRecovery {

    private final StrategyMapper strategyMapper;
    private final List<QuoteDataSource> dataSources;
    private final StrategyDataWarmupService dataWarmupService;
    /** TARGET 策略启动后补跑一次错过的 4h K 线 */
    private final TargetStrategyProcessor targetStrategyProcessor;

    private Executor warmupExecutor = task -> {
        Thread thread = new Thread(task, "kline-warmup");
        thread.setDaemon(true);
        thread.start();
    };

    /** 仅测试使用：改成同步执行 */
    public void setWarmupExecutor(Executor warmupExecutor) {
        this.warmupExecutor = warmupExecutor;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverSubscriptions() {
        log.info("[StartupRecovery] Checking for enabled strategies to recover subscriptions...");

        // 1. 查询所有已启用的策略
        LambdaQueryWrapper<Strategy> wrapper = new LambdaQueryWrapper<Strategy>()
                .eq(Strategy::getEnabled, 1)
                .eq(Strategy::getDeleted, 0);
        List<Strategy> enabledStrategies = strategyMapper.selectList(wrapper);

        if (enabledStrategies.isEmpty()) {
            log.info("[StartupRecovery] No enabled strategies found, skip.");
            return;
        }

        log.info("[StartupRecovery] Found {} enabled strategies, recovering...",
                enabledStrategies.size());

        // 订阅之前就把要预热的周期全部标记为“补数中”：订阅后到预热轮到它之前，到来的收盘事件不能用有洞的数据评估
        List<WarmupHold> holds = new ArrayList<>();
        boolean handedOver = false;
        try {
            for (Strategy strategy : enabledStrategies) {
                holds.add(dataWarmupService.hold(strategy));
            }
            subscribeAll(enabledStrategies);
            // 预热可能要补几个月的数据，放到单独线程，不拖住 ApplicationReadyEvent 上的其他监听器（如止损检查）
            warmupExecutor.execute(() -> warmupAndCatchUp(enabledStrategies, holds));
            handedOver = true;
        } finally {
            if (!handedOver) {
                releaseAll(holds);
            }
        }
    }

    private void subscribeAll(List<Strategy> enabledStrategies) {
        // 2. 按交易所分组，同一交易所只建立一次连接
        Map<String, List<Strategy>> groupByExchange = enabledStrategies.stream()
                .collect(Collectors.groupingBy(s -> s.getExchange().toLowerCase()));

        for (Map.Entry<String, List<Strategy>> entry : groupByExchange.entrySet()) {
            String exchange = entry.getKey();
            List<Strategy> strategies = entry.getValue();

            try {
                recoverExchange(exchange, strategies);
            } catch (Exception e) {
                log.error("[StartupRecovery] Failed to recover subscriptions for exchange '{}': {}",
                        exchange, e.getMessage(), e);
            }
        }

        log.info("[StartupRecovery] Subscription recovery completed, starting data warmup...");
    }

    private static void releaseAll(List<WarmupHold> holds) {
        holds.stream().filter(Objects::nonNull).forEach(WarmupHold::close);
    }

    private void warmupAndCatchUp(List<Strategy> enabledStrategies, List<WarmupHold> holds) {
        long startedAt = System.currentTimeMillis();
        // 3. 数据预热：补齐到最后一根已收盘的 K 线
        int totalBackfilled = 0;
        try {
            for (int i = 0; i < enabledStrategies.size(); i++) {
                Strategy strategy = enabledStrategies.get(i);
                try (WarmupHold hold = holds.get(i)) {
                    totalBackfilled += dataWarmupService.warmup(strategy, hold);
                } catch (Exception e) {
                    log.error("[StartupRecovery] Data warmup failed for strategy '{}': {}",
                            strategy.getName(), e.getMessage(), e);
                }
            }
        } finally {
            releaseAll(holds);
        }

        if (totalBackfilled > 0) {
            log.info("[StartupRecovery] Data warmup completed, {} K-lines backfilled in total.",
                    totalBackfilled);
        } else {
            log.info("[StartupRecovery] Data warmup completed, all strategies have sufficient data.");
        }

        // 4. TARGET 策略：订阅和数据预热都已就绪，补跑停机期间错过的 4h K 线
        try {
            targetStrategyProcessor.processAllEnabled();
        } catch (Exception e) {
            log.error("[StartupRecovery] TARGET catch-up failed, the minute task will retry: {}", e.getMessage(), e);
        }

        log.info("[StartupRecovery] Full recovery completed in {} ms.", System.currentTimeMillis() - startedAt);
    }

    /**
     * 恢复单个交易所的连接和订阅（支持多周期指标）
     */
    private void recoverExchange(String exchange, List<Strategy> strategies) {
        QuoteDataSource ds = dataSources.stream()
                .filter(d -> exchange.equalsIgnoreCase(d.exchangeCode()))
                .findFirst()
                .orElse(null);

        if (ds == null) {
            log.warn("[StartupRecovery] No data source found for exchange: {}", exchange);
            return;
        }

        // 1. 如果未连接，自动启动
        if (!ds.isConnected()) {
            log.info("[StartupRecovery] Starting data source '{}'...", ds.exchangeCode());
            try {
                ds.start();
            } catch (Exception e) {
                // 后台会继续重连；订阅照常登记，连上后由数据源统一订阅
                log.error("[StartupRecovery] Data source '{}' failed to start, registering subscriptions anyway: {}",
                        ds.exchangeCode(), e.getMessage());
            }
        }

        // 2. 获取当前已有的订阅，避免重复
        Set<String> existingSubscriptions = ds.getSubscriptions().stream()
                .map(sub -> sub.get("symbol") + ":" + sub.get("interval"))
                .collect(Collectors.toSet());

        // 3. 遍历策略的所有指标周期，构建完整的订阅列表（按 symbol+interval 调用即可）
        // 数据源侧：日 K 以下合并为 trade 流（每 symbol 一条），≥1D 才按周期订阅 kline
        Set<String> toSubscribe = new LinkedHashSet<>();
        for (Strategy strategy : strategies) {
            Set<KLineInterval> allIntervals = collectAllIntervals(strategy);
            for (KLineInterval iv : allIntervals) {
                String key = strategy.getSymbol() + ":" + iv.name();
                if (!existingSubscriptions.contains(key) && toSubscribe.add(key)) {
                    log.info("[StartupRecovery] Subscribing {}:{} on {}",
                            strategy.getSymbol(), iv.getCode(), ds.exchangeCode());
                    try {
                        ds.subscribe(strategy.getSymbol(), iv);
                    } catch (Exception e) {
                        log.error("[StartupRecovery] Failed to subscribe {}:{} on {}: {}",
                                strategy.getSymbol(), iv.getCode(),
                                ds.exchangeCode(), e.getMessage());
                    }
                }
            }
        }

        if (toSubscribe.isEmpty()) {
            log.info("[StartupRecovery] All subscriptions for '{}' already active, nothing to recover.",
                    ds.exchangeCode());
        } else {
            log.info("[StartupRecovery] Recovered {} subscriptions for '{}'.",
                    toSubscribe.size(), ds.exchangeCode());
        }
    }

    /** 收集策略所有用到的K线周期（含指标自定义周期，去重） */
    private Set<KLineInterval> collectAllIntervals(Strategy strategy) {
        Set<KLineInterval> intervals = new HashSet<>();
        intervals.add(strategy.getInterval());
        if (StrategyType.isTarget(strategy.getStrategyType())) {
            // TARGET 策略只用主周期 4h，没有指标周期
            return intervals;
        }
        List<StrategyIndicatorConfig> configs = JSON.parseArray(
                strategy.getIndicatorConfigs(), StrategyIndicatorConfig.class);
        if (configs != null) {
            for (StrategyIndicatorConfig c : configs) {
                intervals.add(c.getInterval() != null ? c.getInterval() : strategy.getInterval());
            }
        }
        return intervals;
    }
}
