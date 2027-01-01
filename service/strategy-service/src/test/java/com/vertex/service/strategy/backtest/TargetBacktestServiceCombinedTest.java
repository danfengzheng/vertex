package com.vertex.service.strategy.backtest;

import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.strategy.CombinedBacktestConfigDTO;
import com.vertex.model.dto.strategy.TargetBacktestConfigDTO;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.vo.strategy.BacktestResultVO;
import com.vertex.model.vo.strategy.BacktestResultVO.TradeRecord;
import com.vertex.model.vo.strategy.CombinedBacktestResultVO;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.mapper.StrategyMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

import static com.vertex.service.strategy.backtest.TargetBacktestServiceSlowTest.assertMoney;
import static com.vertex.service.strategy.backtest.TargetBacktestServiceSlowTest.assertRecord;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

/** 合并回测手算用例：一多一空、共用权益、同刻顺序、两腿盈亏拆分与参数校验 */
class TargetBacktestServiceCombinedTest {

    private static final long M5 = KLineInterval.M5.getMillis();
    private static final long H4 = KLineInterval.H4.getMillis();

    @Test
    void combinedSharedEquityFeesFundingAndSameBarOrder() {
        Fixture f = new Fixture(0L);
        f.previous(100, 100);
        for (int i = 0; i < 3; i++) f.bar(i * M5, 100, 100, 100, 100, 100);
        f.bar(3 * M5, 100, 105, 100, 105, 105);
        for (int i = 4; i < 48; i++) f.bar(i * M5, 105, 105, 105, 105, 105);
        long endTime = H4;
        f.targets.put(0L, 1);
        // 2*M5 的结算恰好是开仓成交时刻，跳过；3*M5 的结算在平仓前先扣
        f.fundingRates.put(2 * M5, new BigDecimal("0.01"));
        f.fundingRates.put(3 * M5, new BigDecimal("0.001"));
        TradeRecord trade = TradeRecord.builder()
                .type("LONG").entryTime(M5).exitTime(3 * M5)
                .entryPrice(bd(100)).exitPrice(bd(105)).exitReason("SIGNAL").build();

        CombinedBacktestResultVO r = simulate(f, endTime, List.of(trade),
                slowParams(0L, endTime, "0.5", 1, "0.001", "0", "0", "10000"),
                "0.5", 2, "0.001", "0");

        assertMoney("10504.81", r.getFinalCapital());
        assertMoney("504.81", r.getTotalProfit());
        assertMoney("5.05", r.getReturnRate());
        // bar2 同时扣慢腿资金费（快腿开仓时刻跳过），bar3 两腿均扣
        assertMoney("0.34", r.getMaxDrawdown());
        assertMoney("22.58", r.getTotalFee());
        assertMoney("23.25", r.getTotalFunding());
        assertMoney("459.59", r.getFastProfit());
        assertMoney("20.07", r.getFastFee());
        assertMoney("9.79", r.getFastFunding());
        assertEquals(1, r.getFastTradeCount());
        assertMoney("45.22", r.getSlowProfit());
        assertMoney("2.51", r.getSlowFee());
        assertMoney("13.46", r.getSlowFunding());
        assertEquals(1, r.getSlowRebalanceCount());
        assertEquals(0, r.getSlowStopLossCount());
        assertEquals(2, r.getSlowRebalances().size());
        assertRecord(r.getSlowRebalances().get(0), 0L, "INITIAL", 0, 1,
                "12.23775000", "12.23775000", "100.00000000", "9998.78");
        assertRecord(r.getSlowRebalances().get(1), endTime, "END_OF_BACKTEST", 1, 0,
                "-12.23775000", "0.00000000", "105.00000000", "10504.81");

        // 两腿净盈亏、手续费、资金费与总权益变化严格对应
        assertZero(r.getTotalProfit().subtract(r.getFastProfit()).subtract(r.getSlowProfit()));
        assertZero(r.getTotalFee().subtract(r.getFastFee()).subtract(r.getSlowFee()));
        assertZero(r.getTotalFunding().subtract(r.getFastFunding()).subtract(r.getSlowFunding()));
        assertZero(r.getFinalCapital().subtract(r.getInitialCapital()).subtract(r.getTotalProfit()));
    }

