package com.vertex.service.quote.support;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.service.quote.source.rest.KLineFetchException;
import com.vertex.service.quote.source.rest.KLineRestClient;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** 假交易所：从 listedAt 起到当前时刻连续出 K 线，含正在形成的那根 */
public class FakeExchange implements KLineRestClient {

    public static final String EXCHANGE = "binance";
    public static final String SYMBOL = "ETHUSDT";

    public final long listedAt;
    public volatile int failures;
    public volatile long retryAfterMs;
    public final List<long[]> requests = new ArrayList<>();
    /** 每次请求返回前执行，用来模拟补数过程中到达的实时推送 */
    public volatile Runnable duringRequest = () -> { };

    public FakeExchange(long listedAt) {
        this.listedAt = listedAt;
    }

    @Override
    public String exchangeCode() {
        return EXCHANGE;
    }

    public static KLine bar(KLineInterval interval, long openTime, boolean closed, String close) {
        BigDecimal price = new BigDecimal(close);
        return KLine.builder().exchange(EXCHANGE).symbol(SYMBOL).interval(interval)
                .openTime(openTime).closeTime(openTime + interval.getMillis() - 1)
                .open(price).high(price).low(price).close(price).volume(BigDecimal.ONE)
                .closed(closed).build();
    }

    @Override
    public synchronized List<KLine> fetchKLines(String symbol, KLineInterval interval,
                                                Long startTime, Long endTime, int limit) {
        requests.add(new long[]{startTime == null ? -1 : startTime, endTime == null ? -1 : endTime, limit});
        duringRequest.run();
        if (failures > 0) {
            failures--;
            throw new KLineFetchException("boom", retryAfterMs);
        }
        long step = interval.getMillis();
        long now = System.currentTimeMillis();
        long end = endTime == null ? now : Math.min(endTime, now);
        long first = startTime != null ? Math.floorDiv(startTime + step - 1, step) * step
                : (Math.floorDiv(end, step) - limit + 1) * step;
        List<KLine> out = new ArrayList<>();
        for (long t = Math.max(first, listedAt); t <= end && out.size() < limit; t += step) {
            out.add(bar(interval, t, t + step - 1 <= now, "100"));
        }
        return out;
    }
}
