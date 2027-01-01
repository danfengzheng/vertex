package com.vertex.service.strategy.backtest;

import com.alibaba.fastjson2.JSON;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.vo.strategy.BacktestResultVO;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/** 止盈挂单关闭时，结果和缓存 key 与加这个功能之前逐字段一致（期望值由改动前的代码生成） */
class BacktestTpMakerOffGoldenTest {

    private static final String RESULT = "{\"cached\":false,\"endTime\":122700000,\"equityCurve\":[{\"equity\":10000.00,\"time\":120000000},{\"equity\":9995.61,\"time\":122700000}],\"feeRate\":0.0005,\"finalCapital\":9995.61,\"initialCapital\":10000.00,\"losingTrades\":1,\"maxDrawdown\":1.68,\"maxDrawdownDuration\":2,\"positionRatio\":0.5,\"priceSource\":\"FUTURES\",\"profitLossRatio\":0.32,\"returnRate\":-0.04,\"sharpeRatio\":0.00,\"slippageRate\":0.0002,\"startTime\":120000000,\"strategyId\":1,\"strategyName\":\"t\",\"totalFee\":38.96,\"totalFunding\":9.80,\"totalProfit\":-4.39,\"totalTrades\":4,\"trades\":[{\"entryPrice\":995.19900000,\"entryTime\":120000000,\"exitPrice\":1000.95075980,\"exitReason\":\"TAKE_PROFIT\",\"exitTime\":120600000,\"fee\":9.7762,\"funding\":9.7951,\"profit\":36.77,\"profitPercent\":0.74,\"quantity\":9.79510000,\"type\":\"LONG\"},{\"entryPrice\":1007.79840000,\"entryTime\":120900000,\"exitPrice\":1024.15915887,\"exitReason\":\"STOP_LOSS\",\"exitTime\":121200000,\"fee\":9.8698,\"funding\":0.0000,\"profit\":-168.81,\"profitPercent\":-3.36,\"quantity\":9.71453987,\"type\":\"SHORT\"},{\"entryPrice\":1030.79380000,\"entryTime\":121500000,\"exitPrice\":1016.68915917,\"exitReason\":\"TAKE_PROFIT\",\"exitTime\":121800000,\"fee\":9.5606,\"funding\":0.0000,\"profit\":122.16,\"profitPercent\":2.48,\"quantity\":9.33890453,\"type\":\"SHORT\"},{\"entryPrice\":1018.20360000,\"entryTime\":122100000,\"exitPrice\":1019.79600000,\"exitReason\":\"END_OF_BACKTEST\",\"exitTime\":122400000,\"fee\":9.7567,\"funding\":0.0000,\"profit\":5.49,\"profitPercent\":0.11,\"quantity\":9.57477923,\"type\":\"LONG\"}],\"winRate\":75.00,\"winningTrades\":3}";
    private static final String KEY = "9aa9140d3f68b1899921ca3d1644377ed8c6caf1a514639bf8f37c52f3206dbe";

    private BacktestResultVO scenario(BacktestTestKit kit) {
        kit.strategy.setStopLossPct(new BigDecimal("2"));
        kit.strategy.setTakeProfitPct(new BigDecimal("1"));
        kit.plan.put(kit.bar(1000, 1000, 1000, 1000, 995), SignalType.BUY);
        long b = kit.bar(1000, 1005, 999, 1004, 999);
        kit.funding.put(b + BacktestTestKit.M5, new BigDecimal("0.001"));
        kit.bar(1004, 1015, 1003, 1012, 1008);        // 多单止盈
        kit.plan.put(kit.bar(1012, 1012, 1012, 1012, 1008), SignalType.SELL);
        kit.bar(1012, 1040, 1011, 1035, 1031);        // 空单止损
        kit.plan.put(kit.bar(1035, 1035, 1035, 1035, 1031), SignalType.SELL);
        kit.bar(1035, 1036, 1020, 1022, 1018);        // 空单止盈
        kit.plan.put(kit.bar(1022, 1022, 1022, 1022, 1018), SignalType.BUY);
        kit.bar(1022, 1025, 1020, 1024, 1020);        // 结束时平仓
        kit.useCache();
        BacktestResultVO r = kit.service.runBacktest(kit.config());
        r.setCachedAt(null);
        return r;
    }

    @Test
    void resultAndCacheKeyUnchanged() {
        BacktestResultVO r = scenario(new BacktestTestKit());
        String key = r.getCacheKey();
        r.setCacheKey(null);
        String json = JSON.toJSONString(r);
        assertEquals(RESULT, json);
        assertEquals(KEY, key);
    }
}
