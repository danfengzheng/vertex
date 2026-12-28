package com.vertex.service.quote.service;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.service.impl.KLineServiceImpl;
import com.vertex.service.quote.support.FakeExchange;
import com.vertex.service.quote.support.StoreFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static com.vertex.service.quote.support.FakeExchange.EXCHANGE;
import static com.vertex.service.quote.support.FakeExchange.SYMBOL;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class QueryRepairingTest {

    private static final KLineInterval M5 = KLineInterval.M5;
    private static final long STEP = M5.getMillis();

    @TempDir Path dir;
    private StoreFixture db;
    private final FakeExchange exchange = new FakeExchange(0);
    private QuoteBackfillService service;
    private long last;

    @BeforeEach
    void setUp() throws Exception {
        db = new StoreFixture(dir);
        service = new QuoteBackfillService(List.of(exchange), mock(KLineServiceImpl.class), db.store);
        last = StoreFixture.lastClosedOpen(M5);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private QuoteBackfillService.Repaired repair(long from, long to) {
        return service.queryRepairing(EXCHANGE, SYMBOL, M5, from, to);
    }

    private KLine stored(long openTime) {
        return db.store.query(EXCHANGE, SYMBOL, M5, openTime, openTime, 1, true).get(0);
    }

    @Test
    void completeDataSendsNoRequestEvenWithAFormingBar() {
        db.seed(M5, last - 20 * STEP, last);
        db.store.save(FakeExchange.bar(M5, last + STEP, false, "2"));

        QuoteBackfillService.Repaired r = repair(last - 20 * STEP, last + 5 * STEP);

        assertEquals(22, r.bars().size());
        assertFalse(r.changed());
        assertTrue(exchange.requests.isEmpty());
    }

    @Test
    void formingBarIsNeitherRequestedNorOverwritten() {
        db.seed(M5, last - 20 * STEP, last);
        db.store.save(FakeExchange.bar(M5, last - 3 * STEP, false, "1"));
        db.store.save(FakeExchange.bar(M5, last + STEP, false, "2"));

        QuoteBackfillService.Repaired r = repair(last - 20 * STEP, last + 5 * STEP);

        assertTrue(r.changed());
        assertEquals(Boolean.TRUE, stored(last - 3 * STEP).getClosed());
        assertEquals("100", stored(last - 3 * STEP).getClose().toPlainString());
        assertEquals("2", stored(last + STEP).getClose().toPlainString());
        assertEquals("50", stored(last - 4 * STEP).getClose().toPlainString());
        assertEquals(1, exchange.requests.size());
    }

    @Test
    void wholeRangeMissingIsFetchedInBatchesOf1000() {
        QuoteBackfillService.Repaired r = repair(last - 2499 * STEP, last);

        assertEquals(2500, r.bars().size());
        assertEquals(3, exchange.requests.size());
    }

    /** 起点早于上市时间很久，也只发一次请求 */
    @Test
    void rangeBeforeListingDoesNotFanOutIntoManyRequests() {
        FakeExchange listed = new FakeExchange(last - 100 * STEP);
        QuoteBackfillService s = new QuoteBackfillService(List.of(listed), mock(KLineServiceImpl.class), db.store);

        s.queryRepairing(EXCHANGE, SYMBOL, M5, last - 50_000 * STEP, last);
        s.queryRepairing(EXCHANGE, SYMBOL, M5, last - 50_000 * STEP, last);

        assertEquals(2, listed.requests.size());
        assertEquals(101, db.all(M5).size());
    }

    @Test
    void failureIsReportedAndDoesNotMarkTheIntervalAsCatchingUp() {
        db.seed(M5, last - 20 * STEP, last);
        db.store.save(FakeExchange.bar(M5, last - 3 * STEP, false, "1"));
        exchange.failures = 1;

        QuoteBackfillService.Repaired r = repair(last - 20 * STEP, last);

        assertTrue(r.fetchFailed());
        assertFalse(r.changed());
        assertFalse(service.isCatchingUp(EXCHANGE, SYMBOL, M5));
    }

    /** “历史补全”按时间范围执行时同样能覆盖过期的未收盘根 */
    @Test
    void manualRangeBackfillRewritesStaleBars() {
        db.seed(M5, last - 20 * STEP, last);
        db.store.save(FakeExchange.bar(M5, last - 3 * STEP, false, "1"));
        KLineServiceImpl klines = mock(KLineServiceImpl.class);
        org.mockito.Mockito.when(klines.saveBatchFillingGapsOnly(org.mockito.ArgumentMatchers.anyList()))
                .thenAnswer(i -> db.store.saveBatchFillingGapsOnly(i.getArgument(0)).size());

        new QuoteBackfillService(List.of(exchange), klines, db.store)
                .fillGapsInRange(EXCHANGE, SYMBOL, M5, last - 10 * STEP, last);

        assertEquals(Boolean.TRUE, stored(last - 3 * STEP).getClosed());
        assertEquals("100", stored(last - 3 * STEP).getClose().toPlainString());
    }
}
