package com.vertex.service.quote.task;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.config.QuoteProperties;
import com.vertex.service.quote.service.QuoteBackfillService;
import com.vertex.service.quote.service.impl.KLineServiceImpl;
import com.vertex.service.quote.source.QuoteDataSource;
import com.vertex.service.quote.support.FakeExchange;
import com.vertex.service.quote.support.StoreFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static com.vertex.service.quote.support.FakeExchange.EXCHANGE;
import static com.vertex.service.quote.support.FakeExchange.SYMBOL;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class KLineGapCheckTaskTest {

    private static final KLineInterval H4 = KLineInterval.H4;
    private static final long STEP = H4.getMillis();

    @TempDir Path dir;

    @Test
    void closedBarsStillMarkedUnclosedAreRefetchedButTheFormingBarIsLeftAlone() throws Exception {
        try (StoreFixture db = new StoreFixture(dir)) {
            long last = StoreFixture.lastClosedOpen(H4);
            long forming = last + STEP;
            db.seed(H4, last - 60 * STEP, last);
            db.store.save(FakeExchange.bar(H4, last - 20 * STEP, false, "1"));
            db.store.save(FakeExchange.bar(H4, forming, false, "2"));
            FakeExchange exchange = new FakeExchange(0);
            KLineServiceImpl klines = mock(KLineServiceImpl.class);
            when(klines.saveBatchFillingGapsOnly(anyList())).thenAnswer(i ->
                    db.store.saveBatchFillingGapsOnly(i.getArgument(0)).size());
            QuoteDataSource source = mock(QuoteDataSource.class);
            when(source.exchangeCode()).thenReturn(EXCHANGE);
            when(source.getSubscriptions()).thenReturn(List.of(Map.of("symbol", SYMBOL, "interval", "H4")));
            QuoteProperties properties = new QuoteProperties();
            properties.getKlineCheck().setLookbackDays(7);
            properties.getKlineCheck().setAutoBackfill(true);

            new KLineGapCheckTask(properties, List.of(source), db.store,
                    new QuoteBackfillService(List.of(exchange), klines, db.store)).checkRecentKlineGaps();

            KLine fixed = db.store.query(EXCHANGE, SYMBOL, H4, last - 20 * STEP, last - 20 * STEP, 1, true).get(0);
            assertEquals(Boolean.TRUE, fixed.getClosed());
            assertEquals("100", fixed.getClose().toPlainString());
            assertEquals("2", db.store.getLatest(EXCHANGE, SYMBOL, H4).getClose().toPlainString());
            assertEquals(1, exchange.requests.size());
        }
    }
}