    @Test
    void combinedShortUsesWorstOfHighAndLowForDrawdown() {
        Fixture f = new Fixture(0L);
        f.previous(100, 100);
        f.bar(0, 100, 100, 100, 100, 100);
        f.bar(M5, 100, 105, 90, 90, 90);
        f.targets.put(0L, 0);
        TradeRecord trade = TradeRecord.builder()
                .type("SHORT").entryTime(0L).exitTime(M5)
                .entryPrice(bd(100)).exitPrice(bd(90)).exitReason("SIGNAL").build();

        CombinedBacktestResultVO r = simulate(f, 2 * M5, List.of(trade),
                slowParams(0L, 2 * M5, "0.5", 1, "0", "0", "0", "10000"),
                "0.5", 1, "0", "0");

        assertMoney("10490.00", r.getFinalCapital());
        assertMoney("490.00", r.getTotalProfit());
        assertMoney("4.90", r.getReturnRate());
        // 空头在高点 105 时最差权益 9755 → 回撤 2.45%
        assertMoney("2.45", r.getMaxDrawdown());
        assertMoney("490.00", r.getFastProfit());
        assertMoney("0.00", r.getSlowProfit());
        assertEquals(1, r.getFastTradeCount());
        assertEquals(0, r.getSlowRebalanceCount());
    }

    @Test
    void slowRebalanceEquityIncludesFastUnrealizedPnl() {
        Fixture f = new Fixture(0L);
        f.previous(100, 100);
        for (int i = 0; i < 47; i++) f.bar(i * M5, 100, 100, 100, 100, 100);
        f.bar(47 * M5, 100, 110, 100, 110, 110);
        for (int i = 48; i < 50; i++) f.bar(i * M5, 110, 110, 110, 110, 110);
        long endTime = 50 * M5;
        f.targets.put(0L, 0);
        f.targets.put(H4, 4);
        TradeRecord trade = TradeRecord.builder()
                .type("LONG").entryTime(0L).exitTime(49 * M5)
                .entryPrice(bd(100)).exitPrice(bd(110)).exitReason("SIGNAL").build();

        CombinedBacktestResultVO r = simulate(f, endTime, List.of(trade),
                slowParams(0L, endTime, "0.5", 1, "0", "0", "0", "10000"),
                "0.5", 1, "0", "0");

        assertEquals(1, r.getSlowRebalanceCount());
        // 调仓时总权益 = 10000 + 快腿浮盈 49×10 = 10490，档位 4 → 10490×0.49/110
        assertRecord(r.getSlowRebalances().get(0), H4, "REBALANCE", 0, 4,
                "46.72818182", "46.72818182", "110.00000000", "10490.00");
        assertMoney("10490.00", r.getFinalCapital());
        assertMoney("490.00", r.getFastProfit());
        assertMoney("0.00", r.getSlowProfit());
    }

