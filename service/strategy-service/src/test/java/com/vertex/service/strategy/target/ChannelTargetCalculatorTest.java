package com.vertex.service.strategy.target;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 4h 通道档位计算单元测试：规则、抵消、严格比较、无效数据、窗口法与序列法 */
class ChannelTargetCalculatorTest {

    private static final long H4 = KLineInterval.H4.getMillis();

    @Test
    void singlePeriodBreakoutAndStrictComparisons() {
        // N=2：第 3 根（下标 2）开始更新，前 2 根高 10 低 5
        List<KLine> bars = new ArrayList<>();
        bars.add(bar(0, 10, 5, 7));
        bars.add(bar(1, 10, 5, 7));
        // 收盘 == 前高 10 不算突破
        bars.add(bar(2, 10, 5, 10));
        // 收盘 == 前低 5 不算跌破
        bars.add(bar(3, 10, 5, 7));
        bars.add(bar(4, 6, 5, 5));
        // 收盘 > 前 2 根最高价 → p=1
        bars.add(bar(5, 16, 6, 16));
        ChannelTargetCalculator.SeriesResult single = ChannelTargetCalculator.calculateSeries(bars, 2);
        assertTrue(single.valid(), single.reason());
        assertArrayEquals(new int[]{0, 0, 0, 0, 0, 1}, single.targets());
        assertEquals(5, single.determinedFrom(), "周期 2 首次收盘突破前 2 根最高价发生在下标 5");

        // p=1 时：收盘 == 前 N/2（1 根）最低价仍不清零（严格 <）
        List<KLine> reset = new ArrayList<>();
        reset.add(bar(0, 10, 6, 7));
        reset.add(bar(1, 10, 6, 7));
        reset.add(bar(2, 16, 6, 16));       // > 前高 10 → p=1
        reset.add(bar(3, 16, 6, 16));       // 保持 p=1
        reset.add(bar(4, 6, 6, 6));         // 收盘 == 前 1 根最低 6，不清零
        reset.add(bar(5, 6, 4, 6));         // 仍 == 前 1 根最低 6（bar4 low=6）
        assertArrayEquals(new int[]{0, 0, 1, 1, 1, 1},
                ChannelTargetCalculator.calculateSeries(reset, 2).targets());
    }

    @Test
    void stateResetsToZeroWhenCrossingHalfWindow() {
        // N=4，N/2=2：p=1 后收盘跌破前 2 根最低价但未跌破前 4 根最低价 → p=0
        List<KLine> bars = new ArrayList<>();
        bars.add(bar(0, 10, 1, 5));
        bars.add(bar(1, 10, 1, 5));
        bars.add(bar(2, 10, 5, 6));
        bars.add(bar(3, 10, 6, 6));
        bars.add(bar(4, 20, 7, 15));        // 收盘 15 > 前 4 根高 10 → p=1
        bars.add(bar(5, 5, 4, 4));          // 4 >= 前 4 根低 1；4 < 前 2 根低 6 → p=0
        assertArrayEquals(new int[]{0, 0, 0, 0, 1, 0},
                ChannelTargetCalculator.calculateSeries(bars, 4).targets());

        // 收盘 == 前 N/2 最低价时不清零
        bars.set(5, bar(5, 6, 6, 6));
        assertArrayEquals(new int[]{0, 0, 0, 0, 1, 1},
                ChannelTargetCalculator.calculateSeries(bars, 4).targets());
    }

    @Test
    void shortPeriodCanBeOffsetByLongPeriodBearishState() {
        // 周期 {2,6}：N=2 为 +1，N=6 仍为 -1，总和 0，不能先把 -1 截成 0
        List<KLine> bars = new ArrayList<>();
        for (int i = 0; i < 4; i++) bars.add(bar(i, 10, 5, 7));
        bars.add(bar(4, 20, 5, 7));         // 给 N=6 的前高留出 20
        bars.add(bar(5, 10, 5, 7));
        bars.add(bar(6, 11, 3, 3));         // 两个周期都跌破 → p=-1
        bars.add(bar(7, 12, 12, 12));       // N=2 突破前高 11 → +1；N=6 未破前高 20 且未过 N/2 高 20 → -1
        int[] combined = ChannelTargetCalculator.calculateSeries(bars, 2, 6).targets();
        int[] onlyShort = ChannelTargetCalculator.calculateSeries(bars, 2).targets();
        assertEquals(1, onlyShort[7]);
        assertEquals(0, combined[7], "-1 应抵消 +1 后再截断为 0");
    }

