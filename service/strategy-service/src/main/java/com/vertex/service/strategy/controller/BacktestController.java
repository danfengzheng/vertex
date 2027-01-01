package com.vertex.service.strategy.controller;

import com.vertex.web.response.Result;
import com.vertex.model.dto.strategy.BacktestConfigDTO;
import com.vertex.model.dto.strategy.CombinedBacktestConfigDTO;
import com.vertex.model.dto.strategy.TargetBacktestConfigDTO;
import com.vertex.model.vo.strategy.BacktestResultVO;
import com.vertex.model.vo.strategy.CombinedBacktestResultVO;
import com.vertex.model.vo.strategy.TargetBacktestResultVO;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.service.strategy.backtest.BacktestService;
import com.vertex.service.strategy.backtest.TargetBacktestService;
import com.vertex.service.strategy.mapper.StrategyMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import com.vertex.common.core.annotation.RequiresPermission;

/**
 * 策略回测控制器
 */
@Tag(name = "策略回测")
@Validated
@RestController
@RequestMapping("/admin/backtest")
@RequiredArgsConstructor
public class BacktestController {

    private final BacktestService backtestService;
    private final TargetBacktestService targetBacktestService;
    private final StrategyMapper strategyMapper;

    @RequiresPermission("strategy:config")
    @PostMapping("/run")
    @Operation(summary = "执行策略回测")
    public Result<BacktestResultVO> runBacktest(@RequestBody @Validated BacktestConfigDTO config) {
        return Result.success(backtestService.runBacktest(config));
    }

    @RequiresPermission("strategy:config")
    @PostMapping("/quick")
    @Operation(summary = "快速回测 - 使用最近N天的数据对策略进行完整回测")
    public Result<BacktestResultVO> quickBacktest(
            @RequestParam Long strategyId,
            @RequestParam(defaultValue = "30") Integer days,
            @RequestParam(required = false) BigDecimal initialCapital,
            @RequestParam(required = false) BigDecimal positionRatio,
            @RequestParam(required = false) BigDecimal feeRate,
            @RequestParam(required = false) BigDecimal slippageRate,
            @RequestParam(required = false) Boolean tpMaker,
            @RequestParam(required = false) BigDecimal makerFeeRate) {
        long endTime = System.currentTimeMillis();
        long startTime = endTime - (long) days * 24 * 60 * 60 * 1000;

        BacktestConfigDTO config = new BacktestConfigDTO();
        config.setStrategyId(strategyId);
        config.setStartTime(startTime);
        config.setEndTime(endTime);
        config.setInitialCapital(resolveCapital(strategyId, initialCapital));
        config.setPositionRatio(positionRatio);
        config.setFeeRate(feeRate);
        config.setSlippageRate(slippageRate);
        config.setTpMaker(tpMaker);
        config.setMakerFeeRate(makerFeeRate);

        return Result.success(backtestService.runBacktest(config));
    }

    @RequiresPermission("strategy:config")
    @PostMapping("/target")
    @Operation(summary = "慢腿回测 - 4h 通道档位")
    public Result<TargetBacktestResultVO> runTargetBacktest(@RequestBody @Validated TargetBacktestConfigDTO config) {
        return Result.success(targetBacktestService.runTargetBacktest(config));
    }

    @RequiresPermission("strategy:config")
    @PostMapping("/combined")
    @Operation(summary = "合并回测 - 快慢两腿共用权益")
    public Result<CombinedBacktestResultVO> runCombinedBacktest(@RequestBody @Validated CombinedBacktestConfigDTO config) {
        return Result.success(targetBacktestService.runCombinedBacktest(config));
    }

    private BigDecimal resolveCapital(Long strategyId, BigDecimal requested) {
        if (requested != null) return requested;
        Strategy strategy = strategyMapper.selectById(strategyId);
        return strategy != null && strategy.getInitialCapital() != null
                ? strategy.getInitialCapital() : new BigDecimal("10000");
    }
}
