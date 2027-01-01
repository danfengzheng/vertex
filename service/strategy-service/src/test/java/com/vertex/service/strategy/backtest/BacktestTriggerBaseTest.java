package com.vertex.service.strategy.backtest;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.vo.strategy.BacktestResultVO;
import com.vertex.model.vo.strategy.BacktestResultVO.TradeRecord;
import com.vertex.model.vo.strategy.CombinedBacktestResultVO;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.List;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 止损止盈触发价与实盘同一基准（Position.triggerBasePrice）：合约用开仓时的现货价，现货账户用成交均价。
 * <p>
 * 价格按多单书写，空单镜像为 2000 - x；价差同样取镜像。开仓信号价 1000、滑点 0.0002。
 * 每个用例先走一根“差一点到触发价”的 K 线，再走一根正好触及的，旧口径（合约开仓价作基准）两者必错其一。
 * </p>
 */
class BacktestTriggerBaseTest {

    private static final double SLIP = 0.0002;

    private BacktestTestKit kit;
    private boolean isShort;
    private double basis;

    private void setUp(String side, double basisPoints) {
        kit = new BacktestTestKit();
        isShort = "SHORT".equals(side);
        basis = basisPoints;
    }

    private double m(double x) {
        return isShort ? 2000 - x : x;
    }

    /** 按多单视角给出一根现货 K 线 */
    private long bar(double open, double high, double low, double close) {
        double c = m(close);
        return kit.bar(m(open), isShort ? m(low) : high, isShort ? m(high) : low, c, c + basis);
    }

    private long flat() {
        return bar(1000, 1000, 1000, 1000);
    }

    /** 振幅恒为 10 的预热，ATR14 = 10 */
    private void rangeWarmup() {
        for (int i = 0; i < 60; i++) bar(1000, 1005, 995, 1000);
    }

    private long openWithRange() {
        long t = bar(1000, 1005, 995, 1000);
        kit.plan.put(t, isShort ? SignalType.SELL : SignalType.BUY);
        return t;
    }

    private long open() {
        long t = flat();
        kit.plan.put(t, isShort ? SignalType.SELL : SignalType.BUY);
        return t;
    }

    private BacktestResultVO run() {
        return kit.service.runBacktest(kit.config());
    }

    /** 平仓在现货 spot 处触发：成交价 = (触发价 + 价差) 再向不利方向加滑点 */
    private void assertExit(TradeRecord t, long time, String reason, double spot) {
        assertEquals(reason, t.getExitReason());
        assertEquals(time, t.getExitTime());
        double fill = (m(spot) + basis) * (isShort ? 1 + SLIP : 1 - SLIP);
        assertEquals(fill, t.getExitPrice().doubleValue(), 1e-6);
        double entry = (m(1000) + basis) * (isShort ? 1 - SLIP : 1 + SLIP);
        // 盈亏仍按合约开仓价
        assertEquals(entry, t.getEntryPrice().doubleValue(), 1e-6);
        double pnl = t.getQuantity().doubleValue() * (isShort ? entry - fill : fill - entry);
        assertEquals(pnl - t.getFee().doubleValue(), t.getProfit().doubleValue(), 0.01);
    }

    @ParameterizedTest
    @CsvSource({"LONG,10", "LONG,-10", "SHORT,10", "SHORT,-10"})
    void percentStop(String side, double b) {
        setUp(side, b);
        kit.strategy.setStopLossPct(new BigDecimal("2"));
        open();
        bar(1000, 1000, 980.1, 1000);
        long hit = bar(1000, 1000, 980, 1000);
        assertExit(run().getTrades().get(0), hit, "STOP_LOSS", 980);
    }

    @ParameterizedTest
    @CsvSource({"LONG,10", "LONG,-10", "SHORT,10", "SHORT,-10"})
    void percentTakeProfit(String side, double b) {
        setUp(side, b);
        kit.strategy.setTakeProfitPct(new BigDecimal("1"));
        open();
        // 空单止盈价 = 基准 × 0.99，镜像后同样是 990
        bar(1000, 1009.9, 1000, 1000);
        long hit = bar(1000, 1010, 1000, 1000);
        assertExit(run().getTrades().get(0), hit, "TAKE_PROFIT", 1010);
    }

    @ParameterizedTest
    @CsvSource({"LONG,10", "LONG,-10", "SHORT,10", "SHORT,-10"})
    void atrStopAndTakeProfit(String side, double b) {
        setUp(side, b);
        kit.strategy.setAtrStopMultiplier(new BigDecimal("2"));
        kit.strategy.setAtrTakeProfitMultiplier(new BigDecimal("3"));
        rangeWarmup();
        openWithRange();
        bar(1000, 1029.9, 980.1, 1000);
        long hit = bar(1000, 1005, 980, 1000);
        openWithRange();
        bar(1000, 1029.9, 995, 1000);
        BacktestResultVO r = run();
        assertExit(r.getTrades().get(0), hit, "STOP_LOSS", 980);
        assertEquals("END_OF_BACKTEST", r.getTrades().get(1).getExitReason());
    }

