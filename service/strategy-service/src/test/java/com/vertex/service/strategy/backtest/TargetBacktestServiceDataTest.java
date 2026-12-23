package com.vertex.service.strategy.backtest;

import com.vertex.common.core.GlobalError;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.strategy.CombinedBacktestConfigDTO;
import com.vertex.model.dto.strategy.TargetBacktestConfigDTO;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.vo.strategy.BacktestResultVO;
import com.vertex.model.vo.strategy.CombinedBacktestResultVO;
import com.vertex.model.vo.strategy.TargetBacktestResultVO;
import com.vertex.service.quote.source.rest.BinanceFuturesHistoryClient;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.mapper.StrategyMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 5m 缺口补齐、合约价格来源、closed=null、预热状态确定与快腿比例为 0 的数据层测试 */
class TargetBacktestServiceDataTest {

    private static final long M5 = KLineInterval.M5.getMillis();
    private static final long H4 = KLineInterval.H4.getMillis();
    private static final long START = 400L * H4;
    private static final String EXCHANGE = "binance";
    private static final String SYMBOL = "ETHUSDT";

    @Test
    void shortGapIsFilledWithPreviousCloseAndVolumeZero() {
        List<KLine> raw = List.of(
                m5Bar(0L, 10, 12, 9, 11, true),
                m5Bar(2 * M5, 20, 21, 19, 20, true));

        TargetBacktestService.ValidatedM5 validated =
                TargetBacktestService.normalizeAndFillM5(raw, EXCHANGE, SYMBOL);

        assertEquals(1, validated.filledBars());
        assertEquals(3, validated.bars().size());
        assertTrue(validated.filledOpenTimes().contains(M5));
        KLine filled = validated.bars().get(1);
        assertEquals(M5, filled.getOpenTime());
        assertEquals(0, new BigDecimal("11").compareTo(filled.getOpen()));
        assertEquals(0, new BigDecimal("11").compareTo(filled.getHigh()));
        assertEquals(0, new BigDecimal("11").compareTo(filled.getLow()));
        assertEquals(0, new BigDecimal("11").compareTo(filled.getClose()));
        assertEquals(0, BigDecimal.ZERO.compareTo(filled.getVolume()));
        assertEquals(Boolean.TRUE, filled.getClosed());

        // 恰好 72 根缺口允许补齐
        List<KLine> boundary = List.of(
                m5Bar(0L, 10, 10, 10, 10, true),
                m5Bar(73 * M5, 20, 20, 20, 20, true));
        assertEquals(72, TargetBacktestService.normalizeAndFillM5(boundary, EXCHANGE, SYMBOL).filledBars());
    }

    @Test
    void overlongGapIsRejectedAndDuplicateUnorderedBarsStillRejected() {
        List<KLine> tooLong = List.of(
                m5Bar(0L, 10, 10, 10, 10, true),
                m5Bar(74 * M5, 20, 20, 20, 20, true));
        BizException gap = assertThrows(BizException.class,
                () -> TargetBacktestService.normalizeAndFillM5(tooLong, EXCHANGE, SYMBOL));
        assertTrue(gap.getMessage().contains("缺口") || gap.getMessage().contains("最多允许"), gap.getMessage());

        List<KLine> duplicate = List.of(
                m5Bar(0L, 10, 10, 10, 10, true),
                m5Bar(0L, 11, 11, 11, 11, true));
        assertTrue(assertThrows(BizException.class,
                () -> TargetBacktestService.normalizeAndFillM5(duplicate, EXCHANGE, SYMBOL))
                .getMessage().contains("重复"));

        List<KLine> unordered = List.of(
                m5Bar(M5, 10, 10, 10, 10, true),
                m5Bar(0L, 11, 11, 11, 11, true));
        assertTrue(assertThrows(BizException.class,
                () -> TargetBacktestService.normalizeAndFillM5(unordered, EXCHANGE, SYMBOL))
                .getMessage().contains("乱序"));
    }

