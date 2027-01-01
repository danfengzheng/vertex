package com.vertex.service.strategy.notify;

import com.vertex.api.config.Secrets;
import com.vertex.api.config.TradingOverrides;
import com.vertex.api.notify.INotifyConfigService;
import com.vertex.model.entity.strategy.Signal;
import com.vertex.model.vo.system.NotifyConfigVO;
import com.vertex.service.strategy.config.StrategyProperties;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 策略信号 Telegram 通知器
 * <p>
 * 当策略生成 BUY/SELL 信号时，通过 Telegram Bot API 发送通知。
 * 仅在 vertex.strategy.telegram.enabled=true 时激活。
 * 使用 HTML parse_mode，避免策略名称/描述中的特殊字符引起 Markdown 解析失败。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "vertex.strategy.telegram", name = "enabled", havingValue = "true")
public class SignalTelegramNotifier implements SignalNotifier {

    /** 交易设置表的覆盖值；未部署时全部用 yaml */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.api.config.ITradingConfig tradingConfig = com.vertex.api.config.ITradingConfig.YAML_ONLY;

    private static final MediaType JSON_MEDIA = MediaType.parse("application/json; charset=utf-8");
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("UTC"));

    private final StrategyProperties properties;
    private final OkHttpClient httpClient;

    /** 用户通知配置服务（可选注入，未部署 user-service 时降级为全局配置） */
    @Autowired(required = false)
    private INotifyConfigService notifyConfigService;

    @PostConstruct
    public void init() {
        log.info("[SignalTelegramNotifier] Telegram signal notifier activated, chatId={}, apiUrl={}",
                properties.getTelegram().getChatId(), properties.getTelegram().getApiUrl());
    }

    @Override
    public String type() {
        return "telegram";
    }

    @Override
    public void notifySignal(Signal signal) {
        String emoji;
        switch (signal.getSignalType()) {
            case BUY -> emoji = "📈";
            case SELL -> emoji = "📉";
            default -> emoji = "ℹ️";
        }

        String signalTime = signal.getSignalTime() != null
                ? TIME_FMT.format(Instant.ofEpochMilli(signal.getSignalTime()))
                : "N/A";

        // 使用 HTML 格式，避免策略名称/描述中特殊字符导致 Telegram Markdown 解析失败
        String message = String.format(
                "%s <b>信号通知</b>\n" +
                "策略: <code>%s</code>\n" +
                "方向: <b>%s</b>\n" +
                "交易对: <code>%s</code>\n" +
                "交易所: <code>%s</code>\n" +
                "周期: <code>%s</code>\n" +
                "触发价格: <code>%s</code>\n" +
                "信号强度: <code>%d</code>\n" +
                "时间: <code>%s UTC</code>\n" +
                "描述: %s",
                emoji,
                escapeHtml(signal.getStrategyName() != null ? signal.getStrategyName() : "unknown"),
                signal.getSignalType(),
                escapeHtml(signal.getSymbol()),
                escapeHtml(signal.getExchange()),
                signal.getInterval() != null ? signal.getInterval().getCode() : "N/A",
                signal.getPrice() != null ? signal.getPrice().stripTrailingZeros().toPlainString() : "N/A",
                signal.getSignalStrength() != null ? signal.getSignalStrength() : 0,
                signalTime,
                escapeHtml("")
        );

        // 一次发送的 token 和 chat id 取自同一份快照
        TradingOverrides settings = tradingConfig.current();
        String chatId = resolveUserChatId(signal.getCreateBy(), settings);
        log.info("[Signal Telegram] Sending signal notification: type={}, symbol={}, chatId={}",
                signal.getSignalType(), signal.getSymbol(), chatId);
        sendMessage(message, chatId, settings);
    }

    /**
     * 解析通知目标 chat_id：
     * 1. 如果信号有归属用户且该用户配置了 Telegram 通知 → 使用用户自定义 chat_id
     * 2. 否则回退到全局 application.yaml 中配置的 chat_id
     */
    private String resolveUserChatId(Long createBy, TradingOverrides settings) {
        if (createBy != null && notifyConfigService != null) {
            NotifyConfigVO userConfig = notifyConfigService.getByUserId(createBy, "TELEGRAM");
            if (userConfig != null && userConfig.getEnabled() != null && userConfig.getEnabled() == 1
                    && StringUtils.hasText(userConfig.getChatId())) {
                return userConfig.getChatId();
            }
        }
        return settings.chatId(properties.getTelegram().getChatId());
    }

    /**
     * 公开发送 HTML 文本到指定用户的 Telegram。
     * <p>
     * AI 分析等模块在主信号已通知之后，可以追加发送 AI 摘要——complementary，
     * 不影响 SignalNotifier 接口的契约。
     * </p>
     *
     * @param createBy 信号归属用户 ID（可空，空时使用全局 chatId）
     * @param htmlText 已转义的 HTML 文本（调用方负责 escapeHtml）
     */
    public void sendCustomMessage(Long createBy, String htmlText) {
        TradingOverrides settings = tradingConfig.current();
        sendMessage(htmlText, resolveUserChatId(createBy, settings), settings);
    }

    private void sendMessage(String text, String chatId, TradingOverrides settings) {
        StrategyProperties.Telegram config = properties.getTelegram();
        String botToken = settings.botToken(config.getBotToken());
        if (!StringUtils.hasText(botToken) || !StringUtils.hasText(chatId)) {
            log.warn("[Signal Telegram] Bot token or chat ID not configured, skipping notification");
            return;
        }

        String jsonBody = String.format(
                "{\"chat_id\":\"%s\",\"text\":\"%s\",\"parse_mode\":\"HTML\"}",
                chatId,
                escapeJson(text)
        );

        try {
            Request request = new Request.Builder()
                    .url(config.getApiUrl() + "/bot" + botToken + "/sendMessage")
                    .post(RequestBody.create(jsonBody, JSON_MEDIA))
                    .build();
            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    String body = response.body() != null ? response.body().string() : "";
                    log.warn("[Signal Telegram] sendMessage failed, status={}, body={}", response.code(),
                            Secrets.redact(body, botToken));
                } else {
                    log.info("[Signal Telegram] Message sent successfully to chatId={}", chatId);
                }
            }
        } catch (Exception e) {
            log.warn("[Signal Telegram] Failed to send message: {}", Secrets.redact(e.getMessage(), botToken));
        }
    }

    /** 转义 HTML 特殊字符，防止 Telegram HTML 解析异常 */
    private String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    /** 转义 JSON 字符串中的特殊字符 */
    private String escapeJson(String text) {
        return text.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "");
    }
}
