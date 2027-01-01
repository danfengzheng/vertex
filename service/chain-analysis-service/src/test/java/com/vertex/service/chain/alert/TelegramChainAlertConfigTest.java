package com.vertex.service.chain.alert;

import com.vertex.api.config.ITradingConfig;
import com.vertex.api.config.TradingOverrides;
import com.vertex.service.chain.alert.impl.TelegramChainAlertNotifier;
import com.vertex.service.chain.config.ChainAnalysisProperties;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

/** 链上告警：是否启用仍由 yaml 决定，token / chat id 可由设置表提供 */
class TelegramChainAlertConfigTest {

    private volatile TradingOverrides overrides = TradingOverrides.NONE;

    @Test
    void savedValuesCountButYamlStillDecidesWhetherEnabled() {
        ChainAnalysisProperties properties = new ChainAnalysisProperties();
        properties.getTelegram().setEnabled(true);
        TelegramChainAlertNotifier notifier = new TelegramChainAlertNotifier(properties, new OkHttpClient());
        ReflectionTestUtils.setField(notifier, "tradingConfig", (ITradingConfig) () -> overrides);
        assertFalse(notifier.isEnabled());
        overrides = new TradingOverrides(null, null, null, null, null, null, null, "saved-token", "222", false, 0);
        assertTrue(notifier.isEnabled());
        properties.getTelegram().setEnabled(false);
        assertFalse(notifier.isEnabled());
    }
}
