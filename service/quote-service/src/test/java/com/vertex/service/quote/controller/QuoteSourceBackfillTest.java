package com.vertex.service.quote.controller;

import com.vertex.api.quote.IKLineService;
import com.vertex.common.core.GlobalError;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.quote.BackfillRequestDTO;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.service.QuoteBackfillService;
import com.vertex.service.quote.source.rest.KLineFetchException;
import com.vertex.service.quote.source.rest.KLineRestClient;
import com.vertex.service.quote.support.FakeExchange;
import com.vertex.service.quote.support.StoreFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.vertex.service.quote.support.StoreFixture.lastClosedOpen;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class QuoteSourceBackfillTest {

    @TempDir
    Path dir;

    private StoreFixture db;
    private QuoteSourceController controller;
    /** 实际请求过的周期，按顺序 */
    private final List<KLineInterval> fetched = Collections.synchronizedList(new ArrayList<>());
    private volatile Set<KLineInterval> failing = Set.of();

    @BeforeEach
    void setUp() throws Exception {
        db = new StoreFixture(dir);
        FakeExchange fake = new FakeExchange(0);
        KLineRestClient client = new KLineRestClient() {
            @Override
            public String exchangeCode() {
                return FakeExchange.EXCHANGE;
            }

            // 与真实客户端一致：宽松方法吞掉失败，严格方法抛出
            @Override
            public List<KLine> fetchKLines(String s, KLineInterval i, Long from, Long to, int limit) {
                try {
                    return fetchKLinesOrThrow(s, i, from, to, limit);
                } catch (KLineFetchException e) {
                    return List.of();
                }
            }

            @Override
            public List<KLine> fetchKLinesOrThrow(String s, KLineInterval i, Long from, Long to, int limit) {
                fetched.add(i);
                if (failing.contains(i)) {
                    throw new KLineFetchException("HTTP 500", 0);
                }
                return fake.fetchKLines(s, i, from, to, limit);
            }
        };
        IKLineService klineService = mock(IKLineService.class);
        when(klineService.saveBatchFillingGapsOnly(anyList()))
                .thenAnswer(a -> db.store.saveBatchFillingGapsOnly(a.getArgument(0)).size());
        controller = new QuoteSourceController(List.of(), List.of(client), klineService,
                new QuoteBackfillService(List.of(client), klineService, db.store));
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private static BackfillRequestDTO request(List<String> intervals, String interval) {
        BackfillRequestDTO dto = new BackfillRequestDTO();
        dto.setExchange(FakeExchange.EXCHANGE);
        dto.setSymbol(FakeExchange.SYMBOL);
        dto.setIntervals(intervals);
        dto.setInterval(interval);
        dto.setLimit(10);
        return dto;
    }

    private Map<String, Object> progress(String taskId) {
        return controller.backfillProgress(taskId).getData();
    }

    private Map<String, Object> await(String taskId) throws InterruptedException {
        for (int i = 0; i < 500; i++) {
            Map<String, Object> p = progress(taskId);
            if (!"running".equals(p.get("status"))) {
                return p;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("任务未结束");
    }

    private Map<String, Object> run(BackfillRequestDTO dto) throws InterruptedException {
        return await(controller.backfill(dto).getData());
    }

    @Test
    void multipleIntervalsRunInOneTaskFromShortToLong() throws Exception {
        Map<String, Object> p = run(request(List.of("H4", "M5", "H1"), null));

        assertEquals("done", p.get("status"));
        assertEquals(3, p.get("totalIntervals"));
        assertEquals(3, p.get("completedIntervals"));
        assertEquals(30, p.get("completedRecords"));
        assertEquals(List.of("5m", "1h", "4h"), p.get("succeededIntervals"));
        assertEquals(List.of(KLineInterval.M5, KLineInterval.H1, KLineInterval.H4), fetched);
    }

    @Test
    void duplicatesAreRemoved() throws Exception {
        Map<String, Object> p = run(request(List.of("M15", "M5", "M15", "M5"), null));

        assertEquals(2, p.get("totalIntervals"));
        assertEquals(List.of(KLineInterval.M5, KLineInterval.M15), fetched);
    }

    @Test
    void singleIntervalStillWorks() throws Exception {
        Map<String, Object> p = run(request(null, "M30"));

        assertEquals("done", p.get("status"));
        assertEquals(1, p.get("totalIntervals"));
        assertEquals(List.of(KLineInterval.M30), fetched);
    }

    @Test
    void neitherMeansAllIntervals() throws Exception {
        Map<String, Object> p = run(request(null, null));

        assertEquals(KLineInterval.values().length, p.get("totalIntervals"));
        assertEquals(Arrays.asList(KLineInterval.values()), fetched);
    }

    @Test
    void invalidIntervalIsParamError() {
        for (BackfillRequestDTO dto : List.of(
                request(List.of("M5", "M7"), null),
                request(null, "5m"),
                request(Arrays.asList("M5", null), null),
                request(null, ""))) {
            BizException e = assertThrows(BizException.class, () -> controller.backfill(dto));
            assertEquals(GlobalError.PARAM_ERROR.getCode(), e.getCode());
            assertTrue(e.getMessage().contains("不支持的 K 线周期"), e.getMessage());
        }
        assertTrue(fetched.isEmpty());
    }

    @Test
    void partialFailureContinuesAndReportsBothLists() throws Exception {
        failing = Set.of(KLineInterval.M15);

        Map<String, Object> p = run(request(List.of("M5", "M15", "H1"), null));

        assertEquals("error", p.get("status"));
        assertEquals(3, p.get("completedIntervals"));
        assertEquals(20, p.get("completedRecords"));
        assertEquals(List.of("5m", "1h"), p.get("succeededIntervals"));
        assertEquals(List.of("15m"), p.get("failedIntervals"));
        assertEquals("HTTP 500", p.get("lastError"));
        assertTrue(((String) p.get("errorMessage")).startsWith("失败周期: 15m；成功周期: 5m, 1h"));
    }

    @Test
    void failureInTimeRangeModeIsNotTreatedAsNoData() throws Exception {
        failing = Set.of(KLineInterval.M5);
        BackfillRequestDTO dto = request(List.of("M5", "H1"), null);
        dto.setEndTime(lastClosedOpen(KLineInterval.H1) + KLineInterval.H1.getMillis() - 1);
        dto.setStartTime(lastClosedOpen(KLineInterval.H1) - 5 * KLineInterval.H1.getMillis());

        Map<String, Object> p = run(dto);

        assertEquals("error", p.get("status"));
        assertEquals(List.of("5m"), p.get("failedIntervals"));
        assertEquals(List.of("1h"), p.get("succeededIntervals"));
        assertEquals(6, p.get("completedRecords"));
        assertEquals(6, db.all(KLineInterval.H1).size());
    }

    @Test
    void finishedProgressStaysSameUntilExpired() throws Exception {
        long[] now = {1_000_000L};
        controller.clock = () -> now[0];
        String taskId = controller.backfill(request(List.of("M5"), null)).getData();
        Map<String, Object> first = await(taskId);

        now[0] += QuoteSourceController.FINISHED_RETENTION_MS;
        assertEquals(first, progress(taskId));
        assertEquals(10, progress(taskId).get("completedRecords"));

        now[0] += 1;
        assertEquals("not_found", progress(taskId).get("status"));
    }
}
