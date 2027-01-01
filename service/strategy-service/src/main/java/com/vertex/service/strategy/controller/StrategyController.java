package com.vertex.service.strategy.controller;

import com.vertex.api.strategy.IStrategyService;
import com.vertex.common.core.page.PageResult;
import com.vertex.model.dto.strategy.StrategyCreateDTO;
import com.vertex.model.dto.strategy.StrategyQueryDTO;
import com.vertex.model.dto.strategy.StrategyUpdateDTO;
import com.vertex.model.vo.strategy.StrategyUpdateResultVO;
import com.vertex.model.vo.strategy.StrategyVO;
import com.vertex.service.strategy.config.TargetLiveProperties;
import com.vertex.web.response.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import com.vertex.common.core.annotation.RequiresPermission;

/**
 * 策略管理 Controller
 */
@Tag(name = "策略管理")
@Validated
@RestController
@RequestMapping("/admin/strategy")
@RequiredArgsConstructor
public class StrategyController {

    /** 交易设置表的覆盖值；未部署时全部用 yaml */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.api.config.ITradingConfig tradingConfig = com.vertex.api.config.ITradingConfig.YAML_ONLY;

    private final IStrategyService strategyService;
    private final TargetLiveProperties targetLiveProperties;

    /** 与交易模块读同一个配置项 */
    @org.springframework.beans.factory.annotation.Value("${vertex.trading.tp-maker-live-enabled:false}")
    private boolean tpMakerLiveEnabled;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.service.strategy.mapper.StrategyTpMapper strategyTpMapper;

    @RequiresPermission("strategy:config")
    @GetMapping("/tp-maker-status")
    @Operation(summary = "止盈挂单状态", description = "全局闸门是否打开、V57 是否已执行")
    public Result<java.util.Map<String, Boolean>> tpMakerStatus() {
        boolean installed = strategyTpMapper != null;
        if (installed) {
            try {
                strategyTpMapper.selectById(-1L);
            } catch (org.springframework.jdbc.BadSqlGrammarException e) {
                installed = false;
            }
        }
        return Result.success(java.util.Map.of("liveEnabled", tradingConfig.current().tpMakerLive(tpMakerLiveEnabled),
                "installed", installed));
    }

    @RequiresPermission("strategy:config")
    @GetMapping("/target-live-status")
    @Operation(summary = "TARGET 实盘开关状态", description = "返回当前是否允许 TARGET 策略走合约实盘")
    public Result<java.util.Map<String, Boolean>> targetLiveStatus() {
        return Result.success(java.util.Map.of("enabled",
                tradingConfig.current().targetLive(targetLiveProperties.isTargetLiveEnabled())));
    }

    @RequiresPermission("strategy:config")
    @PostMapping
    @Operation(summary = "创建策略")
    public Result<Long> create(@RequestBody @Validated StrategyCreateDTO dto) {
        return Result.success(strategyService.create(dto));
    }

    @RequiresPermission("strategy:config")
    @PutMapping
    @Operation(summary = "更新策略")
    public Result<StrategyUpdateResultVO> update(@RequestBody @Validated StrategyUpdateDTO dto) {
        return Result.success(strategyService.update(dto));
    }

    @RequiresPermission("strategy:config")
    @DeleteMapping("/{id}")
    @Operation(summary = "删除策略")
    public Result<Void> delete(@PathVariable Long id) {
        strategyService.delete(id);
        return Result.success();
    }

    @RequiresPermission("strategy:config")
    @GetMapping("/{id}")
    @Operation(summary = "策略详情")
    public Result<StrategyVO> getById(@PathVariable Long id) {
        return Result.success(strategyService.getById(id));
    }

    @RequiresPermission("strategy:config")
    @GetMapping("/page")
    @Operation(summary = "策略分页查询")
    public Result<PageResult<StrategyVO>> page(@Validated StrategyQueryDTO query) {
        return Result.success(strategyService.page(query));
    }

    @RequiresPermission("strategy:config")
    @PostMapping("/{id}/enable")
    @Operation(summary = "启用策略")
    public Result<Void> enable(@PathVariable Long id) {
        strategyService.enable(id);
        return Result.success();
    }

    @RequiresPermission("strategy:config")
    @PostMapping("/{id}/disable")
    @Operation(summary = "禁用策略")
    public Result<Void> disable(@PathVariable Long id) {
        strategyService.disable(id);
        return Result.success();
    }

    @RequiresPermission("strategy:config")
    @PostMapping("/{id}/auto-trade/{autoTrade}")
    @Operation(summary = "切换自动交易状态",
               description = "只修改 autoTrade 字段（0=手动，1=自动），保留其他所有配置。" +
                             "避免通过 /update 接口切换时误清空 stopLossPct 等允许清空的字段。")
    public Result<Void> setAutoTrade(@PathVariable Long id, @PathVariable Integer autoTrade) {
        strategyService.setAutoTrade(id, autoTrade);
        return Result.success();
    }

    @RequiresPermission("strategy:config")
    @PostMapping("/{id}/copy")
    @Operation(summary = "复制策略", description = "克隆现有策略的所有配置，生成新策略（默认禁用，名称加(副本)后缀）")
    public Result<Long> copy(@PathVariable Long id) {
        return Result.success(strategyService.copy(id));
    }

    @RequiresPermission("strategy:config")
    @PostMapping("/batch/add-divergence-exit")
    @Operation(summary = "批量追加背离出场配置",
               description = "为所有当前运行中（enabled=1）的策略自动追加背离（DIVERGENCE）出场指标配置。" +
                             "若策略已包含 DIVERGENCE 出场配置则跳过，不重复添加。返回实际更新的策略数量。")
    public Result<Integer> addDivergenceExitToRunningStrategies() {
        return Result.success(strategyService.addDivergenceExitToRunningStrategies());
    }
}
