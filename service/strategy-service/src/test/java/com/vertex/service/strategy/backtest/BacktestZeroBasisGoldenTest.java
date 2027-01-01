package com.vertex.service.strategy.backtest;

import com.alibaba.fastjson2.JSON;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.vo.strategy.BacktestResultVO;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** 价差为 0 且滑点为 0 时基准价就是开仓价，结果逐字段不变（期望值由修复前的代码生成） */
class BacktestZeroBasisGoldenTest {

    private static final String[] NAMES = {"STAGED", "TRAILING", "MAKER"};

    private static String run(boolean maker, Consumer<BacktestTestKit> setup) {
        BacktestTestKit kit = new BacktestTestKit();
        setup.accept(kit);
        for (int i = 0; i < 60; i++) flat(kit, 1000, 1005, 995, 1000);
        double[][] path = {
                {1000, 1005, 995, 1000}, {1000, 1012, 1000, 1011}, {1011, 1022, 1008, 1021},
                {1021, 1034, 1015, 1030}, {1030, 1031, 1004, 1006}, {1006, 1008, 975, 978},
                {978, 990, 960, 962}, {962, 975, 950, 972}, {972, 999, 971, 998}, {998, 1004, 980, 985},
                {985, 1030, 984, 1025}, {1025, 1026, 990, 995}};
        SignalType[] signals = {SignalType.BUY, null, null, null, null, SignalType.SELL, null, null,
                SignalType.BUY, null, SignalType.SELL, null};
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < path.length; i++) {
                long t = flat(kit, path[i][0], path[i][1], path[i][2], path[i][3]);
                if (signals[i] != null) kit.plan.put(t, signals[i]);
            }
        }
        var c = kit.config();
        c.setSlippageRate(BigDecimal.ZERO);
        c.setTpMaker(maker);
        BacktestResultVO r = kit.service.runBacktest(c);
        r.setCachedAt(null);
        return JSON.toJSONString(r);
    }

    private static long flat(BacktestTestKit kit, double o, double h, double l, double c) {
        return kit.bar(o, h, l, c, c);
    }

    private static String[] actual() {
        return new String[]{
                run(false, kit -> {
                    kit.strategy.setStopLossPct(new BigDecimal("3"));
                    kit.strategy.setTakeProfitPct1(BigDecimal.ONE);
                    kit.strategy.setTakeProfitSize1(new BigDecimal("50"));
                    kit.strategy.setTakeProfitPct2(new BigDecimal("3"));
                    kit.strategy.setTakeProfitSize2(new BigDecimal("30"));
                    kit.strategy.setMoveStopToBreakevenAfterStage(1);
                    kit.strategy.setTrailingDropPct(new BigDecimal("2"));
                }),
                run(false, kit -> {
                    kit.strategy.setInitialStopMultiplier(new BigDecimal("2"));
                    kit.strategy.setBreakevenActivationMultiplier(BigDecimal.ONE);
                    kit.strategy.setTrailingActivationMultiplier(new BigDecimal("2"));
                    kit.strategy.setTrailingDistanceMultiplier(new BigDecimal("1.5"));
                    kit.strategy.setAtrTakeProfitMultiplier(new BigDecimal("4"));
                }),
                run(true, kit -> {
                    kit.strategy.setAtrStopMultiplier(new BigDecimal("2"));
                    kit.strategy.setAtrTakeProfitMultiplier(new BigDecimal("1.5"));
                })};
    }

    @Test
    void identicalWithoutBasisAndSlippage() throws Exception {
        String[] actual = actual();
        var file = java.nio.file.Path.of(getClass().getResource("/backtest-zero-basis-golden.txt").toURI());
        var expected = java.nio.file.Files.readAllLines(file);
        for (int i = 0; i < actual.length; i++) assertEquals(expected.get(i), actual[i], NAMES[i]);
    }
}
