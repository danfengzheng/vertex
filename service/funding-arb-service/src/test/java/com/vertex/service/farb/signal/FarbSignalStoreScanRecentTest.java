package com.vertex.service.farb.signal;

import com.alibaba.fastjson2.JSON;
import com.vertex.service.quote.store.RocksDBManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 {@link FarbSignalStore#scanRecent} 改用 rangeQueryReverse(limit) 后，
 * 返回内容与顺序与旧实现完全一致。
 */
class FarbSignalStoreScanRecentTest {

    @TempDir
    Path tmpDir;

    RocksDBManager rocksDB;
    FarbSignalStore store;
    Method keyMethod;

    public record Item(long ts, String name) {}

    @BeforeEach
    void setUp() throws Exception {
        rocksDB = new RocksDBManager(tmpDir.resolve("rocks").toString());
        rocksDB.afterPropertiesSet();
        store = new FarbSignalStore(rocksDB);
        keyMethod = FarbSignalStore.class.getDeclaredMethod("key", String.class, String.class, long.class);
        keyMethod.setAccessible(true);
    }

    @AfterEach
    void tearDown() {
        if (rocksDB != null) {
            rocksDB.destroy();
        }
    }

    private String key(String prefix, String symbol, long ts) {
        try {
            return (String) keyMethod.invoke(null, prefix, symbol, ts);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void putItem(String prefix, String symbol, long ts, String name) throws Exception {
        rocksDB.put(key(prefix, symbol, ts), JSON.toJSONBytes(new Item(ts, name)));
    }

    private void putRaw(String rawKey, String json) throws Exception {
        rocksDB.put(rawKey, json.getBytes(StandardCharsets.UTF_8));
    }

    /** 参考实现：旧 scanRecent 的逐条全量判断。 */
    private List<Item> referenceScanRecent(String prefix, String symbol, int limit) {
        String startKey = key(prefix, symbol, 0L);
        String endKey = key(prefix, symbol, Long.MAX_VALUE);
        List<Map.Entry<String, byte[]>> raw =
                rocksDB.rangeQuery(prefix + pad(symbol) + ":", startKey, endKey, Integer.MAX_VALUE);
        List<Item> results = new ArrayList<>(Math.min(limit, raw.size()));
        int from = Math.max(0, raw.size() - limit);
        for (int i = from; i < raw.size(); i++) {
            try {
                results.add(JSON.parseObject(raw.get(i).getValue(), Item.class));
            } catch (Exception ignored) {
                // 与旧实现一致：跳过解析失败，不向前补足
            }
        }
        return results;
    }

    private static String pad(String symbol) {
        if (symbol.length() >= 12) return symbol.substring(0, 12);
        StringBuilder sb = new StringBuilder(12);
        sb.append(symbol);
        while (sb.length() < 12) sb.append(' ');
        return sb.toString();
    }

    @Test
    void fewerThanLimit() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        putItem(prefix, "BTCUSDT", 1000L, "a");
        putItem(prefix, "BTCUSDT", 2000L, "b");

        List<Item> actual = store.scanRecent(prefix, "BTCUSDT", 10, Item.class);
        List<Item> expected = referenceScanRecent(prefix, "BTCUSDT", 10);

        assertEquals(expected, actual);
        assertEquals(2, actual.size());
    }

    @Test
    void equalToLimit() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        putItem(prefix, "BTCUSDT", 1000L, "a");
        putItem(prefix, "BTCUSDT", 2000L, "b");
        putItem(prefix, "BTCUSDT", 3000L, "c");

        List<Item> actual = store.scanRecent(prefix, "BTCUSDT", 3, Item.class);
        List<Item> expected = referenceScanRecent(prefix, "BTCUSDT", 3);

        assertEquals(expected, actual);
        assertEquals(List.of(new Item(1000, "a"), new Item(2000, "b"), new Item(3000, "c")), actual);
    }

    @Test
    void moreThanLimit() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        for (int i = 1; i <= 10; i++) {
            putItem(prefix, "BTCUSDT", i * 1000L, "n" + i);
        }

        List<Item> actual = store.scanRecent(prefix, "BTCUSDT", 4, Item.class);
        List<Item> expected = referenceScanRecent(prefix, "BTCUSDT", 4);

        assertEquals(expected, actual);
        assertEquals(4, actual.size());
        // 应是最近 4 条，升序
        assertEquals(new Item(7000, "n7"), actual.get(0));
        assertEquals(new Item(10000, "n10"), actual.get(3));
    }

    @Test
    void limitZero_returnsEmpty() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        putItem(prefix, "BTCUSDT", 1000L, "a");

        assertTrue(store.scanRecent(prefix, "BTCUSDT", 0, Item.class).isEmpty());
    }

    @Test
    void badJsonInMiddle_skippedAndMatchesOld() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        putItem(prefix, "BTCUSDT", 1000L, "a");
        putRaw(key(prefix, "BTCUSDT", 2000L), "{not-json");
        putItem(prefix, "BTCUSDT", 3000L, "c");
        putItem(prefix, "BTCUSDT", 4000L, "d");

        List<Item> actual = store.scanRecent(prefix, "BTCUSDT", 3, Item.class);
        List<Item> expected = referenceScanRecent(prefix, "BTCUSDT", 3);

        assertEquals(expected, actual);
        // 解析失败跳过、不向前补足：最近 3 条含坏 JSON，只剩 2 条
        assertEquals(2, actual.size());
        assertEquals(new Item(3000, "c"), actual.get(0));
        assertEquals(new Item(4000, "d"), actual.get(1));
    }

    @Test
    void singleSymbolIsolation() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        putItem(prefix, "BTCUSDT", 1000L, "a");
        putItem(prefix, "ETHUSDT", 1000L, "other");
        putItem(prefix, "BTCUSDT", 2000L, "b");

        List<Item> actual = store.scanRecent(prefix, "BTCUSDT", 10, Item.class);

        assertEquals(List.of(new Item(1000, "a"), new Item(2000, "b")), actual);
    }
}
