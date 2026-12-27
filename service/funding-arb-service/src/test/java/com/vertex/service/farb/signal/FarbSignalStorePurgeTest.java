package com.vertex.service.farb.signal;

import com.vertex.service.quote.store.RocksDBManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用真实 RocksDB + 临时目录验证 {@link FarbSignalStore#purgeExpired} 的流式清理正确性。
 * 参考实现用「逐条全量判断」（rangeQuery 全量 + 逐个 delete）做对照。
 */
class FarbSignalStorePurgeTest {

    @TempDir
    Path tmpDir;

    RocksDBManager rocksDB;
    FarbSignalStore store;
    Method keyMethod;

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

    private void put(String prefix, String symbol, long ts) throws Exception {
        rocksDB.put(key(prefix, symbol, ts), ("v-" + ts).getBytes(StandardCharsets.UTF_8));
    }

    private void putRaw(String rawKey) throws Exception {
        rocksDB.put(rawKey, "v".getBytes(StandardCharsets.UTF_8));
    }

    /** 参考实现：全量 rangeQuery + 逐条判断（只删按第 2 条合法条件判断合法且 ts < cutoff 的 key）。 */
    private int referencePurge(String prefix, long cutoff) throws Exception {
        List<Map.Entry<String, byte[]>> raw = rocksDB.rangeQuery(prefix, null, null, Integer.MAX_VALUE);
        int deleted = 0;
        for (var e : raw) {
            Parsed pk = parseKeyStrict(prefix, e.getKey());
            if (pk != null && pk.ts < cutoff) {
                rocksDB.delete(e.getKey());
                deleted++;
            }
        }
        return deleted;
    }

    /** 与生产 parseKey 完全一致的严格校验。 */
    private record Parsed(String symbol, long ts) {}

    private static Parsed parseKeyStrict(String prefix, String key) {
        int expected = prefix.length() + 12 + 1 + 15;
        if (key == null || key.length() != expected || !key.startsWith(prefix)) {
            return null;
        }
        if (key.charAt(prefix.length() + 12) != ':') {
            return null;
        }
        String tail = key.substring(key.length() - 15);
        for (int i = 0; i < tail.length(); i++) {
            char c = tail.charAt(i);
            if (c < '0' || c > '9') {
                return null;
            }
        }
        try {
            return new Parsed(key.substring(prefix.length(), prefix.length() + 12), Long.parseLong(tail));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void populate(String prefix, Map<String, List<Long>> symbolTs) throws Exception {
        for (var e : symbolTs.entrySet()) {
            for (long ts : e.getValue()) {
                put(prefix, e.getKey(), ts);
            }
        }
    }

    @Test
    void mixedExpiredAndUnexpired_multipleSymbols() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        // BTCUSDT: 1000, 2000 过期；3000, 4000 未过期。ETHUSDT: 500 过期；6000 未过期。
        populate(prefix, new LinkedHashMap<>() {{
            put("BTCUSDT", List.of(1000L, 2000L, 3000L, 4000L));
            put("ETHUSDT", List.of(500L, 6000L));
        }});

        int cutoff = 2500;
        int deleted = store.purgeExpired(prefix, cutoff);

        assertEquals(3, deleted); // 1000, 2000, 500
        // 未过期的还在
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 3000L)) != null);
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 4000L)) != null);
        assertTrue(rocksDB.get(key(prefix, "ETHUSDT", 6000L)) != null);
        // 过期的已删
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 1000L)) == null);
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 2000L)) == null);
        assertTrue(rocksDB.get(key(prefix, "ETHUSDT", 500L)) == null);
    }

    @Test
    void tsExactlyEqualsCutoff_notDeleted() throws Exception {
        String prefix = FarbSignalStore.PFX_OI;
        put(prefix, "BTCUSDT", 1000L);
        put(prefix, "BTCUSDT", 2000L);

        int deleted = store.purgeExpired(prefix, 1000L);

        assertEquals(0, deleted);
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 1000L)) != null);
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 2000L)) != null);
    }

    @Test
    void adjacentSymbols_noLeak() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        // BTCUSDT 与 BTCUSDTX 相邻；1000SHIBUSDT 是 12 位截断 symbol
        populate(prefix, new LinkedHashMap<>() {{
            put("BTCUSDT", List.of(1000L, 2000L, 3000L));
            put("BTCUSDTX", List.of(1500L, 2500L));
            put("1000SHIBUSDT", List.of(1200L, 2200L));
        }});

        int cutoff = 2000;
        int deleted = store.purgeExpired(prefix, cutoff);

        // 每 symbol 只删 < 2000 的：BTCUSDT 删 1000；BTCUSDTX 删 1500；1000SHIBUSDT 删 1200
        assertEquals(3, deleted);
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 2000L)) != null);
        assertTrue(rocksDB.get(key(prefix, "BTCUSDTX", 2500L)) != null);
        assertTrue(rocksDB.get(key(prefix, "1000SHIBUSDT", 2200L)) != null);
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 1000L)) == null);
        assertTrue(rocksDB.get(key(prefix, "BTCUSDTX", 1500L)) == null);
        assertTrue(rocksDB.get(key(prefix, "1000SHIBUSDT", 1200L)) == null);
    }

    @Test
    void adjacentPrefix_notAffected() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        String other = FarbSignalStore.PFX_OI;
        put(prefix, "BTCUSDT", 1000L);
        put(other, "BTCUSDT", 1000L);
        put(prefix, "BTCUSDT", 5000L);

        int deleted = store.purgeExpired(prefix, 3000L);

        assertEquals(1, deleted);
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 1000L)) == null);
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 5000L)) != null);
        // 相邻前缀不受影响
        assertTrue(rocksDB.get(key(other, "BTCUSDT", 1000L)) != null);
    }

    @Test
    void moreThanTwoBatches() throws Exception {
        String prefix = FarbSignalStore.PFX_TBSR;
        int n = 2500;
        for (int i = 0; i < n; i++) {
            put(prefix, "BTCUSDT", i + 1L); // ts 1..2500
        }

        int cutoff = 2000;
        int deleted = store.purgeExpired(prefix, cutoff);

        assertEquals(1999, deleted); // ts 1..1999
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 2000L)) != null);
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 2500L)) != null);
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 1L)) == null);
    }

    @Test
    void emptyDb_returnsZero() throws Exception {
        assertEquals(0, store.purgeExpired(FarbSignalStore.PFX_PREM, 1000L));
    }

    @Test
    void invalidKey_notDeleted() throws Exception {
        String prefix = FarbSignalStore.PFX_LSR;
        // 合法过期 key
        put(prefix, "BTCUSDT", 1000L);
        // 非法 key：末 15 位不是数字
        putRaw(prefix + "BTCUSDT     :NOTANUMBER12345");
        // 非法 key：长度不足
        putRaw(prefix + "SHORT");

        int deleted = store.purgeExpired(prefix, 2000L);

        assertEquals(1, deleted);
        assertTrue(rocksDB.get(key(prefix, "BTCUSDT", 1000L)) == null);
        assertNotNull(rocksDB.get(prefix + "BTCUSDT     :NOTANUMBER12345"));
        assertNotNull(rocksDB.get(prefix + "SHORT"));
    }

    // ── ZzReviewTest 场景（FIX.md 要求并入，保留超时断言）─────────────────────

    @Test
    void malformedAfterSkipMustNotLoop() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        put(prefix, "BTCUSDT", 5000L);          // 未过期 → 触发跳过
        putRaw(prefix + "ZZZ");                 // 格式不合法
        put(prefix, "ZZZZUSDT", 10L);           // 合法过期
        assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> assertEquals(1, store.purgeExpired(prefix, 1000L)));
    }

    @Test
    void wrongSeparatorNotDeleted() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        String k = prefix + "BTCUSDT     X000000000000010"; // 分隔符错
        putRaw(k);
        store.purgeExpired(prefix, 1000L);
        assertNotNull(rocksDB.get(k));
    }

    @Test
    void wrongLengthNotDeleted() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        String k = prefix + "BTCUSDT     :junk000000000000010"; // 长度错
        putRaw(k);
        store.purgeExpired(prefix, 1000L);
        assertNotNull(rocksDB.get(k));
    }

    @Test
    void malformedUnexpiredMustNotThrow() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        putRaw(prefix + "AB:000000000005000"); // 长度/分隔符不合法
        assertEquals(0, store.purgeExpired(prefix, 1000L));
    }

    @Test
    void nonAsciiSymbols() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        for (String sym : new String[]{"币安人生USDT", "龙虾USDT", "AAAUSDT"}) {
            put(prefix, sym, 10L);
            put(prefix, sym, 5000L);
        }
        assertEquals(3, store.purgeExpired(prefix, 1000L));
    }

    // ── forEachKey seek 保护 ─────────────────────────────────────────────

    @Test
    void forEachKey_seekBackwardOrSame_throws() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        put(prefix, "BTCUSDT", 1000L);
        put(prefix, "BTCUSDT", 2000L);

        // seek 到当前 key 之前（倒退）
        IllegalArgumentException ex1 = assertThrows(IllegalArgumentException.class,
                () -> rocksDB.forEachKey(prefix, 1000, cursor -> {
                    cursor.seekTo(prefix); // 前缀 <= 当前 key，倒退
                    return false;
                }));
        assertTrue(ex1.getMessage().contains("strictly greater"));

        // seek 到当前 key 自身（原地）
        IllegalArgumentException ex2 = assertThrows(IllegalArgumentException.class,
                () -> rocksDB.forEachKey(prefix, 1000, cursor -> {
                    cursor.seekTo(cursor.key()); // 等于当前 key
                    return false;
                }));
        assertTrue(ex2.getMessage().contains("strictly greater"));
    }

    @Test
    void fixedSeed_referenceComparison() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        Random rand = new Random(20261227L);
        String[] symbols = {"BTCUSDT", "ETHUSDT", "BTCUSDTX", "1000SHIBUSDT", "SOLUSDT", "BNBUSDT", "XRPUSDT"};

        // 每个 symbol 生成一批 ts（含过期与未过期）
        List<String> insertedKeys = new ArrayList<>();
        for (String sym : symbols) {
            int count = 50 + rand.nextInt(100);
            for (int i = 0; i < count; i++) {
                long ts = 1000L + rand.nextInt(9000);
                String k = key(prefix, sym, ts);
                rocksDB.put(k, ("val-" + ts).getBytes(StandardCharsets.UTF_8));
                insertedKeys.add(k);
            }
        }

        // 混入格式不合法的 key（各种位置：symbol 前、中、后，prefix 末尾）
        List<String> invalidKeys = new ArrayList<>();
        invalidKeys.add(prefix + "ZZZ");                                   // symbol 前（短）
        invalidKeys.add(prefix + "BTCUSDT     X000000000000010");         // 分隔符错
        invalidKeys.add(prefix + "BTCUSDT     :junk000000000000010");     // 长度错
        invalidKeys.add(prefix + "AB:000000000005000");                    // symbol 中
        invalidKeys.add(prefix + "ETHUSDT     :NOTANUMBER12345");         // ts 非数字
        invalidKeys.add(prefix + "1000SHIBUSDT!000000000000010");         // symbol 后/分隔符错
        for (String k : invalidKeys) {
            rocksDB.put(k, "bad".getBytes(StandardCharsets.UTF_8));
            insertedKeys.add(k);
        }

        // 计算「逐条全量判断」应删的 key 集合（不实际删除，按严格合法条件）
        long cutoff = 5000L;
        List<String> expectedDelete = new ArrayList<>();
        for (String k : insertedKeys) {
            Parsed pk = parseKeyStrict(prefix, k);
            if (pk != null && pk.ts < cutoff) {
                expectedDelete.add(k);
            }
        }

        // 用新实现实际删除
        int deleted = store.purgeExpired(prefix, cutoff);
        assertEquals(expectedDelete.size(), deleted);

        // 逐个验证：应删的都没了，不应删的都还在
        for (String k : insertedKeys) {
            boolean shouldBeGone = expectedDelete.contains(k);
            byte[] v = rocksDB.get(k);
            assertEquals(shouldBeGone, v == null, "key=" + k);
        }
    }
}