    @Test
    void invalidInputsReturnReasonInsteadOfZero() {
        ChannelTargetCalculator.Result empty = ChannelTargetCalculator.calculate(List.of());
        assertFalse(empty.valid());
        assertTrue(empty.reason().contains("空"));

        List<KLine> flat = flatBars(699);
        ChannelTargetCalculator.Result tooFew = ChannelTargetCalculator.calculate(flat);
        assertFalse(tooFew.valid());
        assertTrue(tooFew.reason().contains("700"));

        // 700 根内从未出现收盘突破前 N 根最高/最低价：状态无法确定，即使长度足够也无效
        ChannelTargetCalculator.Result undetermined = ChannelTargetCalculator.calculate(flatBars(700));
        assertFalse(undetermined.valid());
        assertTrue(undetermined.reason().contains("未确定"), undetermined.reason());
        ChannelTargetCalculator.SeriesResult undeterminedSeries =
                ChannelTargetCalculator.calculateSeries(flatBars(700));
        assertFalse(undeterminedSeries.valid());
        assertTrue(undeterminedSeries.reason().contains("未确定"), undeterminedSeries.reason());
        assertNull(undeterminedSeries.targets());
        assertEquals(-1, undeterminedSeries.determinedFrom());

        // 700 根且四个周期都已确定可以计算；下标 260 突破前 240 根高点后保持 +1 档
        List<KLine> enough = determinedBars(700);
        ChannelTargetCalculator.Result ok = ChannelTargetCalculator.calculate(enough);
        assertTrue(ok.valid(), ok.reason());
        assertEquals(4, ok.target());
        ChannelTargetCalculator.SeriesResult full = ChannelTargetCalculator.calculateSeries(enough);
        assertTrue(full.valid(), full.reason());
        assertEquals(260, full.determinedFrom());

        // 缺口
        List<KLine> gap = determinedBars(700);
        gap.remove(699);
        gap.add(bar(700, 10, 5, 7)); // openTime 从 699*H4 跳到 700*H4，中间少 1 根
        ChannelTargetCalculator.Result gapResult = ChannelTargetCalculator.calculate(gap);
        assertFalse(gapResult.valid());
        assertTrue(gapResult.reason().contains("缺口"), gapResult.reason());

        // 重复
        List<KLine> duplicate = determinedBars(701);
        duplicate.set(700, duplicate.get(699));
        ChannelTargetCalculator.Result dupResult = ChannelTargetCalculator.calculate(duplicate);
        assertFalse(dupResult.valid());
        assertTrue(dupResult.reason().contains("重复"), dupResult.reason());

        // 乱序：最后一根时间倒退
        List<KLine> unordered = determinedBars(700);
        unordered.set(699, bar(697, 10, 5, 7));
        ChannelTargetCalculator.Result orderResult = ChannelTargetCalculator.calculate(unordered);
        assertFalse(orderResult.valid());
        assertTrue(orderResult.reason().contains("乱序"), orderResult.reason());

        // 未收盘（closed=false 拒绝；closed=null 按历史数据视为已收盘）
        List<KLine> open = determinedBars(700);
        open.set(699, builder(699, 10, 5, 7).closed(false).build());
        ChannelTargetCalculator.Result openResult = ChannelTargetCalculator.calculate(open);
        assertFalse(openResult.valid());
        assertTrue(openResult.reason().contains("未收盘"), openResult.reason());

        List<KLine> nullClosed = new ArrayList<>();
        for (int i = 0; i < 700; i++) {
            boolean breakout = i == 260;
            nullClosed.add(builder(i, breakout ? 12 : 10, breakout ? 6 : 5, breakout ? 11 : 7)
                    .closed(null).build());
        }
        ChannelTargetCalculator.Result nullClosedResult = ChannelTargetCalculator.calculate(nullClosed);
        assertTrue(nullClosedResult.valid(), nullClosedResult.reason());
        assertEquals(4, nullClosedResult.target());
        ChannelTargetCalculator.SeriesResult nullClosedSeries =
                ChannelTargetCalculator.calculateSeries(nullClosed);
        assertTrue(nullClosedSeries.valid(), nullClosedSeries.reason());
        assertEquals(260, nullClosedSeries.determinedFrom());

        // 序列法同样校验，并且无效时 targets 为 null
        ChannelTargetCalculator.SeriesResult seriesGap = ChannelTargetCalculator.calculateSeries(gap);
        assertFalse(seriesGap.valid());
        assertNull(seriesGap.targets());
    }

