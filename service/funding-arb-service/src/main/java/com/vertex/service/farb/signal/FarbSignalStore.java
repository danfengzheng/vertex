package com.vertex.service.farb.signal;

import com.alibaba.fastjson2.JSON;
import com.vertex.service.quote.store.RocksDBManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.rocksdb.RocksDBException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 资金费套利 - 信号时序 RocksDB 持久化层。
 * <p>
 * 复用 quote-service 的 {@link RocksDBManager}（单 CF + key 前缀分区），对齐 AiAnalysisStore 模板。
 * <pre>
 *   farb:funding:{symbol:12}:{settleTs:8}   → JSON {rate, intervalHours}
 *   farb:prem:{symbol:12}:{ts:8}            → JSON {markPrice, indexPrice, fundingRate, nextSettleTs}
 *   farb:oi:{symbol:12}:{ts:8}              → JSON {openInterest}
 *   farb:lsr:{symbol:12}:{ts:8}             → JSON {longShortRatio, longQty, shortQty}
 *   farb:tbsr:{symbol:12}:{ts:8}            → JSON {buyVol, sellVol}
 *   farb:vol:{symbol:12}:{ts:8}             → JSON {vol24h, vol72h, vol7d}
 * </pre>
 * <b>Key 设计要点</b>：symbol padding 到 12 字符 + 时间戳 big-endian 10 位十进制补零，
 * 保证字典序 = 时间序，range scan 天然对齐。
 * </p>
 *
 * @see com.vertex.service.farb.signal.FarbDataCollector
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FarbSignalStore {

    public static final String PFX_FUNDING = "farb:funding:";
    public static final String PFX_PREM    = "farb:prem:";
    public static final String PFX_OI      = "farb:oi:";
    public static final String PFX_LSR     = "farb:lsr:";
    public static final String PFX_TBSR    = "farb:tbsr:";
    public static final String PFX_VOL     = "farb:vol:";

    /** symbol padding 长度（BTCUSDT=7 → 补 5 空格；LONGSYMBOLUSDT=14 → 截断到 12 也可，取决于业务）*/
    static final int SYMBOL_PAD = 12;
    /** timestamp（ms）十进制补零长度：1970-2099 都是 13 位；用 15 位留缓冲 */
    static final int TS_WIDTH = 15;

    private final RocksDBManager rocksDB;

    // ─── 写入 ────────────────────────────────────────────────────────────────

    public void save(String prefix, String symbol, long ts, Object value) {
        String key = key(prefix, symbol, ts);
        try {
            rocksDB.put(key, JSON.toJSONBytes(value));
        } catch (RocksDBException e) {
            log.warn("[FarbSignalStore] save failed key={} err={}", key, e.getMessage());
        }
    }

    // ─── 精确点查 ────────────────────────────────────────────────────────────

    public <T> T get(String prefix, String symbol, long ts, Class<T> clazz) {
        String key = key(prefix, symbol, ts);
        try {
            byte[] bytes = rocksDB.get(key);
            return bytes == null ? null : JSON.parseObject(bytes, clazz);
        } catch (RocksDBException e) {
            log.warn("[FarbSignalStore] get failed key={} err={}", key, e.getMessage());
            return null;
        }
    }

    // ─── 按 symbol range scan ────────────────────────────────────────────────

    /**
     * 按时间倒序拉最近 N 条，返回结果按时间升序（与旧实现一致）。
     * <p>用 {@link RocksDBManager#rangeQueryReverse(String, String, String, int) 反向查询} 只读
     * 最近 limit 条（不再全量拉取），再反转为升序。解析失败的条目跳过，不向前补足。</p>
     */
    public <T> List<T> scanRecent(String prefix, String symbol, int limit, Class<T> clazz) {
        if (limit <= 0) {
            return List.of();
        }
        String startKey = key(prefix, symbol, 0L);
        String endKey   = key(prefix, symbol, Long.MAX_VALUE);
        // 反向查询返回「新 → 旧」最近 limit 条
        List<Map.Entry<String, byte[]>> raw = rocksDB.rangeQueryReverse(
                prefix + pad(symbol) + ":", startKey, endKey, limit);
        // 反转为升序，保证与旧实现顺序一致
        List<T> results = new ArrayList<>(raw.size());
        for (int i = raw.size() - 1; i >= 0; i--) {
            try {
                results.add(JSON.parseObject(raw.get(i).getValue(), clazz));
            } catch (Exception ex) {
                log.warn("[FarbSignalStore] parse failed key={}", raw.get(i).getKey());
            }
        }
        return results;
    }

    /**
     * 按时间范围拉。
     */
    public <T> List<T> scanByRange(String prefix, String symbol, long fromTs, long toTs, Class<T> clazz) {
        String startKey = key(prefix, symbol, fromTs);
        String endKey   = key(prefix, symbol, toTs);
        List<Map.Entry<String, byte[]>> raw = rocksDB.rangeQuery(prefix + pad(symbol) + ":",
                startKey, endKey, Integer.MAX_VALUE);
        List<T> results = new ArrayList<>(raw.size());
        for (var e : raw) {
            try {
                results.add(JSON.parseObject(e.getValue(), clazz));
            } catch (Exception ex) {
                log.warn("[FarbSignalStore] parse failed key={}", e.getKey());
            }
        }
        return results;
    }

    /**
     * 按时间范围拉，同时返回 timestamp（从 key 尾部提取）。
     * 用于回测：需要真实结算时间戳而非近似。
     */
    public <T> List<TsValue<T>> scanByRangeWithTs(String prefix, String symbol,
                                                    long fromTs, long toTs, Class<T> clazz) {
        String startKey = key(prefix, symbol, fromTs);
        String endKey   = key(prefix, symbol, toTs);
        List<Map.Entry<String, byte[]>> raw = rocksDB.rangeQuery(prefix + pad(symbol) + ":",
                startKey, endKey, Integer.MAX_VALUE);
        List<TsValue<T>> results = new ArrayList<>(raw.size());
        for (var e : raw) {
            try {
                long ts = extractTs(e.getKey());
                results.add(new TsValue<>(ts, JSON.parseObject(e.getValue(), clazz)));
            } catch (Exception ex) {
                log.warn("[FarbSignalStore] parse failed key={}", e.getKey());
            }
        }
        return results;
    }

    /** 带时间戳的返回条目 */
    public record TsValue<T>(long ts, T value) {}

    // ─── 清理 ────────────────────────────────────────────────────────────────

    /**
     * 删除 prefix 下时间戳 &lt; olderThan 的数据。
     * <p>
     * 流式清理：走 {@link RocksDBManager#forEachKey} 只按 key 遍历（不读 value），任意时刻堆内
     * 最多保留一批待删 key（每批 1000 条，用 WriteBatch 提交）。每个 key 先严格校验格式，不合法就
     * 计数并跳过（不删除、不参与跳跃判断）；合法且未过期时直接 seek 到该 symbol 的下一个，避免扫完
     * 未过期数据。边界不变（只删 ts &lt; olderThan、不越过 prefix），返回实际删除条数。
     * </p>
     */
    public int purgeExpired(String prefix, long olderThanMs) {
        int[] invalidCount = new int[1];

        int deleted;
        try {
            deleted = rocksDB.forEachKey(prefix, 1000, cursor -> {
                String key = cursor.key();
                ParsedKey pk = parseKey(prefix, key);
                if (pk == null) {
                    invalidCount[0]++;
                    return false; // 非法 key：跳过，不删除也不跳跃
                }
                if (pk.ts() < olderThanMs) {
                    return true; // 过期：删除
                }
                // 合法且未过期：该 symbol 内后续 key 只会更新，直接跳到下一个 symbol
                cursor.seekTo(prefix + nextSymbol(pk.symbol()));
                return false;
            });
        } catch (Exception ex) {
            log.error("[FarbSignalStore] purge failed prefix={} err={}", prefix, ex.getMessage());
            throw new IllegalStateException("purge failed prefix=" + prefix, ex);
        }

        if (invalidCount[0] > 0) {
            log.warn("[FarbSignalStore] purge skipped {} invalid key(s) under prefix={}",
                    invalidCount[0], prefix);
        }
        if (deleted > 0) {
            log.info("[FarbSignalStore] purged {} entries under prefix={} olderThan={}",
                    deleted, prefix, olderThanMs);
        }
        return deleted;
    }

    /** 严格解析后的合法 key。 */
    private record ParsedKey(String symbol, long ts) {}

    /**
     * 严格校验并解析 key：以 prefix 开头、总长度恰好 = prefix + 12(symbol) + 1(':') + 15(ts)、
     * 分隔符为 ':'、末 15 位全是 ASCII '0'-'9'。不合法返回 null。
     */
    private static ParsedKey parseKey(String prefix, String key) {
        int expected = prefix.length() + SYMBOL_PAD + 1 + TS_WIDTH;
        if (key == null || key.length() != expected || !key.startsWith(prefix)) {
            return null;
        }
        if (key.charAt(prefix.length() + SYMBOL_PAD) != ':') {
            return null;
        }
        String tail = key.substring(key.length() - TS_WIDTH);
        for (int i = 0; i < tail.length(); i++) {
            char c = tail.charAt(i);
            if (c < '0' || c > '9') {
                return null;
            }
        }
        long ts;
        try {
            ts = Long.parseLong(tail);
        } catch (NumberFormatException ex) {
            return null;
        }
        return new ParsedKey(key.substring(prefix.length(), prefix.length() + SYMBOL_PAD), ts);
    }

    /** 12 位 symbol 的下一个字典序前缀（用于 seek 跳过整个 symbol，不漏相邻 symbol）。 */
    private static String nextSymbol(String symbol) {
        char[] chars = symbol.toCharArray();
        chars[chars.length - 1] = (char) (chars[chars.length - 1] + 1);
        return new String(chars);
    }

    // ─── 内部：key 编码 ──────────────────────────────────────────────────────

    /**
     * 组装 key：{prefix}{symbol padding 12}:{ts padding 15 decimal digits}
     */
    static String key(String prefix, String symbol, long ts) {
        return prefix + pad(symbol) + ":" + tsPad(ts);
    }

    private static String pad(String symbol) {
        if (symbol == null) return "            ";
        if (symbol.length() >= SYMBOL_PAD) return symbol.substring(0, SYMBOL_PAD);
        StringBuilder sb = new StringBuilder(SYMBOL_PAD);
        sb.append(symbol);
        while (sb.length() < SYMBOL_PAD) sb.append(' ');
        return sb.toString();
    }

    private static String tsPad(long ts) {
        String s = Long.toString(Math.max(0, ts));
        if (s.length() >= TS_WIDTH) return s;
        StringBuilder sb = new StringBuilder(TS_WIDTH);
        for (int i = s.length(); i < TS_WIDTH; i++) sb.append('0');
        sb.append(s);
        return sb.toString();
    }

    private static long extractTs(String key) {
        // key 末尾 15 位数字为 ts
        try {
            String tail = key.substring(key.length() - TS_WIDTH);
            return Long.parseLong(tail);
        } catch (Exception ex) {
            return 0;
        }
    }
}
