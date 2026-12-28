package com.vertex.service.quote.service;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.event.KLineEvent;
import com.vertex.service.quote.event.PriceTickEvent;
import com.vertex.service.quote.handler.KLineFlushOnNextHandler;
import com.vertex.service.quote.notify.CompositeNotifier;
import com.vertex.service.quote.service.impl.KLineServiceImpl;
import com.vertex.service.quote.support.FakeExchange;
import com.vertex.service.quote.support.StoreFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;

import static com.vertex.service.quote.support.FakeExchange.EXCHANGE;
import static com.vertex.service.quote.support.FakeExchange.SYMBOL;
import static com.vertex.service.quote.support.StoreFixture.lastClosedOpen;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class CatchUpTest {

    private static final KLineInterval M5 = KLineInterval.M5;
    private static final long STEP = M5.getMillis();

    @TempDir Path dir;
    private StoreFixture db;
    private FakeExchange exchange;
    private CompositeNotifier notifier;
    private QuoteBackfillService service;

    @BeforeEach
    void setUp() throws Exception {
        db = new StoreFixture(dir);
        exchange = new FakeExchange(0);
        notifier = mock(CompositeNotifier.class);
        KLineServiceImpl klineService = mock(KLineServiceImpl.class);
        service = new QuoteBackfillService(List.of(exchange), klineService, db.store);
        service.configureForTest(System::currentTimeMillis, 0);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private KLineFlushOnNextHandler handler(ApplicationEventPublisher publisher) {
        return new KLineFlushOnNextHandler(db.store, notifier, publisher, service);
    }

    private void awaitIdle() throws InterruptedException {
        for (int i = 0; i < 500 && service.isCatchingUp(EXCHANGE, SYMBOL, M5); i++) {
            Thread.sleep(10);
        }
        assertFalse(service.isCatchingUp(EXCHANGE, SYMBOL, M5));
    }

    private int catchUpFrom(long from) {
        return service.catchUp(EXCHANGE, SYMBOL, M5, from);
    }

    @Test
    void fillsOneMissingTailBarAndNeverWritesTheFormingBar() {
        long last = lastClosedOpen(M5);
        db.seed(M5, last - 100 * STEP, last - STEP);

        assertEquals(1, catchUpFrom(last - 100 * STEP));
        assertEquals(0, db.missing(M5));
        List<KLine> bars = db.all(M5);
        assertEquals(last, bars.get(bars.size() - 1).getOpenTime(), "正在形成的那根不写入");
        assertEquals(1, exchange.requests.size());
    }

    @Test
    void fillsFourMonthsInChunksOfAtMostOneThousandAndSkipsCompleteChunks() {
        long last = lastClosedOpen(M5);
        long old = last - 120L * 288 * STEP;
        db.seed(M5, old, old + 2500 * STEP);

        int written = catchUpFrom(old);

        assertEquals(120 * 288 - 2500, written);
        assertEquals(0, db.missing(M5));
        assertTrue(exchange.requests.stream().allMatch(r -> r[2] == 1000 && r[1] - r[0] < 1000 * STEP));
        assertEquals((120 * 288 + 1) / 1000 + 1 - 2, exchange.requests.size(), "前两个分块是完整的，不请求");
        int before = exchange.requests.size();
        assertEquals(0, catchUpFrom(old));
        assertEquals(before, exchange.requests.size(), "已经完整时不再请求");
    }

    @Test
    void restFailureKeepsPendingMarkAndRetryCompletes() {
        long last = lastClosedOpen(M5);
        long old = last - 3000 * STEP;
        db.seed(M5, old, old + 10 * STEP);
        exchange.failures = 1;

        assertEquals(0, catchUpFrom(old));
        assertTrue(service.isCatchingUp(EXCHANGE, SYMBOL, M5));

        service.retryFailed();
        assertDoesNotThrow(this::awaitIdle);
        assertEquals(0, db.missing(M5));
    }

    @Test
    void failureOfOneIntervalDoesNotAffectAnother() {
        long last = lastClosedOpen(M5);
        db.seed(M5, last - 10 * STEP, last - 5 * STEP);
        db.seed(KLineInterval.H1, lastClosedOpen(KLineInterval.H1) - 36_000_000L,
                lastClosedOpen(KLineInterval.H1) - 7_200_000L);
        exchange.failures = 1;

        catchUpFrom(last - 10 * STEP);
        assertEquals(2, service.catchUp(EXCHANGE, SYMBOL, KLineInterval.H1,
                lastClosedOpen(KLineInterval.H1) - 36_000_000L));
        assertFalse(service.isCatchingUp(EXCHANGE, SYMBOL, KLineInterval.H1));
    }

    @Test
    void rateLimitPausesRetries() {
        long last = lastClosedOpen(M5);
        db.seed(M5, last - 10 * STEP, last - 5 * STEP);
        exchange.failures = 1;
        exchange.retryAfterMs = 60_000;
        catchUpFrom(last - 10 * STEP);

        service.retryFailed();
        assertEquals(1, exchange.requests.size(), "限频期内不再请求");
    }

    @Test
    void pushDuringCatchUpLeavesNoHoleAndIsNotOverwritten() {
        long last = lastClosedOpen(M5);
        long forming = last + STEP;
        db.seed(M5, last - 2000 * STEP, last - 1500 * STEP);
        KLineFlushOnNextHandler handler = handler(mock(ApplicationEventPublisher.class));
        // 补数进行中：推送来了正在形成的那根，另有一根更新值的已收盘推送
        exchange.duringRequest = () -> {
            exchange.duringRequest = () -> { };
            db.store.save(FakeExchange.bar(M5, last, true, "777"));
            db.store.save(FakeExchange.bar(M5, forming, false, "888"));
        };

        catchUpFrom(last - 2000 * STEP);

        assertEquals(0, db.missing(M5));
        List<KLine> tail = db.all(M5);
        KLine newest = tail.get(tail.size() - 1);
        assertEquals(forming, newest.getOpenTime());
        assertFalse(newest.getClosed(), "未收盘的不能标成已收盘");
        assertEquals(new BigDecimal("777"), tail.get(tail.size() - 2).getClose(), "REST 不覆盖已收盘的推送");
    }

    @Test
    void firstPushAfterSubscribingFillsTheBarsClosedInBetween() throws Exception {
        long last = lastClosedOpen(M5);
        // 预热停在倒数第 4 根，订阅此后才生效
        db.seed(M5, last - 50 * STEP, last - 3 * STEP);
        KLineFlushOnNextHandler handler = handler(mock(ApplicationEventPublisher.class));

        handler.submit(FakeExchange.bar(M5, last + STEP, false, "1"));
        awaitIdle();

        assertEquals(0, db.missing(M5));
    }

    @Test
    void skippedPushesDoNotTurnAHalfBarIntoAClosedBar() throws Exception {
        long last = lastClosedOpen(M5);
        db.seed(M5, last - 50 * STEP, last - 4 * STEP);
        KLineFlushOnNextHandler handler = handler(mock(ApplicationEventPublisher.class));
        handler.submit(FakeExchange.bar(M5, last - 3 * STEP, false, "1"));
        awaitIdle();
        db.store.save(FakeExchange.bar(M5, last - 3 * STEP, false, "1"));

        handler.submit(FakeExchange.bar(M5, last + STEP, false, "2"));
        awaitIdle();

        assertEquals(0, db.missing(M5));
        KLine half = db.store.query(EXCHANGE, SYMBOL, M5, last - 3 * STEP, last - 3 * STEP, 1, true).get(0);
        assertEquals(new BigDecimal("100"), half.getClose(), "半成品被 REST 的最终值替换");
    }

    @Test
    void latePushOfAnOlderBarDoesNotCloseTheFormingBar() {
        long last = lastClosedOpen(M5);
        KLineFlushOnNextHandler handler = handler(mock(ApplicationEventPublisher.class));
        handler.submit(FakeExchange.bar(M5, last + STEP, false, "2"));
        handler.submit(FakeExchange.bar(M5, last, false, "1"));

        List<KLine> bars = db.all(M5);
        assertEquals(1, bars.size());
        assertFalse(bars.get(0).getClosed());
    }

    @Test
    void historicalBackfillPublishesNoKLineEvent() {
        long last = lastClosedOpen(M5);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        db.seed(M5, last - 10 * STEP, last - 5 * STEP);
        KLineServiceImpl klineService = new KLineServiceImpl(db.store, notifier, java.util.Optional.empty());
        QuoteBackfillService real = new QuoteBackfillService(List.of(exchange), klineService, db.store);

        assertTrue(real.fillRange(EXCHANGE, SYMBOL, M5, last - 4 * STEP, last) > 0);
        real.catchUp(EXCHANGE, SYMBOL, M5, last - 30 * STEP);

        verifyNoInteractions(notifier);
        verify(publisher, never()).publishEvent(any(KLineEvent.class));
        verify(publisher, never()).publishEvent(any(PriceTickEvent.class));
    }
}