    @Test
    void validationRejectsInvalidRangesAndStagedTakeProfit() {
        KLineStore store = mock(KLineStore.class);
        BacktestService backtest = mock(BacktestService.class);
        StrategyMapper mapper = mock(StrategyMapper.class);
        TargetBacktestService service = new TargetBacktestService(store, backtest, mapper);

        TargetBacktestConfigDTO slow = new TargetBacktestConfigDTO();
        slow.setSymbol("ETHUSDT");
        slow.setStartTime(1L);
        slow.setEndTime(H4);
        slow.setPositionRatio(bd("0.5"));
        slow.setLeverage(1);
        assertTrue(assertThrows(BizException.class, () -> service.runTargetBacktest(slow))
                .getMessage().contains("对齐"));

        slow.setStartTime(0L);
        slow.setLeverage(0);
        assertTrue(assertThrows(BizException.class, () -> service.runTargetBacktest(slow))
                .getMessage().contains("杠杆"));
        slow.setLeverage(1);
        slow.setPositionRatio(bd("1.5"));
        assertTrue(assertThrows(BizException.class, () -> service.runTargetBacktest(slow))
                .getMessage().contains("仓位比例"));
        slow.setPositionRatio(bd("0.5"));
        slow.setStopLossRatio(bd("0.6"));
        assertTrue(assertThrows(BizException.class, () -> service.runTargetBacktest(slow))
                .getMessage().contains("止损"));
        slow.setStopLossRatio(null);
        slow.setEndTime(0L);
        assertTrue(assertThrows(BizException.class, () -> service.runTargetBacktest(slow))
                .getMessage().contains("结束时间"));

        Strategy strategy = new Strategy();
        strategy.setId(1L);
        strategy.setName("fast");
        strategy.setExchange("binance");
        strategy.setSymbol("ETHUSDT");
        strategy.setInterval(KLineInterval.M5);
        strategy.setLeverage(2);
        strategy.setPositionRatio(bd("0.5"));
        when(mapper.selectById(1L)).thenReturn(strategy);

        CombinedBacktestConfigDTO combined = combinedConfig(0L, H4);
        strategy.setTakeProfitSize1(bd("50"));
        strategy.setTakeProfitPct1(bd("1"));
        assertTrue(assertThrows(BizException.class, () -> service.runCombinedBacktest(combined))
                .getMessage().contains("分阶段止盈"));
        verifyNoInteractions(backtest);
        strategy.setTakeProfitSize1(null);
        strategy.setTakeProfitPct1(null);

        strategy.setSymbol("BTCUSDT");
        assertTrue(assertThrows(BizException.class, () -> service.runCombinedBacktest(combined))
                .getMessage().contains("交易对"));
        strategy.setSymbol("ETHUSDT");
        strategy.setInterval(KLineInterval.H4);
        assertTrue(assertThrows(BizException.class, () -> service.runCombinedBacktest(combined))
                .getMessage().contains("周期"));
        strategy.setInterval(KLineInterval.M5);
        strategy.setExchange("okx");
        assertTrue(assertThrows(BizException.class, () -> service.runCombinedBacktest(combined))
                .getMessage().contains("交易所"));
        strategy.setExchange("binance");

        BacktestResultVO fastResult = BacktestResultVO.builder()
                .trades(List.of(TradeRecord.builder()
                        .type("LONG").entryTime(0L).exitTime(M5)
                        .entryPrice(bd(100)).exitPrice(bd(101))
                        .exitReason("TAKE_PROFIT_1").build()))
                .build();
        when(backtest.runBacktestUncached(any())).thenReturn(fastResult);
        assertTrue(assertThrows(BizException.class, () -> service.runCombinedBacktest(combined))
                .getMessage().contains("分阶段止盈"));
    }

    @Test
    void makerExitOfFastLegIsChargedItsOwnFee() {
        Fixture f = new Fixture(0L);
        f.previous(100, 100);
        for (int i = 0; i < 48; i++) f.bar(i * M5, 100, 100, 100, 100, 100);
        f.targets.put(0L, 0);
        TradeRecord.TradeRecordBuilder trade = TradeRecord.builder().type("LONG").entryTime(M5).exitTime(3 * M5)
                .entryPrice(bd(100)).exitPrice(bd(100)).exitReason("TAKE_PROFIT");
        TargetBacktestService.SlowParams slow = slowParams(0L, H4, "0", 1, "0", "0", "0", "10000");
        BigDecimal taker = simulate(f, H4, List.of(trade.build()), slow, "0.5", 2, "0.001", "0").getFastFee();
        BigDecimal maker = simulate(f, H4, List.of(trade.exitFeeRate(bd("0.0002")).build()), slow,
                "0.5", 2, "0.001", "0").getFastFee();
        assertMoney("19.58", taker);   // 名义 9790.2（含实盘 0.98 余量）：开 0.001 + 平 0.001
        assertMoney("11.75", maker);   // 平仓改按 0.0002
    }

