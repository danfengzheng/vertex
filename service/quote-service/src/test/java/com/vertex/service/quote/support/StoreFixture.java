package com.vertex.service.quote.support;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.store.RocksDBKLineStore;
import com.vertex.service.quote.store.RocksDBManager;

import java.nio.file.Path;
import java.util.List;

/** 临时目录上的真实 RocksDB K 线库 */
public class StoreFixture implements AutoCloseable {

    public final RocksDBManager manager;
    public final RocksDBKLineStore store;

    public StoreFixture(Path dir) throws Exception {
        manager = new RocksDBManager(dir.toString());
        manager.afterPropertiesSet();
        store = new RocksDBKLineStore(manager);
    }

    public static long lastClosedOpen(KLineInterval interval) {
        long step = interval.getMillis();
        return Math.floorDiv(System.currentTimeMillis(), step) * step - step;
    }

    /** 写入 [from, to] 的已收盘 K 线 */
    public void seed(KLineInterval interval, long from, long to) {
        for (long t = from; t <= to; t += interval.getMillis()) {
            store.save(FakeExchange.bar(interval, t, true, "50"));
        }
    }

    public List<KLine> all(KLineInterval interval) {
        return store.query(FakeExchange.EXCHANGE, FakeExchange.SYMBOL, interval, null, null, 1_000_000, true);
    }

    /** 从库里第一根到最后一根已收盘之间缺的根数 */
    public long missing(KLineInterval interval) {
        List<KLine> bars = all(interval);
        long first = bars.get(0).getOpenTime();
        long expected = (lastClosedOpen(interval) - first) / interval.getMillis() + 1;
        long present = bars.stream()
                .filter(k -> !Boolean.FALSE.equals(k.getClosed()) && k.getOpenTime() <= lastClosedOpen(interval))
                .count();
        return expected - present;
    }

    @Override
    public void close() {
        manager.destroy();
    }
}
