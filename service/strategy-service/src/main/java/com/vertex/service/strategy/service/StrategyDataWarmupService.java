package com.vertex.service.strategy.service;

import com.alibaba.fastjson2.JSON;
import com.vertex.model.dto.strategy.StrategyIndicatorConfig;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.service.quote.service.QuoteBackfillService;
import com.vertex.service.quote.source.rest.KLineRestClient;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.config.StrategyProperties;
import com.vertex.service.strategy.indicator.IndicatorRegistry;
import com.vertex.service.strategy.indicator.TechnicalIndicator;
import com.vertex.service.strategy.target.ChannelTargetCalculator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 策略数据预热服务
 * <p>
 * 检查已启用策略所需的 K 线历史数据是否充足：
 * 1. 从 RocksDB 查询当前数据量
 * 2. 与指标所需的 requiredDataPoints 比较
 * 3. 不足时通过 REST API 拉取历史数据补全到 RocksDB
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StrategyDataWarmupService {

    private final KLineStore klineStore;
    private final IndicatorRegistry indicatorRegistry;
    private final List<KLineRestClient> restClients;
    private final StrategyProperties properties;
    private final QuoteBackfillService quoteBackfillService;

    /**
     * 预热期间的“补数中”标记。订阅之前取得，每个周期预热完成或失败后解除；
     * close 解除剩下的全部，异常路径靠它保证不留下永久标记。
     */
    public static final class WarmupHold implements AutoCloseable {
        private final Map<KLineInterval, Runnable> releases = new ConcurrentHashMap<>();

        private void release(KLineInterval interval) {
            Runnable release = releases.remove(interval);
            if (release != null) {
                release.run();
            }
        }

        @Override
        public void close() {
            List.copyOf(releases.keySet()).forEach(this::release);
        }
    }

    /** 把本次要预热的全部周期标记为“补数中”。策略配置无法解析时返回空标记，错误留给 warmup 报。 */
    public WarmupHold hold(Strategy strategy) {
        WarmupHold hold = new WarmupHold();
        try {
            for (KLineInterval interval : requiredBars(strategy).keySet()) {
                Runnable release = quoteBackfillService.hold(strategy.getExchange(), strategy.getSymbol(), interval);
                if (release != null) {
                    hold.releases.put(interval, release);
                }
            }
        } catch (Exception e) {
            log.warn("[DataWarmup] Cannot mark intervals of strategy '{}': {}", strategy.getName(), e.getMessage());
        }
        return hold;
    }

    /**
     * 检查并预热策略所需数据（支持多周期）。
     * <p>
     * 按指标的有效周期分组，每个周期独立检查和补全。
     *
     * @param strategy 已启用的策略
     * @return 补全的 K 线数量，0 表示数据已充足无需补全
     */
    public int warmup(Strategy strategy) {
        try (WarmupHold hold = hold(strategy)) {
            return warmup(strategy, hold);
        }
    }

    /** 同 {@link #warmup(Strategy)}，使用订阅之前已经取得的标记，逐个周期解除。 */
    public int warmup(Strategy strategy, WarmupHold hold) {
        int totalBackfilled = 0;
        for (var entry : requiredBars(strategy).entrySet()) {
            try {
                totalBackfilled += ensureBars(strategy, entry.getKey(), entry.getValue());
            } catch (Exception e) {
                log.error("[DataWarmup] Strategy '{}' interval {} failed: {}",
                        strategy.getName(), entry.getKey().getCode(), e.getMessage(), e);
            } finally {
                if (hold != null) {
                    hold.release(entry.getKey());
                }
            }
        }
        return totalBackfilled;
    }

    /**
     * 各周期需要的 K 线根数。
     * <p>
     * 信号策略的根数与 {@link com.vertex.service.strategy.engine.StrategyEngineService} 的查询量对齐：
     * {@code min(required × warmupMultiplier + 10, maxKlineHistory)}
     * 确保重启后 EMA/MACD 等状态型指标的冷启动基准与回测完全一致，避免信号时间偏差。
     */
    private Map<KLineInterval, Integer> requiredBars(Strategy strategy) {
        if (StrategyType.isTarget(strategy.getStrategyType())) {
            return Map.of(KLineInterval.H4, ChannelTargetCalculator.WINDOW_SIZE);
        }
        List<StrategyIndicatorConfig> configs = JSON.parseArray(
                strategy.getIndicatorConfigs(), StrategyIndicatorConfig.class);
        if (configs == null || configs.isEmpty()) {
            log.debug("[DataWarmup] Strategy '{}' has no indicator configs, skip.", strategy.getName());
            return Map.of();
        }

        // 按周期分组，每组计算 max requiredDataPoints
        Map<KLineInterval, Integer> requiredByInterval = new HashMap<>();
        for (StrategyIndicatorConfig config : configs) {
            KLineInterval iv = config.getInterval() != null
                    ? config.getInterval() : strategy.getInterval();
            try {
                TechnicalIndicator ind = indicatorRegistry.get(config.getIndicatorType());
                int required = ind.requiredDataPoints(config.getParams());
                requiredByInterval.merge(iv, required, Math::max);
            } catch (Exception e) {
                log.warn("[DataWarmup] Unknown indicator type '{}' in strategy '{}'",
                        config.getIndicatorType(), strategy.getName());
                requiredByInterval.merge(iv, 50, Math::max);
            }
        }

        int warmupMultiplier = properties.getEngine().getWarmupMultiplier();
        int maxKlineHistory = properties.getEngine().getMaxKlineHistory();
        requiredByInterval.replaceAll((iv, required) -> Math.min(required * warmupMultiplier + 10, maxKlineHistory));
        return requiredByInterval;
    }

    /**
     * 保证本地数据足够 required 根、且从现有最早一根到最后一根已收盘 K 线之间没有缺口。
     * 只看“库里最晚一根”会漏掉停机期间的空档。
     */
    private int ensureBars(Strategy strategy, KLineInterval interval, int required) {
        List<KLine> existing = klineStore.query(strategy.getExchange(), strategy.getSymbol(), interval,
                null, null, required, false);
        int count = existing == null ? 0 : existing.size();
        long minOpen = count == 0 ? Long.MAX_VALUE
                : existing.stream().mapToLong(KLine::getOpenTime).min().orElse(Long.MAX_VALUE);

        if (quoteBackfillService.supportsCatchUp(strategy.getExchange())) {
            long from = minOpen;
            if (count < required) {
                // 根数不够：至少从 required 根之前拉起（多留两根给未收盘和边界）
                from = Math.min(from, System.currentTimeMillis() - (required + 2L) * interval.getMillis());
            }
            int written = quoteBackfillService.catchUp(
                    strategy.getExchange(), strategy.getSymbol(), interval, from);
            log.info("[DataWarmup] Strategy '{}' interval {}: {}/{} K-lines before warmup, {} written.",
                    strategy.getName(), interval.getCode(), count, required, written);
            return written;
        }

        // OKX：REST 不支持按区间正向翻页，沿用原做法
        if (count >= required) {
            long maxOpen = existing.stream().mapToLong(KLine::getOpenTime).max().orElse(0L);
            return minOpen < maxOpen ? quoteBackfillService.fillGapsInRange(
                    strategy.getExchange(), strategy.getSymbol(), interval, minOpen, maxOpen) : 0;
        }
        return backfillViaRest(strategy, interval, required);
    }

    /**
     * 通过 REST 接口拉取指定周期的最近 N 条 K 线并存入 RocksDB
     */
    private int backfillViaRest(Strategy strategy, KLineInterval interval, int limit) {
        try {
            KLineRestClient client = restClients.stream()
                    .filter(c -> strategy.getExchange().equalsIgnoreCase(c.exchangeCode()))
                    .findFirst()
                    .orElse(null);

            if (client == null) {
                log.warn("[DataWarmup] No REST client found for exchange '{}', skip backfill.",
                        strategy.getExchange());
                return 0;
            }

            // REST API 单次限制（OKX=300, Binance=1000），分批拉取
            int batchLimit = "okx".equalsIgnoreCase(strategy.getExchange()) ? 300 : 1000;
            int remaining = limit;
            int totalFetched = 0;
            Long endTime = null; // 从最新开始向前查

            while (remaining > 0) {
                int batch = Math.min(remaining, batchLimit);
                List<KLine> klines = client.fetchKLines(
                        strategy.getSymbol(),
                        interval,
                        null,    // startTime: null 表示由 endTime 向前
                        endTime,
                        batch
                );

                if (klines.isEmpty()) {
                    break;
                }

                // 只写入缺失的 bar，不覆盖已有（trade 聚合数据优先）
                List<KLine> inserted = klineStore.saveBatchFillingGapsOnly(klines);
                totalFetched += inserted.size();
                remaining -= klines.size();

                // 更新游标：取最早一条的 openTime - 1 作为下一批的 endTime
                long earliestTime = klines.stream()
                        .mapToLong(KLine::getOpenTime)
                        .min()
                        .orElse(0);
                endTime = earliestTime - 1;

                // 如果返回数量少于请求数量，说明已无更多数据
                if (klines.size() < batch) {
                    break;
                }
            }

            log.info("[DataWarmup] Strategy '{}' backfill completed: {} K-lines inserted (gaps only) for {}:{} on {}.",
                    strategy.getName(), totalFetched,
                    strategy.getSymbol(), interval.getCode(),
                    strategy.getExchange());

            return totalFetched;
        } catch (Exception e) {
            log.error("[DataWarmup] Backfill failed for strategy '{}' interval {}: {}",
                    strategy.getName(), interval.getCode(), e.getMessage(), e);
            return 0;
        }
    }
}