    @Test
    void filledBarsDoNotFallbackToSpotWhenFuturesMappingLacksTheirPrices() {
        long endTime = START + 5 * M5;
        List<KLine> h4 = h4Bars(START - H4, 301, 260, true);
        // 缺失 start+M5/start+2M5/start+3M5 三根；若把补齐根计入缺失比例会超过 max(2, 5/100) 而退回现货价
        List<KLine> m5 = m5Bars(START - M5, START + 4 * M5, Set.of(START + M5, START + 2 * M5, START + 3 * M5),
                100, 100, 100, 100, true);
        FakeFutures futures = futuresFor(m5, 5);
        TargetBacktestService service = service(h4, m5, futures,
                mock(BacktestService.class), mock(StrategyMapper.class));

        TargetBacktestResultVO r = service.runTargetBacktest(targetConfig(START, endTime, null));

        assertEquals("FUTURES", r.getPriceSource());
        assertEquals(3, r.getFilledBars());
        assertFalse(futures.requested.contains(START + M5), "补齐根不应向合约接口请求价格");
        assertEquals("FUTURES", r.getPriceSource());
    }

    @Test
    void overlongGapInBacktestReportsError() {
        long endTime = START + 75 * M5;
        List<KLine> h4 = h4Bars(START - H4, 301, 260, true);
        List<KLine> m5 = List.of(
                m5Bar(START - M5, 100, 100, 100, 100, true),
                m5Bar(START, 100, 100, 100, 100, true),
                m5Bar(START + 74 * M5, 100, 100, 100, 100, true));
        TargetBacktestService service = service(h4, m5, futuresFor(m5, 5),
                mock(BacktestService.class), mock(StrategyMapper.class));
        BizException e = assertThrows(BizException.class,
                () -> service.runTargetBacktest(targetConfig(START, endTime, null)));
        assertTrue(e.getMessage().contains("缺口") || e.getMessage().contains("最多允许"), e.getMessage());
    }

    @Test
    void closedNullHistoricalBarsAreTreatedAsClosed() {
        long endTime = START + 4 * M5;
        List<KLine> h4 = h4Bars(START - H4, 301, 260, null);
        List<KLine> m5 = m5Bars(START - M5, START + 3 * M5, Set.of(), 100, 100, 100, 100, null);
        TargetBacktestService service = service(h4, m5, futuresFor(m5, 5),
                mock(BacktestService.class), mock(StrategyMapper.class));

        TargetBacktestResultVO r = service.runTargetBacktest(targetConfig(START, endTime, null));

        assertEquals("FUTURES", r.getPriceSource());
        assertEquals(0, r.getFilledBars());
        assertEquals(1, r.getRebalanceCount());
    }

    @Test
    void undeterminedChannelStateReportsInsufficientData() {
        long endTime = START + 4 * M5;
        // 全部横盘，四个周期都未出现收盘突破前 N 根最高/最低价
        List<KLine> flatH4 = h4Bars(START - H4, 301, -1, true);
        List<KLine> m5 = m5Bars(START - M5, START + 3 * M5, Set.of(), 100, 100, 100, 100, true);
        TargetBacktestService service = service(flatH4, m5, futuresFor(m5, 5),
                mock(BacktestService.class), mock(StrategyMapper.class));
        BizException never = assertThrows(BizException.class,
                () -> service.runTargetBacktest(targetConfig(START, endTime, null)));
        assertEquals(GlobalError.BACKTEST_INSUFFICIENT_DATA.getCode(), never.getCode());
        assertTrue(never.getMessage().contains("未确定"), never.getMessage());

        // 起始对应 4h 根（下标 300）早于所有周期确定的下标 301
        long longerEnd = START + 2 * H4;
        List<KLine> delayedH4 = h4Bars(START, 302, 301, true);
        List<KLine> longM5 = m5Bars(START - M5, longerEnd - M5, Set.of(),
                100, 100, 100, 100, true);
        TargetBacktestService delayed = service(delayedH4, longM5, futuresFor(longM5, 5),
                mock(BacktestService.class), mock(StrategyMapper.class));
        BizException before = assertThrows(BizException.class,
                () -> delayed.runTargetBacktest(targetConfig(START, longerEnd, null)));
        assertEquals(GlobalError.BACKTEST_INSUFFICIENT_DATA.getCode(), before.getCode());
        assertTrue(before.getMessage().contains("状态未确定"), before.getMessage());
    }