    @ParameterizedTest
    @CsvSource({"LONG,10", "LONG,-10", "SHORT,10", "SHORT,-10"})
    void atrTakeProfit(String side, double b) {
        setUp(side, b);
        kit.strategy.setAtrTakeProfitMultiplier(new BigDecimal("3"));
        rangeWarmup();
        openWithRange();
        bar(1000, 1029.9, 995, 1000);
        long hit = bar(1000, 1030, 995, 1000);
        assertExit(run().getTrades().get(0), hit, "TAKE_PROFIT", 1030);
    }

    private void trailingStrategy() {
        kit.strategy.setInitialStopMultiplier(new BigDecimal("2"));
        kit.strategy.setBreakevenActivationMultiplier(BigDecimal.ONE);
        kit.strategy.setTrailingActivationMultiplier(new BigDecimal("2"));
        kit.strategy.setTrailingDistanceMultiplier(new BigDecimal("1.5"));
        rangeWarmup();
        openWithRange();
    }

    @ParameterizedTest
    @CsvSource({"LONG,10", "LONG,-10", "SHORT,10", "SHORT,-10"})
    void trailingInitialStop(String side, double b) {
        setUp(side, b);
        trailingStrategy();
        bar(1000, 1005, 980.1, 985);
        long hit = bar(985, 990, 980, 985);
        assertExit(run().getTrades().get(0), hit, "STOP_LOSS", 980);
    }

    @ParameterizedTest
    @CsvSource({"LONG,10", "LONG,-10", "SHORT,10", "SHORT,-10"})
    void trailingBreakevenActivatesAndStopsAtBase(String side, double b) {
        setUp(side, b);
        trailingStrategy();
        bar(1000, 1010, 1000, 1010);                  // 收盘 = 基准 + 1×ATR
        bar(1008, 1010, 1000.1, 1005);
        long hit = bar(1005, 1010, 1000, 1005);
        assertExit(run().getTrades().get(0), hit, "STOP_LOSS", 1000);
    }

    @ParameterizedTest
    @CsvSource({"LONG,10", "LONG,-10", "SHORT,10", "SHORT,-10"})
    void trailingStopFollowsAfterActivation(String side, double b) {
        setUp(side, b);
        trailingStrategy();
        bar(1000, 1010, 1000, 1010);
        bar(1010, 1020, 1010, 1020);                  // 收盘 = 基准 + 2×ATR，止损 1020 - 15
        bar(1015, 1015, 1005.1, 1010);
        long hit = bar(1010, 1015, 1004.9, 1010);
        TradeRecord t = run().getTrades().get(0);
        assertEquals(hit, t.getExitTime());
        assertEquals("STOP_LOSS", t.getExitReason());
        double stop = isShort ? 2000 - t.getExitPrice().doubleValue() / (1 + SLIP) + basis
                : t.getExitPrice().doubleValue() / (1 - SLIP) - basis;
        assertEquals(1005, stop, 0.05);
    }

    private void stagedStrategy() {
        kit.strategy.setStopLossPct(new BigDecimal("2"));
        kit.strategy.setTakeProfitPct1(BigDecimal.ONE);
        kit.strategy.setTakeProfitSize1(new BigDecimal("50"));
        kit.strategy.setTakeProfitPct2(new BigDecimal("2"));
        kit.strategy.setTakeProfitSize2(new BigDecimal("50"));
        kit.strategy.setMoveStopToBreakevenAfterStage(1);
    }

    @ParameterizedTest
    @CsvSource({"LONG,10", "LONG,-10", "SHORT,10", "SHORT,-10"})
    void stagedSecondTakeProfit(String side, double b) {
        setUp(side, b);
        stagedStrategy();
        open();
        bar(1000, 1009.9, 1000.1, 1005);
        long first = bar(1005, 1010, 1001, 1005);
        bar(1005, 1019.9, 1000.1, 1005);
        long second = bar(1005, 1020, 1001, 1005);
        List<TradeRecord> trades = run().getTrades();
        assertExit(trades.get(0), first, "TAKE_PROFIT_1", 1010);
        assertExit(trades.get(1), second, "TAKE_PROFIT_2", 1020);
    }

    @ParameterizedTest
    @CsvSource({"LONG,10", "LONG,-10", "SHORT,10", "SHORT,-10"})
    void stagedBreakevenStopIsAtBase(String side, double b) {
        setUp(side, b);
        stagedStrategy();
        open();
        long first = bar(1000, 1010, 1000, 1005);
        bar(1005, 1008, 1000.1, 1005);
        long stop = bar(1005, 1008, 1000, 1005);
        List<TradeRecord> trades = run().getTrades();
        assertExit(trades.get(0), first, "TAKE_PROFIT_1", 1010);
        assertExit(trades.get(1), stop, "STOP_LOSS", 1000);
    }

