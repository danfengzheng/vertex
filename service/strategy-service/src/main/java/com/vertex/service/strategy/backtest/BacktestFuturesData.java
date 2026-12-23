package com.vertex.service.strategy.backtest;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.source.rest.BinanceFuturesHistoryClient;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;

/**
 * 合约回测数据（合约收盘价与资金费率）加载规则。
 * <p>
 * 提取自 BacktestService.loadFuturesData，供快腿、慢腿和合并回测共用，规则与旧回测保持一致：
 * 首根缺失或缺失超过 max(2, 总数/100) 时视为合约数据不可用并退回现货价；最近一两根缺失允许沿用价差。
 * </p>
 */
@Slf4j
final class BacktestFuturesData {

    static final String SOURCE_SPOT = "SPOT";
    static final String SOURCE_FUTURES = "FUTURES";
    static final String SOURCE_SPOT_FALLBACK = "SPOT_FALLBACK";

    private BacktestFuturesData() {
    }

    record FuturesData(String source, Map<Long, BigDecimal> closes, NavigableMap<Long, BigDecimal> funding) {
        static FuturesData spot(String source) {
            return new FuturesData(source, Map.of(), Collections.emptyNavigableMap());
        }
    }

    static FuturesData load(BinanceFuturesHistoryClient client, boolean futures, String exchange,
                            String symbol, KLineInterval interval, long startTime, List<KLine> mainKlines) {
        return load(client, futures, exchange, symbol, interval, startTime, mainKlines, Set.of());
    }

    /**
     * @param filledOpenTimes 由短缺口补齐生成的 K 线开盘时间；这些根不需要合约价，
     *                        模拟时沿用上一根价差，不计入缺失比例，避免整段退回现货价。
     */
    static FuturesData load(BinanceFuturesHistoryClient client, boolean futures, String exchange,
                            String symbol, KLineInterval interval, long startTime, List<KLine> mainKlines,
                            Set<Long> filledOpenTimes) {
        if (!futures) return FuturesData.spot(SOURCE_SPOT);
        if (client == null || !"binance".equalsIgnoreCase(exchange)) {
            return FuturesData.spot(SOURCE_SPOT_FALLBACK);
        }
        List<Long> openTimes = mainKlines.stream()
                .filter(k -> k.getOpenTime() >= startTime && !Boolean.FALSE.equals(k.getClosed()))
                .map(KLine::getOpenTime)
                .filter(t -> filledOpenTimes == null || !filledOpenTimes.contains(t))
                .toList();
        if (openTimes.isEmpty()) return FuturesData.spot(SOURCE_SPOT_FALLBACK);
        try {
            Map<Long, BigDecimal> closes = client.closes(symbol, interval, openTimes);
            long missing = openTimes.stream().filter(t -> !closes.containsKey(t)).count();
            // 首根缺失时没有可沿用的价差；最近一两根可能尚未收盘，不算缺失
            if (!closes.containsKey(openTimes.get(0)) || missing > Math.max(2, openTimes.size() / 100)) {
                log.warn("[Backtest] futures K-lines incomplete: symbol={} missing={}/{}",
                        symbol, missing, openTimes.size());
                return FuturesData.spot(SOURCE_SPOT_FALLBACK);
            }
            return new FuturesData(SOURCE_FUTURES, closes, client.fundingRates(symbol,
                    startTime, openTimes.get(openTimes.size() - 1) + interval.getMillis()));
        } catch (Exception e) {
            log.warn("[Backtest] futures data unavailable, using spot prices: symbol={} err={}",
                    symbol, e.getMessage());
            return FuturesData.spot(SOURCE_SPOT_FALLBACK);
        }
    }
}