    @Test
    void combinedPriceSourceIsFallbackIfEitherLegFallsBack() {
        long endTime = START + 4 * M5;
        List<KLine> h4 = h4Bars(START - H4, 301, 260, true);
        List<KLine> m5 = m5Bars(START - M5, START + 3 * M5, Set.of(), 100, 100, 100, 100, true);
        FakeFutures futures = futuresFor(m5, 5);

        // 快腿退回现货价，慢腿使用合约价 → 合并结果必须标记 SPOT_FALLBACK
        BacktestService fastFallback = mock(BacktestService.class);
        when(fastFallback.runBacktestUncached(any())).thenReturn(BacktestResultVO.builder()
                .priceSource("SPOT_FALLBACK").trades(List.of()).build());
        TargetBacktestService service1 = service(h4, m5, futures, fastFallback, strategyMapper(2));
        CombinedBacktestResultVO r1 = service1.runCombinedBacktest(combinedConfig(START, endTime, new BigDecimal("0.5")));
        assertEquals("SPOT_FALLBACK", r1.getPriceSource());

        // 快腿使用合约价，慢腿退回现货价（无合约客户端）→ 合并结果也必须标记 SPOT_FALLBACK
        BacktestService fastFutures = mock(BacktestService.class);
        when(fastFutures.runBacktestUncached(any())).thenReturn(BacktestResultVO.builder()
                .priceSource("FUTURES").trades(List.of()).build());
        TargetBacktestService service2 = service(h4, m5, null, fastFutures, strategyMapper(2));
        CombinedBacktestResultVO r2 = service2.runCombinedBacktest(combinedConfig(START, endTime, new BigDecimal("0.5")));
        assertEquals("SPOT_FALLBACK", r2.getPriceSource());
    }

    @Test
    void leverageOneFastLegIsRejectedAsUnsupportedSpot() {
        List<KLine> h4 = h4Bars(START - H4, 301, 260, true);
        List<KLine> m5 = m5Bars(START - M5, START + 3 * M5, Set.of(), 100, 100, 100, 100, true);
        BacktestService backtest = mock(BacktestService.class);
        StrategyMapper mapper = strategyMapper(1);
        TargetBacktestService service = service(h4, m5, futuresFor(m5, 5), backtest, mapper);

        BizException e = assertThrows(BizException.class,
                () -> service.runCombinedBacktest(combinedConfig(START, START + 4 * M5, new BigDecimal("0.5"))));
        assertTrue(e.getMessage().contains("SPOT") || e.getMessage().contains("现货"), e.getMessage());
        verifyNoInteractions(backtest);
    }

