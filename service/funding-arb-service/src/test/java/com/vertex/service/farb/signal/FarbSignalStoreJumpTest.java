package com.vertex.service.farb.signal;

import com.vertex.service.quote.store.RocksDBManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证「跳跃」：大量未过期数据时，迭代访问的 key 数与 symbol 数同量级，而不是与总条数同量级。
 * 用一个计数子类统计 purge 期间 forEachKey 实际访问的 key 数。
 */
class FarbSignalStoreJumpTest {

    @TempDir
    Path tmpDir;

    CountingRocksDB rocksDB;
    FarbSignalStore store;

    static class CountingRocksDB extends RocksDBManager {
        final AtomicInteger visited = new AtomicInteger();

        CountingRocksDB(String dataDir) {
            super(dataDir);
        }

        @Override
        public int forEachKey(String prefix, int batchSize, KeyCallback callback)
                throws org.rocksdb.RocksDBException {
            return super.forEachKey(prefix, batchSize, cursor -> {
                visited.incrementAndGet();
                return callback.delete(cursor);
            });
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        rocksDB = new CountingRocksDB(tmpDir.resolve("rocks").toString());
        rocksDB.afterPropertiesSet();
        store = new FarbSignalStore(rocksDB);
    }

    @AfterEach
    void tearDown() {
        if (rocksDB != null) {
            rocksDB.destroy();
        }
    }

    private String key(String prefix, String symbol, long ts) {
        // 复刻 FarbSignalStore.key 的编码（prefix + symbol pad12 + ":" + ts pad15）
        String sym = symbol.length() >= 12 ? symbol.substring(0, 12) : symbol;
        StringBuilder sb = new StringBuilder(sym);
        while (sb.length() < 12) sb.append(' ');
        String tsStr = Long.toString(Math.max(0, ts));
        StringBuilder tsp = new StringBuilder(15);
        for (int i = tsStr.length(); i < 15; i++) tsp.append('0');
        tsp.append(tsStr);
        return prefix + sb + ":" + tsp;
    }

    @Test
    void largeUnexpiredData_visitsO_symbols_notO_total() throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        int symbols = 20;
        int unexpiredPerSymbol = 5000; // 每个 symbol 大量未过期
        long cutoff = 1_000_000L;

        // 每个 symbol 写入 1 条过期 + unexpiredPerSymbol 条未过期
        for (int s = 0; s < symbols; s++) {
            String sym = "SYM" + String.format("%09d", s); // 12 位 symbol
            rocksDB.put(key(prefix, sym, 1000L), "v".getBytes(StandardCharsets.UTF_8)); // 过期
            for (int i = 0; i < unexpiredPerSymbol; i++) {
                rocksDB.put(key(prefix, sym, cutoff + i * 1000L),
                        "v".getBytes(StandardCharsets.UTF_8));
            }
        }

        int totalKeys = symbols * (1 + unexpiredPerSymbol);
        rocksDB.visited.set(0);

        int deleted = store.purgeExpired(prefix, cutoff);

        assertEquals(symbols, deleted); // 每个 symbol 只删 1 条过期
        // 访问的 key 数应与 symbol 数同量级（远小于总条数）
        int visited = rocksDB.visited.get();
        assertTrue(visited < totalKeys / 10,
                "visited=" + visited + " should be far less than total=" + totalKeys);
        assertTrue(visited <= symbols * 4,
                "visited=" + visited + " should be O(symbols)=" + symbols);
    }
}
