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
     * 检查并预热策略所需数据（支持多周期）。
     * <p>
     * 按指标的有效周期分组，每个周期独立检查和补全。
     *
     * @param strategy 已启用的策略
     * @return 补全的 K 线数量，0 表示数据已充足无需补全
     */
    public int warmup(Strategy strategy) {
        if (StrategyType.isTarget(strategy.getStrategyType())) {
            return warmupTarget(strategy);
        }
        List<StrategyIndicatorConfig> configs = JSON.parseArray(
                strategy.getIndicatorConfigs(), StrategyIndicatorConfig.class);
        if (configs == null || configs.isEmpty()) {
            log.debug("[DataWarmup] Strategy '{}' has no indicator configs, skip.", strategy.getName());
            return 0;
        }

        // 1. 按周期分组，每组计算 max requiredDataPoints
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

        // 2. 每个周期独立检查和补全
        int totalBackfilled = 0;
        for (var entry : requiredByInterval.entrySet()) {
            totalBackfilled += warmupInterval(strategy, entry.getKey(), entry.getValue());
        }
        return totalBackfilled;
    }

    /**
     * TARGET（4h 通道档位）策略的预热：固定需要 4h K 线、至少 {@link ChannelTargetCalculator#WINDOW_SIZE} 根，
     * 不受 maxKlineHistory（500）限制。
     */
    private int warmupTarget(Strategy strategy) {
        int required = ChannelTargetCalculator.WINDOW_SIZE;
        List<KLine> existingData = klineStore.query(
                strategy.getExchange(), strategy.getSymbol(), KLineInterval.H4, null, null, required, false);
        int existingCount = existingData == null ? 0 : existingData.size();
        if (existingCount >= required) {
            long minOpen = existingData.stream().mapToLong(KLine::getOpenTime).min().orElse(0L);
            long maxOpen = existingData.stream().mapToLong(KLine::getOpenTime).max().orElse(0L);
            int filled = minOpen < maxOpen
                    ? quoteBackfillService.fillGapsInRange(
                            strategy.getExchange(), strategy.getSymbol(), KLineInterval.H4, minOpen, maxOpen)
                    : 0;
            log.info("[DataWarmup] TARGET strategy '{}' H4 data sufficient: {} K-lines available, filled {} gap bars.",
                    strategy.getName(), existingCount, filled);
            return filled;
        }
        log.info("[DataWarmup] TARGET strategy '{}' H4 data insufficient: {}/{}, starting backfill...",
                strategy.getName(), existingCount, required);
        return backfillViaRest(strategy, KLineInterval.H4, required);
    }

    /**
     * 预热单个周期的K线数据。
     * <p>
     * fetchSize 与 {@link com.vertex.service.strategy.engine.StrategyEngineService} 的查询量对齐：
     * {@code min(required × warmupMultiplier + 10, maxKlineHistory)}
     * 确保重启后 EMA/MACD 等状态型指标的冷启动基准与回测完全一致，避免信号时间偏差。
     */
    private int warmupInterval(Strategy strategy, KLineInterval interval, int requiredDataPoints) {
        int warmupMultiplier = properties.getEngine().getWarmupMultiplier();
        int maxKlineHistory  = properties.getEngine().getMaxKlineHistory();
        // 与 StrategyEngineService 查询量完全对齐
        int fetchSize = Math.min(requiredDataPoints * warmupMultiplier + 10, maxKlineHistory);

        // 查询 RocksDB 中现有数据量
        List<KLine> existingData = klineStore.query(
                strategy.getExchange(),
                strategy.getSymbol(),
                interval,
                null, null,
                fetchSize,
                false  // 降序查最新
        );

        int existingCount = existingData.size();

        if (existingCount >= fetchSize) {
            log.info("[DataWarmup] Strategy '{}' interval {} data sufficient: {}/{} K-lines available, filling any gaps in range.",
                    strategy.getName(), interval.getCode(), existingCount, fetchSize);
            long minOpen = existingData.stream().mapToLong(KLine::getOpenTime).min().orElse(0L);
            long maxOpen = existingData.stream().mapToLong(KLine::getOpenTime).max().orElse(0L);
            if (minOpen < maxOpen) {
                int filled = quoteBackfillService.fillGapsInRange(
                        strategy.getExchange(), strategy.getSymbol(), interval, minOpen, maxOpen);
                if (filled > 0) {
                    log.info("[DataWarmup] Strategy '{}' interval {} filled {} gap bars.", strategy.getName(), interval.getCode(), filled);
                }
                return filled;
            }
            return 0;
        }

        log.info("[DataWarmup] Strategy '{}' interval {} data insufficient: {}/{} "
                        + "(required={} × warmup={} + 10, capped at {}), starting backfill...",
                strategy.getName(), interval.getCode(), existingCount, fetchSize,
                requiredDataPoints, warmupMultiplier, maxKlineHistory);

        return backfillViaRest(strategy, interval, fetchSize);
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
