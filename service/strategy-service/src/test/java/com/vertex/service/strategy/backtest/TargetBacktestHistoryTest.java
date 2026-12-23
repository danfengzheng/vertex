package com.vertex.service.strategy.backtest;

import com.vertex.model.dto.strategy.TargetBacktestConfigDTO;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.vo.strategy.TargetBacktestResultVO;
import com.vertex.model.vo.strategy.TargetBacktestResultVO.RebalanceRecord;
import com.vertex.service.quote.source.rest.BinanceFuturesHistoryClient;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.target.ChannelTargetCalculator;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 全历史核对：数据目录由环境变量 V015_DATA 指定（未设置时自动跳过），
 * 用文件数据替代 KLineStore 与合约客户端，走真实的 TargetBacktestService。
 */
class TargetBacktestHistoryTest {

    private static final long M5 = KLineInterval.M5.getMillis();
    private static final long H4 = KLineInterval.H4.getMillis();
    private static final long START_2021 = 1609459200000L; // 2021-01-01T00:00Z
    private static final long START_2024 = 1704067200000L; // 2024-01-01T00:00Z
    private static final long END_2026 = 1797984000000L;   // 2026-12-23T00:00Z（不含）

    private static Dataset dataset;

    @BeforeAll
    static void loadData() throws IOException {
        String dir = System.getenv("V015_DATA");
        Assumptions.assumeTrue(dir != null && !dir.isBlank(), "未设置 V015_DATA，跳全历史核对");
        dataset = Dataset.load(Paths.get(dir));
    }

    @Test
    void referenceSlowBacktestMatchesExpected() {
        long[][] cases = {
                {START_2021, END_2026},
                {START_2021, START_2024},
                {START_2024, END_2026}
        };
        String[] labels = {"2021-01-01~2026-12-23", "2021-01-01~2024-01-01", "2024-01-01~2026-12-23"};
        double[] expectedReturn = {100.52, 43.63, 39.49};
        double[] expectedDrawdown = {23.31, 23.31, 21.44};
        int[] expectedRebalances = {339, 189, 151};

        TargetBacktestService service = service(dataset, Long.MAX_VALUE, 1.0);
        for (int i = 0; i < cases.length; i++) {
            TargetBacktestResultVO r = run(service, cases[i][0], cases[i][1], null);
            System.out.println("V015_REF " + labels[i]
                    + " return=" + r.getReturnRate()
                    + " dd=" + r.getMaxDrawdown()
                    + " rebalance=" + r.getRebalanceCount());
            assertEquals("FUTURES", r.getPriceSource(), labels[i]);
            assertEquals(expectedRebalances[i], r.getRebalanceCount(), labels[i] + " 调仓次数");
            assertTrue(Math.abs(r.getReturnRate().doubleValue() - expectedReturn[i]) <= 0.05,
                    labels[i] + " 收益=" + r.getReturnRate() + " 期望=" + expectedReturn[i]);
            assertTrue(Math.abs(r.getMaxDrawdown().doubleValue() - expectedDrawdown[i]) <= 0.05,
                    labels[i] + " 回撤=" + r.getMaxDrawdown() + " 期望=" + expectedDrawdown[i]);
        }
    }

    @Test
    void eightPercentStopLossThreeRanges() {
        long[][] cases = {
                {START_2021, END_2026},
                {START_2021, START_2024},
                {START_2024, END_2026}
        };
        String[] labels = {"2021-01-01~2026-12-23", "2021-01-01~2024-01-01", "2024-01-01~2026-12-23"};
        TargetBacktestService service = service(dataset, Long.MAX_VALUE, 1.0);
        for (int i = 0; i < cases.length; i++) {
            TargetBacktestResultVO r = run(service, cases[i][0], cases[i][1], new BigDecimal("0.08"));
            long stopRecords = r.getRebalances().stream()
                    .filter(x -> "STOP_LOSS".equals(x.getReason())).count();
            assertEquals(r.getStopLossCount().longValue(), stopRecords, labels[i] + " 止损次数与记录不一致");
            System.out.println("V015_STOP8 " + labels[i]
                    + " return=" + r.getReturnRate()
                    + " dd=" + r.getMaxDrawdown()
                    + " rebalance=" + r.getRebalanceCount()
                    + " stops=" + r.getStopLossCount()
                    + " fee=" + r.getTotalFee()
                    + " funding=" + r.getTotalFunding());
        }
    }

