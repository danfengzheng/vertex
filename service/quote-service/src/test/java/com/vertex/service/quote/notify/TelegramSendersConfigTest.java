package com.vertex.service.quote.notify;

import com.vertex.api.config.ITradingConfig;
import com.vertex.api.config.TradingOverrides;
import com.vertex.service.quote.watchdog.TelegramAlerter;
import com.vertex.service.quote.watchdog.WsWatchdogProperties;
import okhttp3.*;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 行情告警两个发送方：设置表 > yaml；watchdog 单独配置最优先；日志不带 token */
@ExtendWith(OutputCaptureExtension.class)
class TelegramSendersConfigTest {

    private final List<String> sent = new ArrayList<>();
    private volatile TradingOverrides overrides = TradingOverrides.NONE;
    private volatile boolean fail;

    private final OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
        Buffer body = new Buffer();
        chain.request().body().writeTo(body);
        sent.add(chain.request().url() + " " + body.readUtf8());
        if (fail) throw new IOException("failed to connect " + chain.request().url());
        return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(ResponseBody.create("{}", null)).build();
    }).build();

    private static TradingOverrides telegram(String token, String chat) {
        return new TradingOverrides(null, null, null, null, null, null, null, token, chat, false, 0);
    }

    private String last() {
        return sent.get(sent.size() - 1);
    }

    private TelegramAlerter alerter(WsWatchdogProperties props) {
        TelegramAlerter alerter = new TelegramAlerter(props);
        ReflectionTestUtils.setField(alerter, "tradingConfig", (ITradingConfig) () -> overrides);
        ReflectionTestUtils.setField(alerter, "strategyBotToken", "yaml-token");
        ReflectionTestUtils.setField(alerter, "strategyChatId", "111");
        ReflectionTestUtils.setField(alerter, "strategyApiUrl", "https://telegram.invalid");
        ReflectionTestUtils.setField(alerter, "http", client);
        props.setTelegramApiUrl("");
        return alerter;
    }

    @Test
    void alerterUsesSavedValuesUnlessWatchdogOverrides() {
        WsWatchdogProperties props = new WsWatchdogProperties();
        TelegramAlerter alerter = alerter(props);
        alerter.alert("a");
        assertTrue(last().contains("/botyaml-token/") && last().contains("\"111\""), last());
        overrides = telegram("saved-token", "222");
        alerter.alert("a");
        assertTrue(last().contains("/botsaved-token/") && last().contains("\"222\""), last());
        props.setTelegramBotToken("watchdog-token");
        props.setTelegramChatId("333");
        alerter.alert("a");
        assertTrue(last().contains("/botwatchdog-token/") && last().contains("\"333\""), last());
    }

    @Test
    void alerterBecomesEnabledBySavedValues() {
        TelegramAlerter alerter = alerter(new WsWatchdogProperties());
        ReflectionTestUtils.setField(alerter, "strategyBotToken", "");
        assertFalse(alerter.isEnabled());
        overrides = telegram("saved-token", null);
        assertTrue(alerter.isEnabled());
    }

    private WebSocketAlertNotifier webSocket() {
        WebSocketAlertNotifier notifier = new WebSocketAlertNotifier(client);
        ReflectionTestUtils.setField(notifier, "tradingConfig", (ITradingConfig) () -> overrides);
        ReflectionTestUtils.setField(notifier, "botToken", "yaml-token");
        ReflectionTestUtils.setField(notifier, "chatId", "111");
        ReflectionTestUtils.setField(notifier, "apiUrl", "https://telegram.invalid");
        return notifier;
    }

    @Test
    void webSocketNotifierUsesSavedValues() {
        WebSocketAlertNotifier notifier = webSocket();
        notifier.notifyDisconnected("binance", "wss://x", "gone");
        assertTrue(last().contains("/botyaml-token/") && last().contains("\"111\""), last());
        overrides = telegram("saved-token", "222");
        notifier.notifyDisconnected("binance", "wss://x", "gone");
        assertTrue(last().contains("/botsaved-token/") && last().contains("\"222\""), last());
    }

    @Test
    void failureLogsDoNotContainTheToken(CapturedOutput output) {
        overrides = telegram("123:SECRETTOKEN", "222");
        fail = true;
        alerter(new WsWatchdogProperties()).alert("a");
        webSocket().notifyDisconnected("binance", "wss://x", "gone");
        assertTrue(output.getAll().contains("send exception"));
        assertFalse(output.getAll().contains("SECRETTOKEN"), output.getAll());
    }
}