    @ParameterizedTest
    @CsvSource({"LONG,10", "LONG,-10", "SHORT,10", "SHORT,-10"})
    void peakDropStartsFromBase(String side, double b) {
        setUp(side, b);
        kit.strategy.setTrailingDropPct(BigDecimal.ONE);
        open();
        // 最高价从未超过基准，峰值停在开仓基准 1000
        double level = isShort ? 2000 - 1000 * 1.01 : 990;
        bar(999, 999, level + 0.1, 995);
        long hit = bar(995, 999, level, 995);
        assertExit(run().getTrades().get(0), hit, "TRAILING_DROP", level);
    }

    /** 挂单价 = 止盈价 × 合约开仓价 / 现货基准价，再按 tick 取整（与 TpMakerService.makerPrice 一致） */
    @ParameterizedTest
    @CsvSource({"LONG,10,1040.6,1040.7", "SHORT,-10,960.1,960.0"})
    void makerPriceIsScaledByEntryOverBase(String side, double b, String order, double through) {
        setUp(side, b);
        kit.strategy.setAtrTakeProfitMultiplier(new BigDecimal("3"));
        rangeWarmup();
        openWithRange();
        long near = bar(1000, 1005, 995, 1000);
        double short1 = isShort ? through + 0.1 : through - 0.1;
        kit.futuresRange(near, isShort ? 1000 : short1, isShort ? short1 : 1000);
        long hit = bar(1000, 1005, 995, 1000);
        kit.futuresRange(hit, isShort ? 1000 : through, isShort ? through : 1000);
        var c = kit.config();
        c.setTpMaker(true);
        TradeRecord t = kit.service.runBacktest(c).getTrades().get(0);
        assertEquals("MAKER", t.getExitMethod());
        assertEquals(hit, t.getExitTime());
        assertEquals(0, new BigDecimal(order).compareTo(t.getExitPrice()), t.getExitPrice().toPlainString());
    }

    /** 现货账户实盘没有现货基准价，基准就是成交均价（含滑点）：与修复前一致 */
    @ParameterizedTest
    @CsvSource({"LONG"})
    void spotAccountKeepsFillPriceAsBase(String side) {
        setUp(side, 0);
        kit.strategy.setLeverage(1);
        kit.strategy.setStopLossPct(new BigDecimal("2"));
        open();
        long hit = bar(1000, 1000, 980.1, 1000);   // 1000.2 × 0.98 = 980.196
        TradeRecord t = run().getTrades().get(0);
        assertEquals(hit, t.getExitTime());
        assertEquals(980.196 * (1 - SLIP), t.getExitPrice().doubleValue(), 1e-6);
    }

    /** 合约数据不可用退回现货价时，实盘基准仍是不含滑点的现货价 */
    @ParameterizedTest
    @CsvSource({"LONG", "SHORT"})
    void futuresSpotFallbackUsesSignalPrice(String side) {
        setUp(side, 0);
        kit.strategy.setStopLossPct(new BigDecimal("2"));
        open();
        bar(1000, 1000, 980.1, 1000);
        long hit = bar(1000, 1000, 980, 1000);
        kit.futuresCloses.clear();
        BacktestResultVO r = run();
        assertEquals("SPOT_FALLBACK", r.getPriceSource());
        assertExit(r.getTrades().get(0), hit, "STOP_LOSS", 980);
    }

    /** 合并回测的快腿直接用快腿引擎的成交，随基准一起变化 */
    @ParameterizedTest
    @CsvSource({"LONG,10"})
    void combinedFastLegFollows(String side, double b) {
        setUp(side, b);
        kit.strategy.setStopLossPct(new BigDecimal("2"));
        long entry = open();
        bar(1000, 1000, 980.1, 1000);
        long hit = bar(1000, 1000, 980, 1000);
        flat();
        BacktestResultVO fast = kit.service.runBacktestUncached(kit.config());
        assertExit(fast.getTrades().get(0), hit, "STOP_LOSS", 980);

        long end = kit.bars.size() * BacktestTestKit.M5;
        int from = (int) (entry / BacktestTestKit.M5);
        List<KLine> bars = kit.bars.subList(from, kit.bars.size());
        TreeMap<Long, Integer> targets = new TreeMap<>();
        targets.put(entry, 0);
        CombinedBacktestResultVO r = new TargetBacktestService(null, null, null).simulateCombined(
                bars, kit.bars.get(from - 1), targets, new HashMap<>(kit.futuresCloses), new TreeMap<>(),
                fast.getTrades(), new TargetBacktestService.CombinedParams(
                        TargetBacktestServiceSlowTest.params(entry, end, "0", 1, "0", "0", "0", "10000"),
                        new BigDecimal("0.5"), 2, BigDecimal.ZERO, BigDecimal.ZERO), "FUTURES");
        TradeRecord t = fast.getTrades().get(0);
        BigDecimal quantity = new BigDecimal("10000").multiply(new BigDecimal("0.98"))
                .divide(t.getEntryPrice(), 8, RoundingMode.DOWN);
        assertEquals(t.getExitPrice().subtract(t.getEntryPrice()).multiply(quantity).doubleValue(),
                r.getFastProfit().doubleValue(), 0.01);
    }
}
