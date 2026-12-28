package com.vertex.service.strategy.service;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.IndicatorType;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.service.quote.service.QuoteBackfillService;
import com.vertex.service.quote.service.impl.KLineServiceImpl;
import com.vertex.service.quote.source.rest.KLineRestClient;
import com.vertex.service.quote.store.RocksDBKLineStore;
import com.vertex.service.quote.store.RocksDBManager;
import com.vertex.service.strategy.config.StrategyProperties;
import com.vertex.service.strategy.indicator.IndicatorRegistry;
import com.vertex.service.strategy.indicator.TechnicalIndicator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 预热要补到最后一根已收盘 K 线，而不是只补库里已有范围内的缺口 */
class WarmupTailTest {

    private static final KLineInterval H4 = KLineInterval.H4;
    private static final long STEP = H4.getMillis();

    @TempDir Path dir;
    private RocksDBManager manager;
    private RocksDBKLineStore store;
    private StrategyDataWarmupService warmup;
    private final long last = Math.floorDiv(System.currentTimeMillis(), STEP) * STEP - STEP;

    /** 只支持 fetchKLines，不关心新旧补数实现走哪条路 */
    private static final class Exchange implements KLineRestClient {
        @Override
        public String exchangeCode() {
            return "binance";
        }

        @Override
        public List<KLine> fetchKLines(String symbol, KLineInterval interval,
                                       Long startTime, Long endTime, int limit) {
            long now = System.currentTimeMillis();
            long end = endTime == null ? now : Math.min(endTime, now);
            long first = startTime != null ? Math.floorDiv(startTime + STEP - 1, STEP) * STEP
                    : (Math.floorDiv(end, STEP) - limit + 1) * STEP;
            List<KLine> out = new ArrayList<>();
            for (long t = first; t <= end && out.size() < limit; t += STEP) {
                out.add(bar(t, t + STEP - 1 <= now));
            }
            return out;
        }
    }

    private static KLine bar(long openTime, boolean closed) {
        return KLine.builder().exchange("binance").symbol("ETHUSDT").interval(H4)
                .openTime(openTime).closeTime(openTime + STEP - 1)
                .open(BigDecimal.ONE).high(BigDecimal.ONE).low(BigDecimal.ONE).close(BigDecimal.ONE)
                .volume(BigDecimal.ONE).closed(closed).build();
    }

    @BeforeEach
    void setUp() throws Exception {
        manager = new RocksDBManager(dir.toString());
        manager.afterPropertiesSet();
        store = new RocksDBKLineStore(manager);
        Exchange exchange = new Exchange();
        KLineServiceImpl klineService = new KLineServiceImpl(store, mock(
                com.vertex.service.quote.notify.CompositeNotifier.class), java.util.Optional.empty());
        QuoteBackfillService backfill = new QuoteBackfillService(List.of(exchange), klineService, store);
        IndicatorRegistry registry = mock(IndicatorRegistry.class);
        TechnicalIndicator indicator = mock(TechnicalIndicator.class);
        when(indicator.requiredDataPoints(any())).thenReturn(20);
        when(registry.get(IndicatorType.RSI)).thenReturn(indicator);
        warmup = new StrategyDataWarmupService(store, registry, List.of(exchange), new StrategyProperties(), backfill);
    }

    @AfterEach
    void tearDown() {
        manager.destroy();
    }

    private void seed(long from, long to) {
        for (long t = from; t <= to; t += STEP) {
            store.save(bar(t, true));
        }
    }

    private long missing() {
        List<KLine> bars = store.query("binance", "ETHUSDT", H4, null, null, 100_000, true);
        long present = bars.stream().filter(k -> k.getClosed() && k.getOpenTime() <= last).count();
        return (last - bars.get(0).getOpenTime()) / STEP + 1 - present;
    }

    private static Strategy strategy(StrategyType type) {
        Strategy s = new Strategy();
        s.setName("s");
        s.setExchange("binance");
        s.setSymbol("ETHUSDT");
        s.setInterval(H4);
        s.setStrategyType(type);
        s.setIndicatorConfigs("[{\"indicatorType\":\"RSI\",\"params\":{\"period\":14}}]");
        return s;
    }

    @Test
    void targetWithEnoughBarsStoppedFourMonthsAgo() {
        seed(last - 1900 * STEP, last - 720 * STEP);
        warmup.warmup(strategy(StrategyType.TARGET));
        assertEquals(0, missing());
    }

    @Test
    void signalWithEnoughBarsMissingOneTailBar() {
        seed(last - 100 * STEP, last - STEP);
        warmup.warmup(strategy(StrategyType.SIGNAL));
        assertEquals(0, missing());
    }

    @Test
    void signalWithEnoughBarsMissingManyTailBars() {
        seed(last - 600 * STEP, last - 300 * STEP);
        warmup.warmup(strategy(StrategyType.SIGNAL));
        assertEquals(0, missing());
    }

    @Test
    void notEnoughOldBarsMustNotLeaveAHoleBeforeTheNewOnes() {
        seed(last - 720 * STEP, last - 710 * STEP);
        warmup.warmup(strategy(StrategyType.SIGNAL));
        assertEquals(0, missing());
    }
}