    @Test
    void channelTargetSeriesAndWindowMatchFullHistoryTarget() {
        ChannelTargetCalculator.SeriesResult series = ChannelTargetCalculator.calculateSeries(dataset.h4);
        assertTrue(series.valid(), series.reason());
        assertTrue(series.determinedFrom() >= 0, "全历史四周期应全部确定");
        System.out.println("V015_DETERMINED_FROM " + series.determinedFrom());
        int[] targets = series.targets();
        assertEquals(dataset.h4.size(), dataset.h4Targets.length);
        for (int i = 0; i < dataset.h4.size(); i++) {
            int idx = i;
            assertEquals(dataset.h4Targets[idx], targets[idx], () -> "序列法 index=" + idx);
        }
        // 窗口法：只从第 2000 根以后比较（最近 1000 根窗口）；
        // 按精确预热判据，任何窗口都不应因“状态未确定”无效，不放宽判据
        int invalidWindows = 0;
        for (int i = 2000; i < dataset.h4.size(); i++) {
            int from = Math.max(0, i + 1 - ChannelTargetCalculator.WINDOW_SIZE);
            List<KLine> window = dataset.h4.subList(from, i + 1);
            ChannelTargetCalculator.Result r = ChannelTargetCalculator.calculate(window);
            int idx = i;
            if (!r.valid()) {
                invalidWindows++;
                System.out.println("V015_WINDOW_INVALID index=" + idx + " reason=" + r.reason());
                continue;
            }
            assertEquals(dataset.h4Targets[idx], r.target(), () -> "窗口法 index=" + idx);
        }
        System.out.println("V015_WINDOW_INVALID_COUNT " + invalidWindows);
        int invalidCount = invalidWindows;
        assertEquals(0, invalidCount, () -> "第 2000 根后因预热判据无效的窗口数量=" + invalidCount);
    }

    @Test
    void truncationAfterCutoffDoesNotChangeEarlierRebalances() {
        long cutoff = 1656633600000L; // 2022-07-01T00:00Z
        TargetBacktestService baselineService = service(dataset, Long.MAX_VALUE, 1.0);
        TargetBacktestResultVO baseline = run(baselineService, START_2021, START_2024, null);
        TargetBacktestService mutatedService = service(dataset, cutoff, 2.0);
        TargetBacktestResultVO mutated = run(mutatedService, START_2021, START_2024, null);

        List<RebalanceRecord> before = recordsBefore(baseline, cutoff);
        List<RebalanceRecord> mutatedBefore = recordsBefore(mutated, cutoff);
        assertFalse(before.isEmpty(), "截断时刻前应已有调仓记录");
        // 一条初始建仓 + 至少多笔调仓
        assertTrue(before.size() > 5);
        assertEquals(before, mutatedBefore, "截断时刻之前的调仓记录应完全一致");
        assertNotEquals(baseline.getRebalances(), mutated.getRebalances(), "修改后的数据应影响后续结果");
    }

    private static List<RebalanceRecord> recordsBefore(TargetBacktestResultVO result, long cutoff) {
        return result.getRebalances().stream()
                .filter(x -> x.getTime() < cutoff)
                .toList();
    }

    private static TargetBacktestResultVO run(TargetBacktestService service, long start, long end,
                                             BigDecimal stopLossRatio) {
        TargetBacktestConfigDTO c = new TargetBacktestConfigDTO();
        c.setExchange("binance");
        c.setSymbol("ETHUSDT");
        c.setStartTime(start);
        c.setEndTime(end);
        c.setPositionRatio(new BigDecimal("0.26"));
        c.setLeverage(2);
        c.setFeeRate(new BigDecimal("0.0005"));
        c.setSlippageRate(new BigDecimal("0.0002"));
        c.setStopLossRatio(stopLossRatio);
        c.setInitialCapital(new BigDecimal("10000"));
        return service.runTargetBacktest(c);
    }

    private static TargetBacktestService service(Dataset data, long mutateFrom, double factor) {
        FakeStore store = new FakeStore(data, mutateFrom, factor);
        FakeFutures futures = new FakeFutures(data, mutateFrom, factor);
        TargetBacktestService service = new TargetBacktestService(store,
                org.mockito.Mockito.mock(BacktestService.class),
                org.mockito.Mockito.mock(StrategyMapper.class));
        ReflectionTestUtils.setField(service, "futuresHistoryClient", futures);
        return service;
    }

    // ─── 数据与替身 ─────────────────────────────────────────────────────

