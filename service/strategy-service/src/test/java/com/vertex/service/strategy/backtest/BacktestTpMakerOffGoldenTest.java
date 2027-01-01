package com.vertex.service.strategy.backtest;

import com.alibaba.fastjson2.JSON;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.vo.strategy.BacktestResultVO;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 止盈挂单关闭时的结果和缓存 key 逐字段固定。期望值在引擎 v1.4（止损止盈改以开仓现货价为基准）时更新过一次：
 * 三笔触发单的平仓价随基准变化，数量、手续费、利润和汇总值随复利资金连带变化。
 */
class BacktestTpMakerOffGoldenTest {

    private static final String RESULT = "{\"cached\":false,\"endTime\":122700000,\"equityCurve\":[{\"equity\":10000.00,\"time\":120000000},{\"equity\":9961.52,\"time\":122700000}],\"feeRate\":0.0005,\"finalCapital\":9961.52,\"initialCapital\":10000.00,\"losingTrades\":1,\"maxDrawdown\":2.10,\"maxDrawdownDuration\":2,\"positionRatio\":0.5,\"priceSource\":\"FUTURES\",\"profitLossRatio\":0.27,\"returnRate\":-0.38,\"sharpeRatio\":-0.07,\"slippageRate\":0.0002,\"startTime\":120000000,\"strategyId\":1,\"strategyName\":\"t\",\"totalFee\":39.05,\"totalFunding\":9.80,\"totalProfit\":-38.48,\"totalTrades\":4,\"trades\":[{\"entryPrice\":995.19900000,\"entryTime\":120000000,\"exitPrice\":1005.79880000,\"exitReason\":\"TAKE_PROFIT\",\"exitTime\":120600000,\"fee\":9.8000,\"funding\":9.7951,\"profit\":84.23,\"profitPercent\":1.68,\"quantity\":9.79510000,\"type\":\"LONG\"},{\"entryPrice\":1007.79840000,\"entryTime\":120900000,\"exitPrice\":1028.44564800,\"exitReason\":\"STOP_LOSS\",\"exitTime\":121200000,\"fee\":9.9374,\"funding\":0.0000,\"profit\":-211.46,\"profitPercent\":-4.19,\"quantity\":9.76047936,\"type\":\"SHORT\"},{\"entryPrice\":1030.79380000,\"entryTime\":121500000,\"exitPrice\":1020.85413000,\"exitReason\":\"TAKE_PROFIT\",\"exitTime\":121800000,\"fee\":9.5847,\"funding\":0.0000,\"profit\":83.29,\"profitPercent\":1.69,\"quantity\":9.34345278,\"type\":\"SHORT\"},{\"entryPrice\":1018.20360000,\"entryTime\":122100000,\"exitPrice\":1019.79600000,\"exitReason\":\"END_OF_BACKTEST\",\"exitTime\":122400000,\"fee\":9.7234,\"funding\":0.0000,\"profit\":5.47,\"profitPercent\":0.11,\"quantity\":9.54212641,\"type\":\"LONG\"}],\"winRate\":75.00,\"winningTrades\":3}";
    private static final String KEY = "6a7080ed5634f8fe2a00facb9c712dfe782f7b3fb37d9b19c46cf86babbd5b06";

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
