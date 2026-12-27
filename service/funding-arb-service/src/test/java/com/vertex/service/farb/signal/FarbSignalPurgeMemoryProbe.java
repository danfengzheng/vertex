package com.vertex.service.farb.signal;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内存探针：在独立子进程（-Xmx64m）里复刻两种清理路径，验证：
 * <ul>
 *   <li>{@code new}：走 {@link FarbSignalStore#purgeExpired}（流式 + WriteBatch），成功</li>
 *   <li>{@code old}：复刻旧实现（rangeQuery 全量读进堆内存），OOM</li>
 * </ul>
 * 由 {@link FarbSignalPurgeMemoryTest} 通过 ProcessBuilder 启动本类 main。
 * <p>
 * 注意：不用 {@link System#exit(int)}（会在 RocksDB 原生线程还在运行时触发 JVM 崩溃），
 * 而是正常返回让 {@code main} 结束、JVM 以退出码 0 收尾；OOM 时捕获后设静态退出码，
 * 由测试读取。
 * </p>
 */
public class FarbSignalPurgeMemoryProbe {

    private static final int BATCH = 1000;

    /** 探针进程的退出码（由测试通过反射读取）。 */
    public static volatile int exitCode = 0;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        String dataDir = args[1];

        com.vertex.service.quote.store.RocksDBManager rocksDB =
                new com.vertex.service.quote.store.RocksDBManager(dataDir);
        rocksDB.afterPropertiesSet();
        FarbSignalStore store = new FarbSignalStore(rocksDB);

        Method keyMethod = FarbSignalStore.class.getDeclaredMethod("key", String.class, String.class, long.class);
        keyMethod.setAccessible(true);

        try {
            writeData(rocksDB, keyMethod);

            if ("new".equals(mode)) {
                int deleted = store.purgeExpired(FarbSignalStore.PFX_PREM, 500_000L);
                System.out.println("NEW_PURGE_OK deleted=" + deleted);
                exitCode = deleted > 0 ? 0 : 2;
                return;
            }

            if ("mostlyExpired".equals(mode)) {
                // 绝大多数数据已过期，全部删除成功，未过期的都还在
                long cutoff = 1_000_000_000L;
                int deleted = store.purgeExpired(FarbSignalStore.PFX_PREM, cutoff);
                long remaining = countKeys(rocksDB, FarbSignalStore.PFX_PREM);
                System.out.println("MOSTLY_EXPIRED_PURGE deleted=" + deleted + " remaining=" + remaining);
                // 每 symbol 保留 5 条未过期，共 8 symbol
                exitCode = (deleted > 1_000_000 && remaining == 40) ? 0 : 4;
                return;
            }

            if ("old".equals(mode)) {
                // 复刻旧实现：一次性把整类数据读进堆内存
                List<Map.Entry<String, byte[]>> raw =
                        rocksDB.rangeQuery(FarbSignalStore.PFX_PREM, null, null, Integer.MAX_VALUE);
                int deleted = 0;
                for (var e : raw) {
                    long ts = parseTs(e.getKey());
                    if (ts < 500_000L) {
                        rocksDB.delete(e.getKey());
                        deleted++;
                    }
                }
                System.out.println("OLD_PURGE_OK deleted=" + deleted);
                exitCode = 0;
                return;
            }
            exitCode = 2;
        } catch (OutOfMemoryError oom) {
            System.err.println("OOM_EXPECTED");
            exitCode = 3;
        } finally {
            rocksDB.destroy();
            System.out.println("PROBE_EXIT_CODE=" + exitCode);
        }
    }

    private static void writeData(com.vertex.service.quote.store.RocksDBManager rocksDB, Method keyMethod)
            throws Exception {
        String prefix = FarbSignalStore.PFX_PREM;
        String[] symbols = {"BTCUSDT", "ETHUSDT", "BNBUSDT", "SOLUSDT", "XRPUSDT", "DOGEUSDT", "ADAUSDT", "LTCUSDT"};
        byte[] value = new byte[32];
        java.util.Arrays.fill(value, (byte) 'x');
        Map<String, byte[]> batch = new LinkedHashMap<>(BATCH);

        long cutoff = 1_000_000_000L;
        for (String sym : symbols) {
            // 绝大多数过期：ts 从 1 递增到 cutoff 前
            long ts = 1L;
            int perSymbol = 190_000;
            // 最后 5 条用未过期 ts（>= cutoff），其余过期
            for (int i = 0; i < perSymbol - 5; i++) {
                String key = (String) keyMethod.invoke(null, prefix, sym, ts);
                batch.put(key, value);
                ts += 1000L;
                if (batch.size() >= BATCH) {
                    rocksDB.putBatch(batch);
                    batch.clear();
                }
            }
            // 5 条未过期（ts >= cutoff）
            for (int i = 0; i < 5; i++) {
                String key = (String) keyMethod.invoke(null, prefix, sym, cutoff + i * 1000L);
                batch.put(key, value);
            }
            if (batch.size() >= BATCH) {
                rocksDB.putBatch(batch);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            rocksDB.putBatch(batch);
        }
        System.out.println("WRITE_DONE symbols=" + symbols.length);
    }

    private static long countKeys(com.vertex.service.quote.store.RocksDBManager rocksDB, String prefix)
            throws Exception {
        long[] count = new long[1];
        rocksDB.forEachKey(prefix, 1000, cursor -> {
            count[0]++;
            return false; // 只统计，不删除
        });
        return count[0];
    }

    private static long parseTs(String key) {
        try {
            return Long.parseLong(key.substring(key.length() - 15));
        } catch (Exception e) {
            return 0L;
        }
    }
}