    private static final class Dataset {
        final List<KLine> h4;
        final int[] h4Targets;
        final long[] m5Time;
        final double[] m5Open;
        final double[] m5High;
        final double[] m5Low;
        final double[] m5Close;
        final double[] m5Futures;
        final TreeMap<Long, BigDecimal> funding;

        private Dataset(List<KLine> h4, int[] h4Targets, long[] m5Time, double[] m5Open,
                        double[] m5High, double[] m5Low, double[] m5Close, double[] m5Futures,
                        TreeMap<Long, BigDecimal> funding) {
            this.h4 = h4;
            this.h4Targets = h4Targets;
            this.m5Time = m5Time;
            this.m5Open = m5Open;
            this.m5High = m5High;
            this.m5Low = m5Low;
            this.m5Close = m5Close;
            this.m5Futures = m5Futures;
            this.funding = funding;
        }

        static Dataset load(Path dir) throws IOException {
            List<KLine> h4 = new ArrayList<>();
            List<Integer> targets = new ArrayList<>();
            try (BufferedReader reader = Files.newBufferedReader(dir.resolve("h4.csv"))) {
                reader.readLine();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) continue;
                    String[] p = line.split(",");
                    long openTime = Long.parseLong(p[0]);
                    h4.add(KLine.builder()
                            .exchange("binance").symbol("ETHUSDT").interval(KLineInterval.H4)
                            .openTime(openTime).closeTime(openTime + H4 - 1)
                            .open(new BigDecimal(p[1])).high(new BigDecimal(p[2]))
                            .low(new BigDecimal(p[3])).close(new BigDecimal(p[4]))
                            .volume(BigDecimal.ONE).closed(true).build());
                    targets.add(Integer.parseInt(p[5].trim()));
                }
            }
            int[] targetArray = targets.stream().mapToInt(Integer::intValue).toArray();

