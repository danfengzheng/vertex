package com.vertex.service.strategy.config;

import com.vertex.api.config.TradingConfigDefaults;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 策略模块的 yaml 默认值 */
@Component
@Order(1)
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "vertex.strategy", name = "enabled", havingValue = "true", matchIfMissing = true)
public class StrategyTradingConfigDefaults implements TradingConfigDefaults {

    private final StrategyProperties properties;

    @Override
    public Map<String, String> values() {
        return Map.of("strategy.min-eval-interval-ms",
                String.valueOf(properties.getEngine().getMinEvalIntervalMs()));
    }

    @Override
    public Telegram telegram() {
        StrategyProperties.Telegram t = properties.getTelegram();
        return new Telegram(t.getBotToken(), t.getChatId(), t.getApiUrl());
    }
}
