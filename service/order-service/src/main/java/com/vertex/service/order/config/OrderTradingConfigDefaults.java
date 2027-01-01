package com.vertex.service.order.config;

import com.vertex.api.config.TradingConfigDefaults;
import lombok.RequiredArgsConstructor;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 交易模块的 yaml 默认值 */
@Component
@Order(2)
@RequiredArgsConstructor
public class OrderTradingConfigDefaults implements TradingConfigDefaults {

    private final TradingProperties properties;

    @Override
    public Map<String, String> values() {
        return Map.of(
                "trading.tp-maker-live-enabled", String.valueOf(properties.isTpMakerLiveEnabled()),
                "trading.target-live-enabled", String.valueOf(properties.isTargetLiveEnabled()),
                "trading.realtime-stop-enabled", String.valueOf(properties.isRealtimeStopEnabled()),
                "trading.realtime-tp-max-pullback-pct", properties.getRealtimeTpMaxPullbackPct().toPlainString(),
                "trading.slippage.max-slippage-pct", properties.getSlippage().getMaxSlippagePct().toPlainString(),
                "trading.slippage.limit-price-pct", properties.getSlippage().getLimitPricePct().toPlainString());
    }

    @Override
    public Telegram telegram() {
        TradingProperties.Telegram t = properties.getTelegram();
        return new Telegram(t.getBotToken(), t.getChatId(), t.getApiUrl());
    }
}
