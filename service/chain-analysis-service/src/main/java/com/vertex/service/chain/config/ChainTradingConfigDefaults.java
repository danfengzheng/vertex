package com.vertex.service.chain.config;

import com.vertex.api.config.TradingConfigDefaults;
import lombok.RequiredArgsConstructor;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 链上告警的 yaml Telegram 配置 */
@ConditionalOnChainEnabled
@Component
@Order(3)
@RequiredArgsConstructor
public class ChainTradingConfigDefaults implements TradingConfigDefaults {

    private final ChainAnalysisProperties properties;

    @Override
    public Telegram telegram() {
        ChainAnalysisProperties.Telegram t = properties.getTelegram();
        return new Telegram(t.getBotToken(), t.getChatId(), t.getApiUrl());
    }
}
