package com.vertex.admin.web.controller;

import com.vertex.api.config.ITradingConfigAdmin;
import com.vertex.common.core.annotation.RequiresPermission;
import com.vertex.model.dto.system.TradingConfigSaveDTO;
import com.vertex.model.vo.system.TradingConfigTestVO;
import com.vertex.model.vo.system.TradingConfigVO;
import com.vertex.web.response.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 交易设置。除权限点外，服务层另外要求管理员账户。
 */
@Tag(name = "交易设置")
@RestController
@RequestMapping("/admin/system/trading-config")
@RequiredArgsConstructor
public class TradingConfigController {

    private final ITradingConfigAdmin tradingConfig;

    @RequiresPermission("system:trading-config")
    @Operation(summary = "读取交易设置")
    @GetMapping
    public Result<TradingConfigVO> get() {
        return Result.success(tradingConfig.get());
    }

    @RequiresPermission("system:trading-config")
    @Operation(summary = "批量保存交易设置")
    @PutMapping
    public Result<TradingConfigVO> save(@RequestBody TradingConfigSaveDTO dto) {
        return Result.success(tradingConfig.save(dto));
    }

    @RequiresPermission("system:trading-config")
    @Operation(summary = "发送 Telegram 测试消息")
    @PostMapping("/test-telegram")
    public Result<TradingConfigTestVO> testTelegram() {
        return Result.success(tradingConfig.sendTestMessage());
    }
}
