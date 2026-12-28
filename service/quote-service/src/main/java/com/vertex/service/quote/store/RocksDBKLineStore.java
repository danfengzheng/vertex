package com.vertex.service.quote.store;

import com.alibaba.fastjson2.JSON;
import com.vertex.common.core.GlobalError;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.rocksdb.RocksDBException;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 基于 RocksDB 的 K线存储实现
 * <p>
 * Key 设计：{exchange}:{symbol}:{interval}:{openTime(固定19位)}
 * 示例：binance:BTC-USDT:1h:0000001706745600000
 */
@Slf4j
@RequiredArgsConstructor
public class RocksDBKLineStore implements KLineStore {

    private static final int TIMESTAMP_LENGTH = 19;

    private final RocksDBManager rocksDBManager;

    @Override
    public synchronized void save(KLine kline) {
        try {
            String key = buildKey(kline);
            byte[] value = JSON.toJSONBytes(kline);
            rocksDBManager.put(key, value);
        } catch (RocksDBException e) {
            log.error("Failed to save KLine: {}", kline, e);
            throw new BizException(GlobalError.KLINE_STORE_ERROR);
        }
    }

    @Override
    public synchronized void saveBatch(List<KLine> klines) {
        try {
            Map<String, byte[]> entries = new LinkedHashMap<>();
            for (KLine kline : klines) {
                entries.put(buildKey(kline), JSON.toJSONBytes(kline));
            }
            rocksDBManager.putBatch(entries);
        } catch (RocksDBException e) {
            log.error("Failed to save KLine batch, size: {}", klines.size(), e);
            throw new BizException(GlobalError.KLINE_STORE_ERROR);
        }
    }

    @Override
    public synchronized List<KLine> saveBatchFillingGapsOnly(List<KLine> klines) {
        if (klines == null || klines.isEmpty()) {
            return Collections.emptyList();
        }
        KLine first = klines.get(0);
        String exchange = first.getExchange();
        String symbol = first.getSymbol();
        KLineInterval interval = first.getInterval();
        long minOpen = klines.stream().mapToLong(KLine::getOpenTime).min().orElse(0);
        long maxOpen = klines.stream().mapToLong(KLine::getOpenTime).max().orElse(0);
        List<KLine> existing = query(exchange, symbol, interval, minOpen, maxOpen, Integer.MAX_VALUE, true);
        Set<Long> existingOpenTimes = existing.stream().map(KLine::getOpenTime).collect(Collectors.toSet());
        Set<Long> unclosedOpenTimes = existing.stream()
                .filter(k -> !Boolean.TRUE.equals(k.getClosed()))
                .map(KLine::getOpenTime)
                .collect(Collectors.toSet());
        List<KLine> toWrite = klines.stream()
                .filter(k -> !existingOpenTimes.contains(k.getOpenTime()) || unclosedOpenTimes.contains(k.getOpenTime()))
                .collect(Collectors.toList());
        if (toWrite.isEmpty()) {
            return Collections.emptyList();
        }
        saveBatch(toWrite);
        return toWrite;
    }

    @Override
    public List<KLine> query(String exchange, String symbol, KLineInterval interval,
                             Long startTime, Long endTime, int limit, boolean ascending) {
        String prefix = buildPrefix(exchange, symbol, interval);
        String startKey = startTime != null ? prefix + padTimestamp(startTime) : null;
        String endKey = endTime != null ? prefix + padTimestamp(endTime) : null;

        List<Map.Entry<String, byte[]>> entries = ascending
                ? rocksDBManager.rangeQuery(prefix, startKey, endKey, limit)
                : rocksDBManager.rangeQueryReverse(prefix, startKey, endKey, limit);

        return entries.stream()
                .map(entry -> JSON.parseObject(entry.getValue(), KLine.class))
                .collect(Collectors.toList());
    }

    @Override
    public KLine getLatest(String exchange, String symbol, KLineInterval interval) {
        String prefix = buildPrefix(exchange, symbol, interval);
        Map.Entry<String, byte[]> entry = rocksDBManager.getLatest(prefix);
        if (entry == null) {
            return null;
        }
        return JSON.parseObject(entry.getValue(), KLine.class);
    }

    /**
     * 构建完整 Key
     */
    private String buildKey(KLine kline) {
        return buildPrefix(kline.getExchange(), kline.getSymbol(), kline.getInterval())
                + padTimestamp(kline.getOpenTime());
    }

    /**
     * 构建 Key 前缀（不含时间戳）
     */
    private String buildPrefix(String exchange, String symbol, KLineInterval interval) {
        return exchange + ":" + symbol + ":" + interval.getCode() + ":";
    }

    /**
     * 将时间戳填充为固定 19 位字符串，保证字典序 = 时间序
     */
    private String padTimestamp(long timestamp) {
        return String.format("%0" + TIMESTAMP_LENGTH + "d", timestamp);
    }
}