    @Test
    void calculateWindowAndSeriesMatchNaiveReference() {
        List<KLine> bars = randomBars(850);
        int[] periods = {30, 60, 120, 240};
        int[] expected = naiveTargets(bars, periods);

        ChannelTargetCalculator.SeriesResult series = ChannelTargetCalculator.calculateSeries(bars, periods);
        assertTrue(series.valid());
        assertArrayEquals(expected, series.targets());

        // 窗口法（最近 1000，至少 700）与手写朴素循环一致
        for (int i : new int[]{700, 749, 800, 849}) {
            ChannelTargetCalculator.Result r = ChannelTargetCalculator.calculate(
                    new ArrayList<>(bars.subList(0, i + 1)), periods);
            assertTrue(r.valid(), r.reason());
            assertEquals(expected[i], r.target(), "index=" + i);
        }
    }

    private static KLine bar(int index, double high, double low, double close) {
        return builder(index, high, low, close).build();
    }

    private static KLine.KLineBuilder builder(int index, double high, double low, double close) {
        return KLine.builder()
                .exchange("binance").symbol("ETHUSDT").interval(KLineInterval.H4)
                .openTime(index * H4).closeTime(index * H4 + H4 - 1)
                .open(BigDecimal.valueOf(close)).high(BigDecimal.valueOf(high))
                .low(BigDecimal.valueOf(low)).close(BigDecimal.valueOf(close))
                .closed(true);
    }

    private static List<KLine> flatBars(int count) {
        List<KLine> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) list.add(bar(i, 10, 5, 7));
        return list;
    }

    /** 下标 260 收盘 11 严格突破前 240 根最高价 10，四个默认周期同时确定 */
    private static List<KLine> determinedBars(int count) {
        List<KLine> list = flatBars(count);
        if (count > 260) list.set(260, bar(260, 12, 6, 11));
        return list;
    }

    private static List<KLine> randomBars(int count) {
        List<KLine> list = new ArrayList<>(count);
        long seed = 123456789L;
        double price = 100.0;
        for (int i = 0; i < count; i++) {
            seed = seed * 6364136223846793005L + 1442695040888963407L;
            double change = ((seed >>> 33) % 2001 - 1000) / 1000.0;
            double open = price;
            double close = Math.max(1.0, open * (1.0 + change * 0.01));
            double high = Math.max(open, close) * 1.005;
            double low = Math.min(open, close) * 0.995;
            list.add(KLine.builder()
                    .exchange("binance").symbol("ETHUSDT").interval(KLineInterval.H4)
                    .openTime(i * H4).closeTime(i * H4 + H4 - 1)
                    .open(BigDecimal.valueOf(open)).high(BigDecimal.valueOf(high))
                    .low(BigDecimal.valueOf(low)).close(BigDecimal.valueOf(close))
                    .closed(true).build());
            price = close;
        }
        return list;
    }

    /** 测试内独立朴素实现，不使用被测类 */
    private static int[] naiveTargets(List<KLine> bars, int[] periods) {
        int n = bars.size();
        int[] states = new int[periods.length];
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            double close = bars.get(i).getClose().doubleValue();
            int sum = 0;
            for (int p = 0; p < periods.length; p++) {
                int period = periods[p];
                int half = period / 2;
                if (i >= period) {
                    double maxHigh = Double.NEGATIVE_INFINITY;
                    double minLow = Double.POSITIVE_INFINITY;
                    for (int j = i - period; j < i; j++) {
                        maxHigh = Math.max(maxHigh, bars.get(j).getHigh().doubleValue());
                        minLow = Math.min(minLow, bars.get(j).getLow().doubleValue());
                    }
                    if (close > maxHigh) {
                        states[p] = 1;
                    } else if (close < minLow) {
                        states[p] = -1;
                    } else if (states[p] == 1) {
                        double halfLow = Double.POSITIVE_INFINITY;
                        for (int j = i - half; j < i; j++) {
                            halfLow = Math.min(halfLow, bars.get(j).getLow().doubleValue());
                        }
                        if (close < halfLow) states[p] = 0;
                    } else if (states[p] == -1) {
                        double halfHigh = Double.NEGATIVE_INFINITY;
                        for (int j = i - half; j < i; j++) {
                            halfHigh = Math.max(halfHigh, bars.get(j).getHigh().doubleValue());
                        }
                        if (close > halfHigh) states[p] = 0;
                    }
                }
                sum += states[p];
            }
            out[i] = Math.max(0, sum);
        }
        return out;
    }
}
