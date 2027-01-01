package com.vertex.service.strategy.config;

import com.vertex.api.config.ITradingConfig;
import com.vertex.api.config.TradingOverrides;
import com.vertex.model.entity.strategy.Signal;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.service.strategy.controller.StrategyController;
import com.vertex.service.strategy.engine.StrategyEngineService;
import com.vertex.service.strategy.notify.SignalTelegramNotifier;
import com.vertex.service.strategy.service.impl.StrategyServiceImpl;
import okhttp3.*;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 策略模块的读取点：节流间隔、开关状态接口、信号通知 */
class TradingConfigReadersTest {

    private volatile TradingOverrides overrides = TradingOverrides.NONE;
    private final ITradingConfig config = () -> overrides;

    private static TradingOverrides of(Boolean tp, Boolean target, Long interval, String token, String chat) {
        return new TradingOverrides(tp, target, null, null, null, null, interval, token, chat, false, 0);
    }

    @Test
    void throttleIntervalFollowsTheSavedValue() {
        StrategyEngineService engine = mock(StrategyEngineService.class);
        ConcurrentHashMap<Long, Long> last = new ConcurrentHashMap<>();
        StrategyProperties properties = new StrategyProperties();
        ReflectionTestUtils.setField(engine, "tradingConfig", config);
        ReflectionTestUtils.setField(engine, "lastEvalTimeMap", last);
        ReflectionTestUtils.setField(engine, "properties", properties);
        // 上次评估在 10 秒前：yaml 默认 5 秒放行，保存值 30 秒拦住
        last.put(1L, System.currentTimeMillis() - 10_000);
        overrides = of(null, null, 30_000L, null, null);
        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(engine, "isThrottled", 1L));
        overrides = TradingOverrides.NONE;
        assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(engine, "isThrottled", 1L));
    }

    @Test
    void statusEndpointsFollowTheSavedSwitches() {
        TargetLiveProperties live = new TargetLiveProperties();
        StrategyController controller = new StrategyController(mock(StrategyServiceImpl.class), live);
        ReflectionTestUtils.setField(controller, "tradingConfig", config);
        assertFalse(controller.targetLiveStatus().getData().get("enabled"));
        assertFalse(controller.tpMakerStatus().getData().get("liveEnabled"));
        overrides = of(true, true, null, null, null);
        assertTrue(controller.targetLiveStatus().getData().get("enabled"));
        assertTrue(controller.tpMakerStatus().getData().get("liveEnabled"));
        overrides = TradingOverrides.UNKNOWN;
        live.setTargetLiveEnabled(true);
        assertFalse(controller.targetLiveStatus().getData().get("enabled"));
    }

    @Test
    void signalNotifierUsesSavedTokenAndChat() {
        List<String> sent = new ArrayList<>();
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            Buffer body = new Buffer();
            chain.request().body().writeTo(body);
            sent.add(chain.request().url() + " " + body.readUtf8());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(ResponseBody.create("{}", null)).build();
        }).build();
        StrategyProperties properties = new StrategyProperties();
        properties.getTelegram().setBotToken("yaml-token");
        properties.getTelegram().setChatId("111");
        SignalTelegramNotifier notifier = new SignalTelegramNotifier(properties, client);
        ReflectionTestUtils.setField(notifier, "tradingConfig", config);
        Signal signal = new Signal();
        signal.setSignalType(SignalType.BUY);
        signal.setSymbol("ETHUSDT");
        signal.setExchange("binance");
        notifier.notifySignal(signal);
        overrides = of(null, null, null, "saved-token", "222");
        notifier.notifySignal(signal);
        assertTrue(sent.get(0).contains("/botyaml-token/") && sent.get(0).contains("\"111\""), sent.get(0));
        assertTrue(sent.get(1).contains("/botsaved-token/") && sent.get(1).contains("\"222\""), sent.get(1));
    }
}