    @Test
    void makerRequestIsPassedToTheFastLegOrRejected() {
        StrategyMapper mapper = mock(StrategyMapper.class);
        BacktestService backtest = mock(BacktestService.class);
        TargetBacktestService service = new TargetBacktestService(mock(KLineStore.class), backtest, mapper);
        Strategy strategy = new Strategy();
        strategy.setId(1L);
        strategy.setExchange("binance");
        strategy.setSymbol("ETHUSDT");
        strategy.setInterval(KLineInterval.M5);
        strategy.setLeverage(2);
        strategy.setPositionRatio(bd("0.5"));
        when(mapper.selectById(1L)).thenReturn(strategy);

        CombinedBacktestConfigDTO c = combinedConfig(0L, H4);
        c.setTpMaker(true);
        c.setMakerFeeRate(bd("0.0001"));
        when(backtest.runBacktestUncached(any())).thenThrow(new IllegalStateException("captured"));
        assertThrows(IllegalStateException.class, () -> service.runCombinedBacktest(c));
        verify(backtest).runBacktestUncached(argThat(fast ->
                Boolean.TRUE.equals(fast.getTpMaker()) && bd("0.0001").equals(fast.getMakerFeeRate())));

        c.setFastPositionRatio(bd("0"));
        assertTrue(assertThrows(BizException.class, () -> service.runCombinedBacktest(c))
                .getMessage().contains("止盈挂单"));

        TargetBacktestConfigDTO slow = new TargetBacktestConfigDTO();
        slow.setSymbol("ETHUSDT");
        slow.setStartTime(0L);
        slow.setEndTime(H4);
        slow.setPositionRatio(bd("0.5"));
        slow.setLeverage(1);
        slow.setTpMaker(true);
        assertTrue(assertThrows(BizException.class, () -> service.runTargetBacktest(slow))
                .getMessage().contains("止盈挂单"));
    }

    @Test
    void combinedResultCarriesFastLegMakerInfo() {
        CombinedBacktestResultVO r = CombinedBacktestResultVO.builder().build();
        TargetBacktestService.describeFastMaker(r, BacktestResultVO.builder()
                .tpMaker(true).makerFeeRate(bd("0.0002")).tpMakerFills(3).tpMakerNote("n").build());
        assertEquals(Boolean.TRUE, r.getTpMaker());
        assertEquals(3, r.getTpMakerFills());
        assertEquals("n", r.getTpMakerNote());
    }

    private static CombinedBacktestConfigDTO combinedConfig(long start, long end) {
        CombinedBacktestConfigDTO c = new CombinedBacktestConfigDTO();
        c.setStrategyId(1L);
        c.setSymbol("ETHUSDT");
        c.setStartTime(start);
        c.setEndTime(end);
        c.setPositionRatio(bd("0.5"));
        c.setLeverage(1);
        return c;
    }

    private static CombinedBacktestResultVO simulate(Fixture f, long endTime, List<TradeRecord> trades,
                                                     TargetBacktestService.SlowParams slow,
                                                     String fastRatio, int fastLev, String fastFee,
                                                     String fastSlip) {
        TargetBacktestService service = new TargetBacktestService(null, null, null);
        TargetBacktestService.CombinedParams p = new TargetBacktestService.CombinedParams(slow,
                new BigDecimal(fastRatio), fastLev, new BigDecimal(fastFee), new BigDecimal(fastSlip));
        return service.simulateCombined(f.bars, f.previous, f.targets, f.futuresCloses,
                f.fundingRates, trades, p, "FUTURES");
    }

    private static TargetBacktestService.SlowParams slowParams(long start, long end, String ratio, int lev,
                                                               String fee, String slip, String stop, String cap) {
        return TargetBacktestServiceSlowTest.params(start, end, ratio, lev, fee, slip, stop, cap);
    }

    private static void assertZero(BigDecimal value) {
        assertEquals(0, value.signum(), () -> "expected zero but was " + value);
    }

    private static BigDecimal bd(double value) {
        return BigDecimal.valueOf(value);
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }

    private static final class Fixture {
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

        void bar(long openTime, double open, double high, double low, double close, double futuresClose) {
            bars.add(TargetBacktestServiceSlowTest.bar(openTime, open, high, low, close));
            futuresCloses.put(openTime, BigDecimal.valueOf(futuresClose));
        }
    }
}
