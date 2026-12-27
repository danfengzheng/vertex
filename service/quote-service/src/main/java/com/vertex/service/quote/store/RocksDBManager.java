package com.vertex.service.quote.store;

import lombok.extern.slf4j.Slf4j;
import org.rocksdb.*;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * RocksDB 生命周期管理
 */
@Slf4j
public class RocksDBManager implements InitializingBean, DisposableBean {

    private final String dataDir;
    private RocksDB db;

    static {
        RocksDB.loadLibrary();
    }

    public RocksDBManager(String dataDir) {
        this.dataDir = dataDir;
    }

    @Override
    public void afterPropertiesSet() throws Exception {
        File dir = new File(dataDir);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new RuntimeException("Failed to create RocksDB data directory: " + dataDir);
        }

        Options options = new Options();
        options.setCreateIfMissing(true);
        options.setCompressionType(CompressionType.LZ4_COMPRESSION);
        options.setBottommostCompressionType(CompressionType.ZSTD_COMPRESSION);

        // bloom filter 加速前缀查询
        BlockBasedTableConfig tableConfig = new BlockBasedTableConfig();
        tableConfig.setFilterPolicy(new BloomFilter(10, false));
        tableConfig.setBlockSize(16 * 1024);
        options.setTableFormatConfig(tableConfig);

        // 写缓冲
        options.setWriteBufferSize(64 * 1024 * 1024);
        options.setMaxWriteBufferNumber(3);

