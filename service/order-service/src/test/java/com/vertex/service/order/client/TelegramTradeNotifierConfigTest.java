package com.vertex.service.order.client;

import com.vertex.api.config.ITradingConfig;
import com.vertex.api.config.TradingOverrides;
import com.vertex.api.notify.INotifyConfigService;
import com.vertex.model.entity.trading.Order;
import com.vertex.model.vo.system.NotifyConfigVO;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.notify.TelegramTradeNotifier;
import com.vertex.service.order.support.Overrides;
import okhttp3.*;
import okio.Buffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 成交通知每次发送时取设置表里的值；用户自己的 chat id 仍优先；日志不带 token */
@ExtendWith(OutputCaptureExtension.class)
class TelegramTradeNotifierConfigTest {

    private final List<String> sent = new ArrayList<>();
    private volatile TradingOverrides overrides = TradingOverrides.NONE;
    private volatile boolean fail;
    private final INotifyConfigService users = mock(INotifyConfigService.class);
    private TelegramTradeNotifier notifier;

    /** 同一 JVM 里的实盘环境会把全局日志级别设成 ERROR，这里要看 WARN */
    private final ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(TelegramTradeNotifier.class);

    @org.junit.jupiter.api.AfterEach
    void restoreLogLevel() {
        logger.setLevel(null);
    }

    @BeforeEach
    void setUp() {
        logger.setLevel(ch.qos.logback.classic.Level.WARN);
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            Buffer body = new Buffer();
            chain.request().body().writeTo(body);
            sent.add(chain.request().url() + " " + body.readUtf8());
            if (fail) throw new IOException("failed to connect " + chain.request().url());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(ResponseBody.create("{}", null)).build();
        }).build();
        TradingProperties properties = new TradingProperties();
        properties.getTelegram().setBotToken("yaml-token");
        properties.getTelegram().setChatId("111");
        notifier = new TelegramTradeNotifier(client, properties);
        ReflectionTestUtils.setField(notifier, "tradingConfig", (ITradingConfig) () -> overrides);
        ReflectionTestUtils.setField(notifier, "notifyConfigService", users);
    }

    private String send(Long user) {
        Order order = new Order();
        order.setCreateBy(user);
        order.setSymbol("ETHUSDT");
        notifier.notifyCloseFailure(order, "X", "boom");
        return sent.get(sent.size() - 1);
    }

    @Test
    void savedValuesReplaceYamlOnTheNextSend() {
        assertTrue(send(null).contains("/botyaml-token/") && send(null).contains("\"chat_id\":\"111\""));
        overrides = Overrides.telegram("saved-token", "222");
        String after = send(null);
        assertTrue(after.contains("/botsaved-token/") && after.contains("\"chat_id\":\"222\""), after);
    }

    @Test
    void usersOwnChatIdStillWins() {
        NotifyConfigVO own = new NotifyConfigVO();
        own.setEnabled(1);
        own.setChatId("999");
        when(users.getByUserId(5L, "TELEGRAM")).thenReturn(own);
        overrides = Overrides.telegram("saved-token", "222");
        assertTrue(send(5L).contains("\"chat_id\":\"999\""));
    }

    @Test
    void failureLogDoesNotContainTheToken(CapturedOutput output) {
        overrides = Overrides.telegram("123:SECRETTOKEN", "222");
        fail = true;
        send(null);
        assertTrue(output.getAll().contains("Failed to send message"));
        assertFalse(output.getAll().contains("SECRETTOKEN"), output.getAll());
    }
}
