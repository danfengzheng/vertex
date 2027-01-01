package com.vertex.service.strategy.backtest;

import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.strategy.BacktestConfigDTO;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.vo.strategy.BacktestResultVO;
import com.vertex.model.vo.strategy.BacktestResultVO.TradeRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.BadSqlGrammarException;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 止盈挂单回测。开仓在 1000 收盘、滑点 0.0002、tick 0.1、止盈 1%：
 * 多单开仓价 1000.2，挂单价 1010.202 向上取整 1010.3，合约最高价到 1010.4 才成交；
 * 空单开仓价 999.8，挂单价 989.802 向下取整 989.8，合约最低价到 989.7 才成交。
 */
class BacktestTpMakerTest {

    private BacktestTestKit kit;

    @BeforeEach
    void setUp() {
        kit = new BacktestTestKit();
        kit.strategy.setTakeProfitPct(new BigDecimal("1"));
        kit.strategy.setStopLossPct(new BigDecimal("2"));
    }

    private void open(SignalType type) {
        kit.plan.put(kit.bar(1000, 1000, 1000, 1000, 1000), type);
    }

    /** 开仓后的一根：现货不碰任何止盈止损，合约高低价单独指定 */
    private long quietSpotBar(double futuresHigh, double futuresLow) {
        long t = kit.bar(1000, 1001, 999, 1000, 1000);
        kit.futuresRange(t, futuresHigh, futuresLow);
        return t;
    }

    private BacktestResultVO run() {
        BacktestConfigDTO c = kit.config();
        c.setTpMaker(true);
        return kit.service.runBacktest(c);
    }

    private static TradeRecord first(BacktestResultVO r) {
        return r.getTrades().get(0);
    }

    @Test
    void longTouchingThePriceDoesNotFill() {
        open(SignalType.BUY);
        long t = kit.bar(1000, 1030, 999, 1000, 1000);   // 现货远超止盈价
        kit.futuresRange(t, 1010.3, 999);
        BacktestResultVO r = run();
        assertEquals("END_OF_BACKTEST", first(r).getExitReason());
        assertEquals(0, r.getTpMakerFills());
    }

    @Test
    void longFillsWhenFuturesTradesOneTickThrough() {
        open(SignalType.BUY);
        quietSpotBar(1010.4, 999);                       // 现货没碰到止盈也成交
        BacktestResultVO r = run();
        TradeRecord t = first(r);
        assertEquals("TAKE_PROFIT", t.getExitReason());
        assertEquals("MAKER", t.getExitMethod());
        money("1010.3", t.getExitPrice());               // 挂单价，无滑点
        money("0.0002", t.getExitFeeRate());
        assertEquals(1, r.getTpMakerFills());
        assertEquals(Boolean.TRUE, r.getTpMaker());
        money("0.0002", r.getMakerFeeRate());
        double q = t.getQuantity().doubleValue();
        assertEquals(q * (1000.2 * 0.0005 + 1010.3 * 0.0002), t.getFee().doubleValue(), 1e-3);
        assertEquals(q * (1010.3 - 1000.2) - t.getFee().doubleValue(), t.getProfit().doubleValue(), 0.02);
    }

    @Test
    void shortNeedsOneTickThroughToo() {
        open(SignalType.SELL);
        quietSpotBar(1001, 989.8);
        quietSpotBar(1001, 989.7);
        BacktestResultVO r = run();
        TradeRecord t = first(r);
        assertEquals("TAKE_PROFIT", t.getExitReason());
        money("989.8", t.getExitPrice());
        assertEquals(kit.bars.get(kit.bars.size() - 1).getOpenTime(), t.getExitTime());
        assertEquals(1, r.getTpMakerFills());
    }

    @Test
    void gapThroughStillFillsAtTheOrderPrice() {
        open(SignalType.BUY);
        long t = kit.bar(1018, 1019, 1017, 1018, 1018);
        kit.futuresRange(t, 1019, 1017);
        money("1010.3", first(run()).getExitPrice());
    }

    @Test
    void entryBarRangeIsNotUsed() {
        long t = kit.bar(1000, 1000, 1000, 1000, 1000);
        kit.plan.put(t, SignalType.BUY);
        kit.futuresRange(t, 1050, 950);                  // 开仓前的行情
        quietSpotBar(1001, 999);
        BacktestResultVO r = run();
        assertEquals("END_OF_BACKTEST", first(r).getExitReason());
        assertEquals(0, r.getTpMakerFills());
    }

    @Test
    void stopWinsOnTheSameBar() {
        open(SignalType.BUY);
        long t = kit.bar(1000, 1001, 970, 990, 990);
        kit.futuresRange(t, 1020, 970);
        BacktestResultVO r = run();
        assertEquals("STOP_LOSS", first(r).getExitReason());
        assertEquals("TAKER", first(r).getExitMethod());
        money("0.0005", first(r).getExitFeeRate());
        assertEquals(0, r.getTpMakerFills());
    }

    @Test
    void trailingDropStopAlsoWinsOnTheSameBar() {
        kit.strategy.setStopLossPct(null);
        kit.strategy.setTrailingDropPct(new BigDecimal("1"));
        open(SignalType.BUY);
        long t = kit.bar(1000, 1000, 985, 990, 990);
        kit.futuresRange(t, 1020, 985);
        assertEquals("TRAILING_DROP", first(run()).getExitReason());
    }

