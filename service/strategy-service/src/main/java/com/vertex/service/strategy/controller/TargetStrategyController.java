package com.vertex.service.strategy.controller;

import com.vertex.common.core.annotation.RequiresPermission;
import com.vertex.common.core.page.PageResult;
import com.vertex.model.vo.strategy.TargetRebalanceVO;
import com.vertex.model.vo.strategy.TargetStateVO;
import com.vertex.service.strategy.target.TargetStrategyQueryService;
import com.vertex.web.response.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/**
 * 4h 趋势分档（TARGET）策略的只读查询接口：当前档位状态、调仓记录。
 * <p>只对 TARGET 策略可用，其他类型的策略返回明确错误。</p>
 */
@Tag(name = "策略管理")
@Validated
@RestController
@RequestMapping("/admin/strategy")
@RequiredArgsConstructor
public class TargetStrategyController {

    private final TargetStrategyQueryService targetStrategyQueryService;

    @RequiresPermission("strategy:config")
    @GetMapping("/{id}/target/state")
    @Operation(summary = "档位状态（仅 4h 趋势分档策略）",
            description = "返回已执行档数、是否止损锁定、已处理的最近 4h K 线时间；尚无状态记录时 processed=false 并提示尚未处理")
    public Result<TargetStateVO> getState(@PathVariable Long id) {
        return Result.success(targetStrategyQueryService.getState(id));
    }

    @RequiresPermission("strategy:config")
    @GetMapping("/{id}/target/rebalances")
    @Operation(summary = "调仓记录分页（仅 4h 趋势分档策略）",
            description = "按 4h K 线时间倒序分页，字段与 stg_target_rebalance 一致")
    public Result<PageResult<TargetRebalanceVO>> pageRebalances(
            @PathVariable Long id,
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "页码最小为1") Integer pageNum,
            @RequestParam(defaultValue = "10") @Min(value = 1, message = "每页条数最小为1")
            @Max(value = 100, message = "每页条数最大为100") Integer pageSize) {
        return Result.success(targetStrategyQueryService.pageRebalances(id, pageNum, pageSize));
    }
}