            long[] m5Time = new long[700_000];
            double[] m5Open = new double[700_000];
            double[] m5High = new double[700_000];
            double[] m5Low = new double[700_000];
            double[] m5Close = new double[700_000];
            double[] m5Futures = new double[700_000];
            int count = 0;
            try (BufferedReader reader = Files.newBufferedReader(dir.resolve("m5.csv"))) {
                reader.readLine();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) continue;
                    if (count == m5Time.length) {
                        int size = m5Time.length * 2;
                        m5Time = copyOf(m5Time, size);
                        m5Open = copyOf(m5Open, size);
                        m5High = copyOf(m5High, size);
                        m5Low = copyOf(m5Low, size);
                        m5Close = copyOf(m5Close, size);
                        m5Futures = copyOf(m5Futures, size);
                    }
                    String[] p = line.split(",");
                    m5Time[count] = Long.parseLong(p[0]);
                    m5Open[count] = Double.parseDouble(p[1]);
                    m5High[count] = Double.parseDouble(p[2]);
                    m5Low[count] = Double.parseDouble(p[3]);
                    m5Close[count] = Double.parseDouble(p[4]);
                    m5Futures[count] = Double.parseDouble(p[5]);
                    count++;
                }
            }
            TreeMap<Long, BigDecimal> funding = new TreeMap<>();
            try (BufferedReader reader = Files.newBufferedReader(dir.resolve("funding.csv"))) {
                reader.readLine();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) continue;
                    String[] p = line.split(",");
                    funding.put(Long.parseLong(p[0]), new BigDecimal(p[1]));
                }
            }
            return new Dataset(h4, targetArray,
                    java.util.Arrays.copyOf(m5Time, count),
                    java.util.Arrays.copyOf(m5Open, count),
                    java.util.Arrays.copyOf(m5High, count),
                    java.util.Arrays.copyOf(m5Low, count),
                    java.util.Arrays.copyOf(m5Close, count),
                    java.util.Arrays.copyOf(m5Futures, count),
                    funding);
        }

        private static long[] copyOf(long[] array, int length) {
            return java.util.Arrays.copyOf(array, length);
        }

        private static double[] copyOf(double[] array, int length) {
            return java.util.Arrays.copyOf(array, length);
        }

        int indexOf(long openTime) {
            int idx = java.util.Arrays.binarySearch(m5Time, openTime);
            return idx >= 0 ? idx : -1;
        }

        int firstAtOrAfter(long time) {
            int idx = java.util.Arrays.binarySearch(m5Time, time);
            if (idx >= 0) return idx;
            return -idx - 1;
        }

        int lastAtOrBefore(long time) {
            int idx = java.util.Arrays.binarySearch(m5Time, time);
            if (idx >= 0) return idx;
            return -idx - 2;
        }
    }

    private static final class FakeStore implements KLineStore {
        private final Dataset data;
        private final long mutateFrom;
        private final double factor;

        FakeStore(Dataset data, long mutateFrom, double factor) {
            this.data = data;
            this.mutateFrom = mutateFrom;
            this.factor = factor;
        }

        @Override
        public List<KLine> query(String exchange, String symbol, KLineInterval interval,
                                 Long startTime, Long endTime, int limit, boolean ascending) {
            long start = startTime == null ? Long.MIN_VALUE : startTime;
            long end = endTime == null ? Long.MAX_VALUE : endTime;
            if (interval == KLineInterval.H4) {
                List<KLine> result = new ArrayList<>();
                for (KLine k : data.h4) {
                    long t = k.getOpenTime();
                    if (t < start || t > end) continue;
                    if (t >= mutateFrom) {
                        result.add(KLine.builder()
                                .exchange(k.getExchange()).symbol(k.getSymbol()).interval(k.getInterval())
                                .openTime(t).closeTime(k.getCloseTime())
                                .open(multiply(k.getOpen())).high(multiply(k.getHigh()))
                                .low(multiply(k.getLow())).close(multiply(k.getClose()))
                                .volume(k.getVolume()).closed(k.getClosed()).build());
                    } else {
                        result.add(k);
                    }
                    if (result.size() >= limit) break;
                }
                if (!ascending) java.util.Collections.reverse(result);
                return result;
            }
            if (interval != KLineInterval.M5) return List.of();
            int from = data.firstAtOrAfter(start);
            int to = data.lastAtOrBefore(end);
            if (from >= data.m5Time.length || from > to) return List.of();
            List<KLine> result = new ArrayList<>(to - from + 1);
            for (int i = from; i <= to; i++) {
                long t = data.m5Time[i];
                boolean mutate = t >= mutateFrom;
                double f = mutate ? factor : 1.0;
                result.add(KLine.builder()
                        .exchange("binance").symbol("ETHUSDT").interval(KLineInterval.M5)
                        .openTime(t).closeTime(t + M5 - 1)
                        .open(BigDecimal.valueOf(data.m5Open[i] * f))
                        .high(BigDecimal.valueOf(data.m5High[i] * f))
                        .low(BigDecimal.valueOf(data.m5Low[i] * f))
                        .close(BigDecimal.valueOf(data.m5Close[i] * f))
                        .volume(BigDecimal.ONE).closed(true).build());
                if (result.size() >= limit) break;
            }
            if (!ascending) java.util.Collections.reverse(result);
            return result;
        }

        private BigDecimal multiply(BigDecimal value) {
            return value.multiply(BigDecimal.valueOf(factor));
        }

        @Override
        public void save(KLine kline) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void saveBatch(List<KLine> klines) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<KLine> saveBatchFillingGapsOnly(List<KLine> klines) {
            throw new UnsupportedOperationException();
        }

        @Override
        public KLine getLatest(String exchange, String symbol, KLineInterval interval) {
            return null;
        }
    }

    private static final class FakeFutures extends BinanceFuturesHistoryClient {
        private final Dataset data;
        private final long mutateFrom;
        private final double factor;

        FakeFutures(Dataset data, long mutateFrom, double factor) {
            super(null, null, null, "");
            this.data = data;
            this.mutateFrom = mutateFrom;
            this.factor = factor;
        }

        @Override
        public synchronized Map<Long, BigDecimal> closes(String symbol, KLineInterval interval,
                                                         List<Long> openTimes) {
            Map<Long, BigDecimal> result = new HashMap<>(openTimes.size() * 2);
            for (Long t : openTimes) {
                if (t == null) continue;
                int idx = data.indexOf(t);
                if (idx < 0) continue;
                double value = data.m5Futures[idx] * (t >= mutateFrom ? factor : 1.0);
                result.put(t, BigDecimal.valueOf(value));
            }
            return result;
        }

        @Override
        public synchronized TreeMap<Long, BigDecimal> fundingRates(String symbol, long startTime, long endTime) {
            TreeMap<Long, BigDecimal> result = new TreeMap<>();
            NavigableMap<Long, BigDecimal> sub = data.funding.subMap(startTime, true, endTime, true);
            for (Map.Entry<Long, BigDecimal> e : sub.entrySet()) {
                BigDecimal rate = e.getKey() >= mutateFrom
                        ? e.getValue().multiply(BigDecimal.valueOf(factor)) : e.getValue();
                result.put(e.getKey(), rate);
            }
            return result;
        }
    }
}
