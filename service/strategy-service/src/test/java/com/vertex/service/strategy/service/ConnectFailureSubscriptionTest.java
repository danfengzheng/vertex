package com.vertex.service.strategy.service;

import com.alibaba.fastjson2.JSON;
import com.vertex.framework.socket.exchange.ExchangeConfig;
import com.vertex.framework.socket.exchange.ExchangeType;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.service.quote.aggregator.InMemoryKLineAggregator;
import com.vertex.service.quote.converter.BinanceKLineConverter;
import com.vertex.service.quote.handler.KLineFlushOnNextHandler;
import com.vertex.service.quote.notify.CompositeNotifier;
import com.vertex.service.quote.notify.KLineNotifyGate;
import com.vertex.service.quote.source.ws.BinanceWsDataSource;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.config.StrategyStartupRecovery;
import com.vertex.service.strategy.config.TargetLiveProperties;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.service.impl.StrategyServiceImpl;
import com.vertex.service.strategy.target.TargetStrategyProcessor;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 数据源首次连接失败时订阅仍要登记，后台连上后一次批量订阅 */
class ConnectFailureSubscriptionTest {

    private final KLineNotifyGate gate = new KLineNotifyGate();
    private final List<String> sent = new CopyOnWriteArrayList<>();
    private Source source = new Source(null);
    private final StrategyMapper mapper = mock(StrategyMapper.class);
    private final Strategy strategy = strategy();

    /** 连接总是失败；connectedByRetry() 模拟后台重连成功 */
    private class Source extends BinanceWsDataSource {
        Source(InMemoryKLineAggregator aggregator) {
            super(ExchangeConfig.builder().exchangeType(ExchangeType.BINANCE).build(),
                    new BinanceKLineConverter(), mock(KLineStore.class), mock(CompositeNotifier.class),
                    mock(KLineFlushOnNextHandler.class), aggregator, List.of(), gate);
        }

        @Override
        public void connect() throws Exception {
            throw new IOException("connection refused");
        }

        @Override
        protected void sendMessage(String message) {
            sent.add(message);
        }

        void connectedByRetry() {
            onConnectionReady();
        }
    }

    private static Strategy strategy() {
        Strategy s = new Strategy();
        s.setId(1L);
        s.setName("fast");
        s.setExchange("binance");
        s.setSymbol("ETHUSDT");
        s.setInterval(KLineInterval.M5);
        s.setStrategyType(StrategyType.SIGNAL);
        s.setExecutionMode(ExecutionMode.PAPER);
        s.setIndicatorConfigs("[{\"indicatorType\":\"RSI\",\"interval\":\"H1\",\"params\":{}}]");
        return s;
    }

    @Test
    void startupRecoveryRegistersSubscriptionsWhenConnectFails() throws Exception {
        when(mapper.selectList(any())).thenReturn(List.of(strategy));
        StrategyStartupRecovery recovery = new StrategyStartupRecovery(mapper, List.of(source),
                mock(StrategyDataWarmupService.class), mock(TargetStrategyProcessor.class));
        recovery.setWarmupExecutor(Runnable::run);

        recovery.recoverSubscriptions();

        assertRegisteredThenSubscribedOnce("ethusdt@kline_5m", "ethusdt@kline_1h");
    }

    @Test
    void enableRegistersSubscriptionsWhenConnectFails() throws Exception {
        when(mapper.selectById(1L)).thenReturn(strategy);
        StrategyServiceImpl service = new StrategyServiceImpl(mapper, List.of(source),
                mock(StrategyDataWarmupService.class), null, null, new TargetLiveProperties(), null, null, null);

        service.enable(1L);

        assertRegisteredThenSubscribedOnce("ethusdt@kline_5m", "ethusdt@kline_1h");
    }

    /** trade 模式：日 K 以下的周期合并为一条逐笔成交流 */
    @Test
    void tradeModeAlsoRegistersWhenConnectFails() throws Exception {
        source = new Source(mock(InMemoryKLineAggregator.class));
        when(mapper.selectById(1L)).thenReturn(strategy);
        StrategyServiceImpl service = new StrategyServiceImpl(mapper, List.of(source),
                mock(StrategyDataWarmupService.class), null, null, new TargetLiveProperties(), null, null, null);

        service.enable(1L);

        assertRegisteredThenSubscribedOnce("ethusdt@trade");
    }

    private void assertRegisteredThenSubscribedOnce(String... streams) throws InterruptedException {
        assertEquals(Set.of("M5", "H1"), Set.copyOf(source.getSubscriptions().stream()
                .map(sub -> sub.get("interval")).toList()));
        assertTrue(sent.isEmpty(), "未连接时不发送: " + sent);

        source.connectedByRetry();
        Thread.sleep(300); // 超过批量订阅的防抖时间

        assertEquals(1, sent.size(), sent.toString());
        assertEquals(Set.of(streams),
                Set.copyOf(new ArrayList<>(JSON.parseObject(sent.get(0)).getList("params", String.class))));
        // 首次连接也会门控，必须释放
        for (int i = 0; i < 200 && gated(); i++) {
            Thread.sleep(10);
        }
        assertFalse(gated());
        source.stop();
    }

    private boolean gated() {
        return gate.isGated("binance", "ETHUSDT", KLineInterval.M5)
                || gate.isGated("binance", "ETHUSDT", KLineInterval.H1);
    }
}