        db = RocksDB.open(options, dataDir);
        log.info("RocksDB opened at: {}", dataDir);
    }

    @Override
    public void destroy() {
        if (db != null) {
            db.close();
            log.info("RocksDB closed");
        }
    }

    /**
     * 写入数据
     */
    public void put(String key, byte[] value) throws RocksDBException {
        db.put(key.getBytes(StandardCharsets.UTF_8), value);
    }

    /**
     * 读取数据
     */
    public byte[] get(String key) throws RocksDBException {
        return db.get(key.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 删除数据
     */
    public void delete(String key) throws RocksDBException {
        db.delete(key.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 批量写入
     */
    public void putBatch(Map<String, byte[]> entries) throws RocksDBException {
        try (WriteBatch batch = new WriteBatch();
             WriteOptions writeOptions = new WriteOptions()) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                batch.put(entry.getKey().getBytes(StandardCharsets.UTF_8), entry.getValue());
            }
            db.write(writeOptions, batch);
        }
    }

    /**
     * 前缀范围查询
     *
     * @param prefix    前缀
     * @param startKey  起始 key（含），为 null 则从 prefix 开始
     * @param endKey    结束 key（含），为 null 则查到 prefix 范围结束
     * @param limit     最大条数
     * @return key-value 列表
     */
    public List<Map.Entry<String, byte[]>> rangeQuery(String prefix, String startKey, String endKey, int limit) {
        List<Map.Entry<String, byte[]>> results = new ArrayList<>();
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);

        try (ReadOptions readOptions = new ReadOptions()) {
            readOptions.setPrefixSameAsStart(true);
            readOptions.setTotalOrderSeek(false);

            try (RocksIterator iterator = db.newIterator(readOptions)) {
                byte[] seekKey = startKey != null
                        ? startKey.getBytes(StandardCharsets.UTF_8)
                        : prefixBytes;
                iterator.seek(seekKey);

                byte[] endKeyBytes = endKey != null ? endKey.getBytes(StandardCharsets.UTF_8) : null;

                while (iterator.isValid() && results.size() < limit) {
                    byte[] keyBytes = iterator.key();
                    String key = new String(keyBytes, StandardCharsets.UTF_8);

                    // 检查是否还在前缀范围内
                    if (!key.startsWith(prefix)) {
                        break;
                    }

                    // 检查是否超过 endKey
                    if (endKeyBytes != null && compareBytes(keyBytes, endKeyBytes) > 0) {
                        break;
                    }

                    results.add(Map.entry(key, iterator.value()));
                    iterator.next();
                }
            }
        }
        return results;
    }

    /**
     * 前缀范围反向查询（从新到旧）
     *
     * @param prefix    前缀
     * @param startKey  起始 key（含），为 null 则查到 prefix 开始
     * @param endKey    结束 key（含），为 null 则从 prefix 范围末端开始
     * @param limit     最大条数
     * @return key-value 列表，按时间降序
     */
    public List<Map.Entry<String, byte[]>> rangeQueryReverse(String prefix, String startKey, String endKey, int limit) {
        List<Map.Entry<String, byte[]>> results = new ArrayList<>();
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);

        try (ReadOptions readOptions = new ReadOptions()) {
            readOptions.setPrefixSameAsStart(true);
            readOptions.setTotalOrderSeek(false);

            try (RocksIterator iterator = db.newIterator(readOptions)) {
                // 从 endKey 或 prefix 末端开始，反向迭代
                byte[] seekKey;
                if (endKey != null) {
                    seekKey = endKey.getBytes(StandardCharsets.UTF_8);
                } else {
                    seekKey = incrementPrefix(prefixBytes);
                }
                iterator.seek(seekKey);

                // seek 可能指向范围内或范围外，需 prev 回到 [startKey, endKey]
                if (iterator.isValid()) {
                    byte[] keyBytes = iterator.key();
                    String key = new String(keyBytes, StandardCharsets.UTF_8);
                    byte[] endKeyBytes = endKey != null ? endKey.getBytes(StandardCharsets.UTF_8) : null;
                    boolean pastEnd = endKeyBytes != null && compareBytes(keyBytes, endKeyBytes) > 0;
                    if (!key.startsWith(prefix) || pastEnd) {
                        iterator.prev();
                    }
                } else {
                    iterator.seekToLast();
                }

                byte[] startKeyBytes = startKey != null ? startKey.getBytes(StandardCharsets.UTF_8) : null;

                while (iterator.isValid() && results.size() < limit) {
                    byte[] keyBytes = iterator.key();
                    String key = new String(keyBytes, StandardCharsets.UTF_8);

                    if (!key.startsWith(prefix)) {
                        break;
                    }
                    if (startKeyBytes != null && compareBytes(keyBytes, startKeyBytes) < 0) {
                        break;
                    }

                    results.add(Map.entry(key, iterator.value()));
                    iterator.prev();
                }
            }
        }
        return results;
    }

    /**
     * 反向查询（获取最新数据）
     */
    public Map.Entry<String, byte[]> getLatest(String prefix) {
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);

        try (ReadOptions readOptions = new ReadOptions()) {
            readOptions.setPrefixSameAsStart(true);

            try (RocksIterator iterator = db.newIterator(readOptions)) {
                // seek 到 prefix 后的下一个范围，然后 prev
                byte[] upperBound = incrementPrefix(prefixBytes);
                iterator.seek(upperBound);

                if (iterator.isValid()) {
                    iterator.prev();
                } else {
                    iterator.seekToLast();
                }

                if (iterator.isValid()) {
                    String key = new String(iterator.key(), StandardCharsets.UTF_8);
                    if (key.startsWith(prefix)) {
                        return Map.entry(key, iterator.value());
                    }
                }
            }
        }
        return null;
    }

    /**
     * 通用的流式前缀遍历能力：按 key 字典序逐个回调，不把整段数据读进内存，也不读取 value。
     * <p>
     * 使用 total order seek（不走 prefix bloom filter），由调用方通过 {@code key.startsWith(prefix)}
     * 语义约束边界；迭代过程调用方可随时 {@link KeyCursor#seekTo(String) seek 前进} 或
     * {@link KeyCursor#stop() 提前结束}。任意时刻堆内最多只保留一批待删 key（{@code batchSize} 条），
     * 用 {@link WriteBatch} 提交。迭代结束会检查 {@code iterator.status()}，出错抛出异常。
     * </p>
     *
     * @param prefix   前缀（含）
     * @param batchSize 每批提交的删除条数
     * @param callback  每个 key 回调一次，返回 true 表示删除该 key（不读 value）
     * @return 实际删除条数
     */
    public int forEachKey(String prefix, int batchSize, KeyCallback callback) throws RocksDBException {
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);
        int deleted = 0;
        List<byte[]> pending = new ArrayList<>(batchSize);

        try (ReadOptions readOptions = new ReadOptions()) {
            readOptions.setTotalOrderSeek(true);

            try (RocksIterator iterator = db.newIterator(readOptions);
                 WriteOptions writeOptions = new WriteOptions()) {
                iterator.seek(prefixBytes);

                KeyCursor cursor = new KeyCursor();
                while (iterator.isValid()) {
                    byte[] keyBytes = iterator.key();
                    if (!startsWith(keyBytes, prefixBytes)) {
                        break;
                    }

                    String key = new String(keyBytes, StandardCharsets.UTF_8);
                    cursor.reset(key);
                    boolean delete = callback.delete(cursor);

                    if (cursor.stopRequested) {
                        break;
                    }
                    if (cursor.nextSeekKey != null) {
                        byte[] target = cursor.nextSeekKey.getBytes(StandardCharsets.UTF_8);
                        // 保护：seek 目标必须严格大于当前 key，否则遍历不向前、会死循环
                        if (compareBytes(target, keyBytes) <= 0) {
                            throw new IllegalArgumentException(
                                    "forEachKey seek target must be strictly greater than current key: "
                                            + "current=" + key + " target=" + cursor.nextSeekKey);
                        }
                        iterator.seek(target);
                        continue;
                    }
                    if (delete) {
                        pending.add(keyBytes);
                        if (pending.size() >= batchSize) {
                            flushDeletes(writeOptions, pending);
                            deleted += pending.size();
                            pending.clear();
                        }
                    }
                    iterator.next();
                }

                iterator.status(); // 触发底层状态检查，出错会抛出 RocksDBException
                if (!pending.isEmpty()) {
                    flushDeletes(writeOptions, pending);
                    deleted += pending.size();
                    pending.clear();
                }
            }
        }
        return deleted;
    }

    private void flushDeletes(WriteOptions writeOptions, List<byte[]> keys) throws RocksDBException {
        try (WriteBatch batch = new WriteBatch()) {
            for (byte[] key : keys) {
                batch.delete(key);
            }
            db.write(writeOptions, batch);
        }
    }

    private boolean startsWith(byte[] key, byte[] prefix) {
        if (key.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (key[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    /** 流式遍历回调：返回 true 表示删除当前 key；可通过 cursor 前进或提前结束。 */
    @FunctionalInterface
    public interface KeyCallback {
        boolean delete(KeyCursor cursor) throws RocksDBException;
    }

    /** 流式遍历游标：暴露当前 key，并提供 seek 前进 / 停止能力。 */
    public static final class KeyCursor {
        private String key;
        private String nextSeekKey;
        private boolean stopRequested;

        private void reset(String key) {
            this.key = key;
            this.nextSeekKey = null;
            this.stopRequested = false;
        }

        /** 当前 key（UTF-8）。 */
        public String key() {
            return key;
        }

        /** 前进到指定 key（含）；下次回调从该位置开始。 */
        public void seekTo(String nextKey) {
            this.nextSeekKey = nextKey;
        }

        /** 提前结束遍历。 */
        public void stop() {
            this.stopRequested = true;
        }
    }

    private int compareBytes(byte[] a, byte[] b) {
        int len = Math.min(a.length, b.length);
        for (int i = 0; i < len; i++) {
            int cmp = Byte.toUnsignedInt(a[i]) - Byte.toUnsignedInt(b[i]);
            if (cmp != 0) return cmp;
        }
        return a.length - b.length;
    }

    private byte[] incrementPrefix(byte[] prefix) {
        byte[] result = prefix.clone();
        for (int i = result.length - 1; i >= 0; i--) {
            if ((result[i] & 0xFF) < 0xFF) {
                result[i]++;
                return result;
            }
            result[i] = 0;
        }
        // 全是 0xFF，追加一个字节
        byte[] extended = new byte[result.length + 1];
        System.arraycopy(result, 0, extended, 0, result.length);
        extended[result.length] = 0;
        return extended;
    }
}
