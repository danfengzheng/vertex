package com.vertex.service.quote.source.ws;

import com.vertex.framework.socket.exchange.ExchangeConfig;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.converter.BinanceKLineConverter;
import com.vertex.service.quote.handler.KLineFlushOnNextHandler;
import com.vertex.service.quote.notify.CompositeNotifier;
import com.vertex.service.quote.notify.KLineNotifyGate;
import com.vertex.service.quote.service.QuoteBackfillService;
import com.vertex.service.quote.service.impl.KLineServiceImpl;
import com.vertex.service.quote.support.FakeExchange;
import com.vertex.service.quote.support.StoreFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;

import static com.vertex.service.quote.support.FakeExchange.EXCHANGE;
import static com.vertex.service.quote.support.FakeExchange.SYMBOL;
import static com.vertex.service.quote.support.StoreFixture.lastClosedOpen;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BinanceReconnectCatchUpTest {

    private static final KLineInterval H4 = KLineInterval.H4;
    private static final long STEP = H4.getMillis();

    @TempDir Path dir;
    private volatile Runnable pushOnResubscribe = () -> { };

    private static void awaitGate(KLineNotifyGate gate) throws InterruptedException {
        for (int i = 0; i < 500 && gate.isGated(EXCHANGE, SYMBOL, H4); i++) {
            Thread.sleep(10);
        }
    }

    /** 断线期间缺的 K 线要补上，即使重订阅后的推送已经先写进了库；旧 K 线不通知策略 */
    @Test
    void reconnectFillsTheOutageEvenIfAPushArrivesFirst() throws Exception {
        try (StoreFixture db = new StoreFixture(dir)) {
            long last = lastClosedOpen(H4);
            FakeExchange exchange = new FakeExchange(0);
            CompositeNotifier notifier = mock(CompositeNotifier.class);
            QuoteBackfillService backfill = new QuoteBackfillService(
                    List.of(exchange), mock(KLineServiceImpl.class), db.store);
            KLineFlushOnNextHandler handler = new KLineFlushOnNextHandler(
                    db.store, notifier, mock(ApplicationEventPublisher.class), backfill);
            KLineNotifyGate gate = new KLineNotifyGate();
            BinanceWsDataSource ds = new BinanceWsDataSource(
                    ExchangeConfig.builder().exchangeType(
                            com.vertex.framework.socket.exchange.ExchangeType.BINANCE).build(),
                    new BinanceKLineConverter(), db.store, notifier, handler, null, List.of(exchange), gate) {
                @Override
                protected void sendMessage(String message) {
                    // 重订阅一发出，推送就把刚收盘的那根写进库：此后“库里最新一根”看不到缺口
                    pushOnResubscribe.run();
                }
            };
            ds.setBackfillService(backfill);
            ds.subscribe(SYMBOL, H4);
            ds.onConnectionReady();
            awaitGate(gate);
            db.seed(H4, last - 40 * STEP, last - 6 * STEP); // 断线前收到的数据
            ds.onConnectionLost();
            pushOnResubscribe = () -> db.store.save(FakeExchange.bar(H4, last, true, "9"));

            ds.onConnectionReady();
            awaitGate(gate);

            assertEquals(0, db.missing(H4));
            ArgumentCaptor<KLine> notified = ArgumentCaptor.forClass(KLine.class);
            // 断线期间收盘的最后一根照常通知一次；更早补回来的不通知
            verify(notifier).notifyKLine(notified.capture());
            assertEquals(last, notified.getValue().getOpenTime());
            ds.stop();
        }
    }

    @Test
    void reconnectDoesNotFlushTheStalePartialBarAsClosed() throws Exception {
        try (StoreFixture db = new StoreFixture(dir)) {
            long last = lastClosedOpen(H4);
            db.seed(H4, last - 10 * STEP, last - 2 * STEP);
            FakeExchange exchange = new FakeExchange(0);
            QuoteBackfillService backfill = new QuoteBackfillService(
                    List.of(exchange), mock(KLineServiceImpl.class), db.store);
            KLineFlushOnNextHandler handler = new KLineFlushOnNextHandler(
                    db.store, mock(CompositeNotifier.class), mock(ApplicationEventPublisher.class), backfill);
            handler.submit(FakeExchange.bar(H4, last - STEP, false, "1"));
            handler.reset(EXCHANGE, SYMBOL, H4);
            handler.submit(FakeExchange.bar(H4, last, false, "2"));
            for (int i = 0; i < 500 && backfill.isCatchingUp(EXCHANGE, SYMBOL, H4); i++) {
                Thread.sleep(10);
            }

            KLine bar = db.store.query(EXCHANGE, SYMBOL, H4, last - STEP, last - STEP, 1, true).get(0);
            assertEquals(new BigDecimal("100"), bar.getClose());
        }
    }
}
