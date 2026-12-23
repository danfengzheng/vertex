package com.vertex.service.strategy.backtest;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.vo.strategy.TargetBacktestResultVO;
import com.vertex.model.vo.strategy.TargetBacktestResultVO.RebalanceRecord;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/** 慢腿模拟核心手算用例：调仓、均价、手续费、资金费、止损锁定、起止处理与回撤 */
class TargetBacktestServiceSlowTest {

    private static final long M5 = KLineInterval.M5.getMillis();
    private static final long H4 = KLineInterval.H4.getMillis();
    private static final long START = 0L;
    private final TargetBacktestService service = new TargetBacktestService(null, null, null);

    @Test
    void initialBuildAndFinalCloseChargeFeeAndSlippage() {
        Fixture f = new Fixture(START);
        f.previous(100, 100);
        long endTime = 2 * M5;
        f.constantBars(2, 100, 100); // 覆盖 [0, 2*M5)，无 4h 边界
        f.targets.put(START, 1);

        TargetBacktestResultVO r = service.simulateSlow(f.bars, f.previous,
                f.targets, f.futuresCloses, f.fundingRates,
                params(START, endTime, "0.5", 1, "0.001", "0.001", "0", "10000"), "FUTURES");

        assertEquals(1, r.getRebalanceCount());
        assertEquals(0, r.getStopLossCount());
        assertEquals(2, r.getRebalances().size());
        assertRecord(r.getRebalances().get(0), START, "INITIAL", 0, 1, "12.23775000", "12.23775000",
                "100.10000000", "9998.78");
        // 结束时按最后合约收盘 100×(1-0.001)=99.9 平仓并收手续费
        assertRecord(r.getRebalances().get(1), endTime, "END_OF_BACKTEST", 1, 0, "-12.23775000",
                "0.00000000", "99.90000000", "9995.10");
        assertMoney("9995.10", r.getFinalCapital());
        assertMoney("2.45", r.getTotalFee());
        assertMoney("-0.05", r.getReturnRate());
        assertMoney("0.00", r.getTotalFunding());
        assertMoney("9995.10", r.getDailyEquity().get(r.getDailyEquity().size() - 1).getEquity());
    }

    @Test
    void rebalanceAddsAndReducesWithWeightedAveragesAndFees() {
        Fixture f = new Fixture(START);
        f.previous(100, 100);
        // 0..47: 价格 100，下标 47 收盘在 4h（价格 110）并调仓到 2 档
        for (int i = 0; i < 48; i++) {
            long t = i * M5;
            double price = i == 47 ? 110 : 100;
            f.bar(t, price, price, price, price, price);
        }
        // 48..95: 价格 110/120，下标 95 收盘在 8h（价格 120）目标 1 档
        for (int i = 48; i < 96; i++) {
            long t = i * M5;
            double price = i == 95 ? 120 : 110;
            f.bar(t, price, price, price, price, price);
        }
        long endTime = 2 * H4 + M5;
        f.bar(2 * H4, 120, 120, 120, 120, 120); // 最后一根，不调仓
        f.targets.put(START, 1);
        f.targets.put(H4, 2);
        f.targets.put(2 * H4, 1);

        TargetBacktestResultVO r = service.simulateSlow(f.bars, f.previous,
                f.targets, f.futuresCloses, f.fundingRates,
                params(START, endTime, "0.5", 2, "0.001", "0.001", "0", "10000"), "FUTURES");

        assertEquals(3, r.getRebalanceCount());
        assertEquals(4, r.getRebalances().size());
        assertRecord(r.getRebalances().get(0), START, "INITIAL", 0, 1,
                "24.47550000", "24.47550000", "100.10000000", "9997.55");
        // 加仓：成交价 110×1.001=110.11，均价按数量加权
        assertRecord(r.getRebalances().get(1), H4, "REBALANCE", 1, 2,
                "21.09279656", "45.56829656", "110.11000000", "10240.23");
        // 减仓：两个均价不变，仍按原均价计算已实现盈亏
        assertRecord(r.getRebalances().get(2), 2 * H4, "REBALANCE", 2, 1,
                "-23.76287437", "21.80542219", "119.88000000", "10682.58");
        assertRecord(r.getRebalances().get(3), endTime, "END_OF_BACKTEST", 1, 0,
                "-21.80542219", "0.00000000", "119.88000000", "10679.97");
        assertMoney("10679.97", r.getFinalCapital());
        assertMoney("679.97", r.getTotalProfit());
        assertMoney("6.80", r.getReturnRate());
        assertMoney("10.24", r.getTotalFee());
        assertMoney("0.00", r.getTotalFunding());
    }

