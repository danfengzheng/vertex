package com.vertex.service.strategy.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 策略模块对交易模块开关的只读视图。
 * <p>
 * 与 order-service 的 {@code TradingProperties} 共用同一个 {@code vertex.trading} 前缀
 * （二者部署在同一个 Spring 应用里，读取同一份 application.yaml），
 * 策略模块只声明自己需要的 {@code target-live-enabled}，用于创建/修改/启用/开自动交易时
 * 判断 LIVE 的 TARGET 是否被允许。执行处的独立检查在 order-service 里用
 * {@code TradingProperties.targetLiveEnabled} 完成，二者保持一致。
 * </p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "vertex.trading")
public class TargetLiveProperties {

    /** 是否允许 TARGET（慢腿）策略走合约实盘，默认 false */
    private boolean targetLiveEnabled = false;
}