    @Test
    void zeroFastPositionRatioEqualsSlowOnlyAndDoesNotReplayFastLeg() {
        long endTime = START + 4 * M5;
        List<KLine> h4 = h4Bars(START - H4, 301, 260, true);
        List<KLine> m5 = m5Bars(START - M5, START + 3 * M5, Set.of(), 100, 100, 100, 100, true);
        BacktestService backtest = mock(BacktestService.class);
        TargetBacktestService service = service(h4, m5, futuresFor(m5, 5), backtest, strategyMapper(2));

        TargetBacktestResultVO slow = service.runTargetBacktest(targetConfig(START, endTime, null));
        CombinedBacktestConfigDTO cfg = combinedConfig(START, endTime, BigDecimal.ZERO);
        CombinedBacktestResultVO combined = service.runCombinedBacktest(cfg);

        verify(backtest, never()).runBacktestUncached(any());
        assertEquals(slow.getFinalCapital(), combined.getFinalCapital());
        assertEquals(slow.getTotalProfit(), combined.getTotalProfit());
        assertEquals(slow.getReturnRate(), combined.getReturnRate());
        assertEquals(slow.getMaxDrawdown(), combined.getMaxDrawdown());
        assertEquals(slow.getAnnualizedReturn(), combined.getAnnualizedReturn());
        assertEquals(slow.getTotalFee(), combined.getTotalFee());
        assertEquals(slow.getTotalFunding(), combined.getTotalFunding());
        assertEquals(slow.getTotalProfit(), combined.getSlowProfit());
        assertEquals(slow.getTotalFee(), combined.getSlowFee());
        assertEquals(slow.getTotalFunding(), combined.getSlowFunding());
        assertEquals(slow.getRebalanceCount(), combined.getSlowRebalanceCount());
        assertEquals(slow.getStopLossCount(), combined.getSlowStopLossCount());
        assertEquals(slow.getRebalances(), combined.getSlowRebalances());
        assertEquals(slow.getDailyEquity(), combined.getDailyEquity());
        assertEquals(slow.getPriceSource(), combined.getPriceSource());
        assertEquals(0, combined.getFastTradeCount());
        assertEquals(0, BigDecimal.ZERO.compareTo(combined.getFastProfit()));
        assertEquals(0, BigDecimal.ZERO.compareTo(combined.getFastFee()));
        assertEquals(0, BigDecimal.ZERO.compareTo(combined.getFastFunding()));
    }

    // ─── 数据与替身 ─────────────────────────────────────────────────────

    private static TargetBacktestConfigDTO targetConfig(long start, long end, BigDecimal stopLoss) {
        TargetBacktestConfigDTO c = new TargetBacktestConfigDTO();
        c.setExchange(EXCHANGE);
        c.setSymbol(SYMBOL);
        c.setStartTime(start);
        c.setEndTime(end);
        c.setPositionRatio(new BigDecimal("0.5"));
        c.setLeverage(1);
        c.setFeeRate(new BigDecimal("0.0005"));
        c.setSlippageRate(new BigDecimal("0.0002"));
        c.setStopLossRatio(stopLoss);
        c.setInitialCapital(new BigDecimal("10000"));
        return c;
    }

    private static CombinedBacktestConfigDTO combinedConfig(long start, long end, BigDecimal fastPositionRatio) {
        CombinedBacktestConfigDTO c = new CombinedBacktestConfigDTO();
        c.setStrategyId(1L);
        c.setExchange(EXCHANGE);
        c.setSymbol(SYMBOL);
        c.setStartTime(start);
        c.setEndTime(end);
        c.setInitialCapital(new BigDecimal("10000"));
        c.setFastPositionRatio(fastPositionRatio);
        c.setPositionRatio(new BigDecimal("0.5"));
        c.setLeverage(1);
        c.setFeeRate(new BigDecimal("0.0005"));
        c.setSlippageRate(new BigDecimal("0.0002"));
        return c;
    }

    private static StrategyMapper strategyMapper(int leverage) {
        Strategy strategy = new Strategy();
        strategy.setId(1L);
        strategy.setName("fast");
        strategy.setExchange(EXCHANGE);
        strategy.setSymbol(SYMBOL);
        strategy.setInterval(KLineInterval.M5);
        strategy.setLeverage(leverage);
        strategy.setPositionRatio(new BigDecimal("0.5"));
        strategy.setFeeRate(new BigDecimal("0.0005"));
        StrategyMapper mapper = mock(StrategyMapper.class);
        when(mapper.selectById(1L)).thenReturn(strategy);
        return mapper;
    }