    @Test
    void stopLossGapLocksUntilZeroLevelAndUnlockDoesNotOpen() {
        Fixture f = new Fixture(START);
        f.previous(100, 100);
        // bar0 开盘 90 跳空低于止损价 99，成交价取开盘 90
        f.bar(0, 90, 95, 80, 95, 95);
        for (int i = 1; i < 145; i++) {
            long t = i * M5;
            f.bar(t, 100, 100, 100, 100, 100);
        }
        long endTime = 3 * H4 + M5;
        f.targets.put(START, 1);
        f.targets.put(H4, 2);   // 锁定中，忽略
        f.targets.put(2 * H4, 0);   // 解锁但该次不开仓
        f.targets.put(3 * H4, 1);  // 解锁后正常开仓

        TargetBacktestResultVO r = service.simulateSlow(f.bars, f.previous,
                f.targets, f.futuresCloses, f.fundingRates,
                params(START, endTime, "0.5", 1, "0", "0", "0.01", "10000"), "FUTURES");

        assertEquals(1, r.getStopLossCount());
        assertEquals(2, r.getRebalanceCount());
        assertEquals(4, r.getRebalances().size());
        assertRecord(r.getRebalances().get(1), M5, "STOP_LOSS", 1, 0,
                "-12.25000000", "0.00000000", "90.00000000", "9877.50");
        assertRecord(r.getRebalances().get(2), 3 * H4, "REBALANCE", 0, 1,
                "12.09993750", "12.09993750", "100.00000000", "9877.50");
        assertRecord(r.getRebalances().get(3), endTime, "END_OF_BACKTEST", 1, 0,
                "-12.09993750", "0.00000000", "100.00000000", "9877.50");
        assertMoney("9877.50", r.getFinalCapital());
        assertMoney("0.00", r.getTotalFee());
    }

    @Test
    void stopLossTriggersAtEqualityAndUsesStopPriceWhenOpenAbove() {
        Fixture f = new Fixture(START);
        f.previous(100, 100);
        f.bar(0, 100, 100, 99, 100, 100); // 最低价 == 止损价 99
        f.bar(M5, 100, 100, 100, 100, 100);
        f.targets.put(START, 1);
        TargetBacktestResultVO r = service.simulateSlow(f.bars, f.previous,
                f.targets, f.futuresCloses, f.fundingRates,
                params(START, 2 * M5, "0.5", 1, "0", "0", "0.01", "10000"), "FUTURES");
        assertEquals(1, r.getStopLossCount());
        assertRecord(r.getRebalances().get(1), M5, "STOP_LOSS", 1, 0,
                "-12.25000000", "0.00000000", "99.00000000", "9987.75");
        assertMoney("9987.75", r.getFinalCapital());
    }

    @Test
    void fundingAtRebalanceTimeUsesPreRebalanceQuantity() {
        Fixture f = new Fixture(START);
        f.previous(100, 100);
        for (int i = 0; i < 97; i++) {
            long t = i * M5;
            f.bar(t, 100, 100, 100, 100, 100);
        }
        f.targets.put(START, 0);
        f.targets.put(H4, 4); // 调仓至 4 档，数量 49
        f.targets.put(2 * H4, 1); // 调仓减至 1 档，数量 12.25
        // 4h 结算与首次建仓同刻：建仓前数量 0，不扣
        f.fundingRates.put(H4, new BigDecimal("0.02"));
        // 8h 结算与减仓同刻：使用减仓前数量 49（而非 12.25）
        f.fundingRates.put(2 * H4, new BigDecimal("0.01"));

        TargetBacktestResultVO r = service.simulateSlow(f.bars, f.previous,
                f.targets, f.futuresCloses, f.fundingRates,
                params(START, 2 * H4 + M5, "0.5", 1, "0", "0", "0", "10000"), "FUTURES");

        assertEquals(2, r.getRebalanceCount());
        assertRecord(r.getRebalances().get(0), H4, "REBALANCE", 0, 4,
                "49.00000000", "49.00000000", "100.00000000", "10000.00");
        assertRecord(r.getRebalances().get(1), 2 * H4, "REBALANCE", 4, 1,
                "-36.75000000", "12.25000000", "100.00000000", "10000.00");
        assertMoney("49.00", r.getTotalFunding());
        assertMoney("9951.00", r.getFinalCapital());
    }

