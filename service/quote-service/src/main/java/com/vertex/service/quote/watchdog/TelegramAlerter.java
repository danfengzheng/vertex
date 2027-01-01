package com.vertex.service.quote.watchdog;

import com.alibaba.fastjson2.JSONObject;
import com.vertex.api.config.Secrets;
import com.vertex.api.config.TradingOverrides;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * 独立的 Telegram 告警发送器（quote-service 内），不依赖 order-service。
 * <p>
 * 配置源：
 * <ul>
 *   <li>{@code vertex.quote.ws-watchdog.telegram-bot-token}（优先）</li>
 *   <li>{@code vertex.strategy.telegram.bot-token}（fallback）</li>
 * </ul>
 * 两者都为空则 disabled（只打日志）。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TelegramAlerter {

    /** 交易设置表的覆盖值；未部署时全部用 yaml */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.api.config.ITradingConfig tradingConfig = com.vertex.api.config.ITradingConfig.YAML_ONLY;

    private static final MediaType JSON = MediaType.parse("application/json");

    private final WsWatchdogProperties watchdogProps;

    @Value("${vertex.strategy.telegram.bot-token:}")
    private String strategyBotToken;
    @Value("${vertex.strategy.telegram.chat-id:}")
    private String strategyChatId;
    @Value("${vertex.strategy.telegram.api-url:https://api.telegram.org}")
    private String strategyApiUrl;

    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build();

    public boolean isEnabled() {
        TradingOverrides settings = tradingConfig.current();
        return hasText(effectiveBotToken(settings)) && hasText(effectiveChatId(settings));
    }

    public void alert(String message) {
        // 一次发送只取一份快照
        TradingOverrides settings = tradingConfig.current();
        String botToken = effectiveBotToken(settings);
        String chatId = effectiveChatId(settings);
        if (!hasText(botToken) || !hasText(chatId)) {
            log.warn("[TelegramAlerter] disabled (no bot-token/chat-id). Message: {}", message);
            return;
        }
        String apiUrl = effectiveApiUrl();

        JSONObject body = new JSONObject();
        body.put("chat_id", chatId);
        body.put("text", message);
        body.put("parse_mode", "HTML");

        try {
            Request req = new Request.Builder()
                    .url(apiUrl + "/bot" + botToken + "/sendMessage")
                    .post(RequestBody.create(body.toJSONString(), JSON))
                    .build();
            try (Response resp = http.newCall(req).execute()) {
                if (!resp.isSuccessful()) {
                    log.warn("[TelegramAlerter] send failed HTTP {}: {}", resp.code(),
                            resp.body() == null ? "" : Secrets.redact(resp.body().string(), botToken));
                }
            }
        } catch (Exception e) {
            log.warn("[TelegramAlerter] send exception: {}", Secrets.redact(e.getMessage(), botToken));
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** watchdog 单独配置优先，其次交易设置表，最后 strategy 的 yaml */
    private String effectiveBotToken(TradingOverrides settings) {
        return hasText(watchdogProps.getTelegramBotToken())
                ? watchdogProps.getTelegramBotToken() : settings.botToken(strategyBotToken);
    }
    private String effectiveChatId(TradingOverrides settings) {
        return hasText(watchdogProps.getTelegramChatId())
                ? watchdogProps.getTelegramChatId() : settings.chatId(strategyChatId);
    }
    private String effectiveApiUrl() {
        return watchdogProps.getTelegramApiUrl() != null && !watchdogProps.getTelegramApiUrl().isBlank()
                ? watchdogProps.getTelegramApiUrl() : strategyApiUrl;
    }
}