    @Test
    void restingOrderFillsBeforeASignalExitOnTheSameBar() {
        open(SignalType.BUY);
        kit.plan.put(quietSpotBar(1010.4, 999), SignalType.SELL);
        assertEquals("TAKE_PROFIT", first(run()).getExitReason());
    }

    @Test
    void missingSingleFuturesBarCannotFill() {
        for (int i = 0; i < 3; i++) kit.bar(1000, 1000, 1000, 1000, 1000);
        open(SignalType.BUY);
        long t = kit.bar(1000, 1030, 999, 1000, 1000);
        kit.futuresCloses.remove(t);
        kit.futuresBars.remove(t);
        assertEquals("END_OF_BACKTEST", first(run()).getExitReason());
    }

    // ─── 缺数据 ───────────────────────────────────────────

    @Test
    void errorsWithoutFuturesDataInsteadOfUsingSpot() throws IOException {
        open(SignalType.BUY);
        quietSpotBar(1001, 999);
        when(kit.futures.closes(any(), any(), any())).thenThrow(new IOException("HTTP 451"));
        assertError("合约", this::run);
        kit.switchOn(null);                              // 跟随策略开关同样报错
        assertError("合约", () -> kit.service.runBacktest(kit.config()));
    }

    @Test
    void errorsWhenHighLowUnavailable() throws IOException {
        open(SignalType.BUY);
        quietSpotBar(1001, 999);
        when(kit.futures.bars(any(), any(), any())).thenThrow(new IOException("boom"));
        assertError("最高最低价", this::run);
    }

    @Test
    void errorsWhenTickSizeUnavailable() throws IOException {
        open(SignalType.BUY);
        quietSpotBar(1001, 999);
        when(kit.futures.tickSize(any())).thenThrow(new IOException("boom"));
        assertError("tickSize", this::run);
    }

    // ─── 适用条件与参数来源 ───────────────────────────────

    @Test
    void explicitRequestOnUnsupportedStrategyExplainsWhy() {
        open(SignalType.BUY);
        kit.strategy.setLeverage(1);
        assertError("现货", this::run);
        kit.strategy.setLeverage(2);
        kit.strategy.setTakeProfitPct(null);
        assertError("没有配置止盈", this::run);
        kit.strategy.setTakeProfitPct1(new BigDecimal("1"));
        kit.strategy.setTakeProfitSize1(new BigDecimal("100"));
        assertError("分阶段", this::run);
    }

    @Test
    void followingTheSwitchOnUnsupportedStrategyRunsMarketAndSaysSo() {
        open(SignalType.BUY);
        quietSpotBar(1020, 999);
        kit.strategy.setLeverage(1);
        kit.switchOn(null);
        BacktestResultVO r = kit.service.runBacktest(kit.config());
        assertNull(r.getTpMaker());
        assertNull(first(r).getExitMethod());
        assertTrue(r.getTpMakerNote().contains("现货"), r.getTpMakerNote());
    }

    @Test
    void followsSwitchAndExplicitValuesWin() {
        open(SignalType.BUY);
        quietSpotBar(1010.4, 999);
        kit.switchOn("0.0001");
        BacktestResultVO followed = kit.service.runBacktest(kit.config());
        assertEquals(1, followed.getTpMakerFills());
        money("0.0001", followed.getMakerFeeRate());

        BacktestConfigDTO c = kit.config();
        c.setMakerFeeRate(new BigDecimal("0"));
        money("0", kit.service.runBacktest(c).getMakerFeeRate());

        c = kit.config();
        c.setTpMaker(false);
        BacktestResultVO off = kit.service.runBacktest(c);
        assertNull(off.getTpMaker());
        assertNull(off.getTpMakerFills());
        assertEquals("END_OF_BACKTEST", first(off).getExitReason());
    }

    @Test
    void missingSwitchTableMeansOff() {
        open(SignalType.BUY);
        when(kit.switches.selectById(1L)).thenThrow(new BadSqlGrammarException("q", "select",
                new SQLException("Table 'x.stg_strategy_tp' doesn't exist", "42S02", 1146)));
        assertNull(kit.service.runBacktest(kit.config()).getTpMaker());
    }

    @Test
    void feeRateOutOfRangeIsRejected() {
        open(SignalType.BUY);
        for (String bad : new String[]{"-0.0001", "0.011"}) {
            BacktestConfigDTO c = kit.config();
            c.setTpMaker(true);
            c.setMakerFeeRate(new BigDecimal(bad));
            assertError("maker", () -> kit.service.runBacktest(c));
        }
    }

    @Test
    void cacheKeyIncludesBothMakerParameters() {
        open(SignalType.BUY);
        kit.useCache();
        BacktestConfigDTO off = kit.config();
        String offKey = kit.service.runBacktest(off).getCacheKey();
        String on = run().getCacheKey();
        BacktestConfigDTO c = kit.config();
        c.setTpMaker(true);
        c.setMakerFeeRate(new BigDecimal("0.0001"));
        String cheaper = kit.service.runBacktest(c).getCacheKey();
        assertNotEquals(offKey, on);
        assertNotEquals(on, cheaper);
        BacktestConfigDTO explicitOff = kit.config();
        explicitOff.setTpMaker(false);
        explicitOff.setMakerFeeRate(new BigDecimal("0.0001"));
        assertEquals(offKey, kit.service.runBacktest(explicitOff).getCacheKey());
    }

    private static void assertError(String contains, Runnable call) {
        BizException e = assertThrows(BizException.class, call::run);
        assertTrue(e.getMessage().contains(contains), e.getMessage());
    }

    private static void money(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), () -> expected + " != " + actual);
    }
}