    @Test
    void drawdownUsesIntradayLowEquityAndPeakUsesClose() {
        Fixture f = new Fixture(START);
        f.previous(100, 100);
        f.bar(0, 100, 101, 90, 110, 110);
        f.bar(M5, 110, 111, 100, 100, 100);
        f.targets.put(START, 1);
        TargetBacktestResultVO r = service.simulateSlow(f.bars, f.previous,
                f.targets, f.futuresCloses, f.fundingRates,
                params(START, 2 * M5, "0.5", 1, "0", "0", "0", "10000"), "FUTURES");
        // 最低 90 时权益 9877.5，回撤 1.225% → 1.23；收盘 110 权益 10122.5 更新峰值
        assertMoney("1.23", r.getMaxDrawdown());
        assertMoney("10000.00", r.getFinalCapital());
    }

    @Test
    void lastBarDoesNotRebalance() {
        Fixture f = new Fixture(START);
        f.previous(100, 100);
        for (int i = 0; i < 48; i++) {
            long t = i * M5;
            f.bar(t, 100, 100, 100, 100, 100);
        }
        f.targets.put(START, 0);
        f.targets.put(H4, 4); // 最后一根 5m 恰好是 4h 边界，不应调仓
        TargetBacktestResultVO r = service.simulateSlow(f.bars, f.previous,
                f.targets, f.futuresCloses, f.fundingRates,
                params(START, H4, "0.5", 1, "0", "0", "0", "10000"), "FUTURES");
        assertEquals(0, r.getRebalanceCount());
        assertTrue(r.getRebalances().isEmpty());
        assertMoney("10000.00", r.getFinalCapital());
    }

    static TargetBacktestService.SlowParams params(long start, long end, String ratio, int leverage,
                                                    String fee, String slip, String stop, String capital) {
        return new TargetBacktestService.SlowParams(start, end, new BigDecimal(ratio), leverage,
                new BigDecimal(fee), new BigDecimal(slip), new BigDecimal(stop), new BigDecimal(capital));
    }

    static void assertRecord(RebalanceRecord r, long time, String reason, int from, int to,
                             String qty, String positionAfter, String price, String equityAfter) {
        assertEquals(time, r.getTime());
        assertEquals(reason, r.getReason());
        assertEquals(from, r.getFromLevel());
        assertEquals(to, r.getToLevel());
        assertMoney(qty, r.getQuantity(), 8);
        assertMoney(positionAfter, r.getPositionAfter(), 8);
        assertMoney(price, r.getPrice(), 8);
        assertMoney(equityAfter, r.getEquityAfter(), 2);
    }

    static void assertMoney(String expected, BigDecimal actual) {
        assertMoney(expected, actual, 2);
    }

    static void assertMoney(String expected, BigDecimal actual, int scale) {
        BigDecimal exp = new BigDecimal(expected).setScale(scale, RoundingMode.HALF_UP);
        assertEquals(0, exp.compareTo(actual.setScale(scale, RoundingMode.HALF_UP)),
                () -> "expected " + expected + " but was " + actual);
    }

    static final class Fixture {
        final long startTime;
        final List<KLine> bars = new ArrayList<>();
        final Map<Long, BigDecimal> futuresCloses = new HashMap<>();
        final NavigableMap<Long, BigDecimal> fundingRates = new TreeMap<>();
        final NavigableMap<Long, Integer> targets = new TreeMap<>();
        KLine previous;

        Fixture(long startTime) {
            this.startTime = startTime;
        }

        void previous(double spotClose, double futuresClose) {
            long t = startTime - M5;
            previous = TargetBacktestServiceSlowTest.bar(t, spotClose, spotClose, spotClose, spotClose);
            futuresCloses.put(t, BigDecimal.valueOf(futuresClose));
        }

        void constantBars(int count, double spot, double futures) {
            for (int i = 0; i < count; i++) {
                bar(startTime + i * M5, spot, spot, spot, spot, futures);
            }
        }

        void bar(long openTime, double open, double high, double low, double close, double futuresClose) {
            bars.add(TargetBacktestServiceSlowTest.bar(openTime, open, high, low, close));
            futuresCloses.put(openTime, BigDecimal.valueOf(futuresClose));
        }
    }

    static KLine bar(long openTime, double open, double high, double low, double close) {
        return KLine.builder()
                .exchange("binance").symbol("ETHUSDT").interval(KLineInterval.M5)
                .openTime(openTime).closeTime(openTime + M5 - 1)
                .open(BigDecimal.valueOf(open)).high(BigDecimal.valueOf(high))
                .low(BigDecimal.valueOf(low)).close(BigDecimal.valueOf(close))
                .volume(BigDecimal.ONE).closed(true).build();
    }
}