    private static TargetBacktestService service(List<KLine> h4, List<KLine> m5,
                                                 BinanceFuturesHistoryClient futures,
                                                 BacktestService backtest, StrategyMapper mapper) {
        KLineStore store = mock(KLineStore.class);
        when(store.query(anyString(), anyString(), any(KLineInterval.class),
                any(Long.class), any(Long.class), anyInt(), anyBoolean()))
                .thenAnswer(inv -> {
                    KLineInterval iv = inv.getArgument(2);
                    long from = inv.getArgument(3);
                    long to = inv.getArgument(4);
                    List<KLine> source = iv == KLineInterval.H4 ? h4 : m5;
                    List<KLine> result = new ArrayList<>();
                    for (KLine k : source) {
                        long t = k.getOpenTime();
                        if (t < from || t > to) continue;
                        result.add(k);
                    }
                    if (!Boolean.TRUE.equals(inv.getArgument(6))) java.util.Collections.reverse(result);
                    return result;
                });
        TargetBacktestService service = new TargetBacktestService(store, backtest, mapper);
        if (futures != null) ReflectionTestUtils.setField(service, "futuresHistoryClient", futures);
        return service;
    }

    private static List<KLine> h4Bars(long lastOpenTime, int count, int breakoutIndex, Boolean closed) {
        List<KLine> list = new ArrayList<>(count);
        long first = lastOpenTime - (count - 1) * H4;
        for (int i = 0; i < count; i++) {
            long t = first + i * H4;
            boolean breakout = i == breakoutIndex;
            list.add(h4Bar(t, breakout, closed));
        }
        return list;
    }

    private static KLine h4Bar(long openTime, boolean breakout, Boolean closed) {
        BigDecimal open = bd(breakout ? 8 : 7);
        BigDecimal high = bd(breakout ? 12 : 10);
        BigDecimal low = bd(breakout ? 6 : 5);
        BigDecimal close = bd(breakout ? 11 : 7);
        return KLine.builder()
                .exchange(EXCHANGE).symbol(SYMBOL).interval(KLineInterval.H4)
                .openTime(openTime).closeTime(openTime + H4 - 1)
                .open(open).high(high).low(low).close(close)
                .volume(BigDecimal.ONE).closed(closed).build();
    }

    private static List<KLine> m5Bars(long firstOpen, long lastOpen, Set<Long> skipped,
                                      double open, double high, double low, double close, Boolean closed) {
        List<KLine> list = new ArrayList<>();
        for (long t = firstOpen; t <= lastOpen; t += M5) {
            if (skipped.contains(t)) continue;
            list.add(m5Bar(t, open, high, low, close, closed));
        }
        return list;
    }

    private static KLine m5Bar(long openTime, double open, double high, double low, double close,
                               Boolean closed) {
        return KLine.builder()
                .exchange(EXCHANGE).symbol(SYMBOL).interval(KLineInterval.M5)
                .openTime(openTime).closeTime(openTime + M5 - 1)
                .open(bd(open)).high(bd(high)).low(bd(low)).close(bd(close))
                .volume(BigDecimal.ONE).closed(closed).build();
    }

    private static FakeFutures futuresFor(List<KLine> actualBars, double basis) {
        Map<Long, BigDecimal> closes = new HashMap<>();
        for (KLine k : actualBars) {
            closes.put(k.getOpenTime(), k.getClose().add(bd(basis)));
        }
        return new FakeFutures(closes);
    }

    private static BigDecimal bd(double value) {
        return BigDecimal.valueOf(value);
    }

    private static final class FakeFutures extends BinanceFuturesHistoryClient {
        final Map<Long, BigDecimal> allCloses;
        final List<Long> requested = new ArrayList<>();

        FakeFutures(Map<Long, BigDecimal> allCloses) {
            super(null, null, null, "");
            this.allCloses = allCloses;
        }

        @Override
        public synchronized Map<Long, BigDecimal> closes(String symbol, KLineInterval interval,
                                                         List<Long> openTimes) {
            Map<Long, BigDecimal> result = new HashMap<>();
            for (Long t : openTimes) {
                requested.add(t);
                if (allCloses.containsKey(t)) result.put(t, allCloses.get(t));
            }
            return result;
        }

        @Override
        public synchronized TreeMap<Long, BigDecimal> fundingRates(String symbol, long startTime, long endTime) {
            return new TreeMap<>();
        }
    }
}
