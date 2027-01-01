package com.vertex.service.order.live;

import com.vertex.model.entity.trading.*;
import com.vertex.service.order.support.FakeBinance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigDecimal;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 设计 9.3 #16：挂单 + 开平仓 + 超时 / 拒单 / 部分成交 / 撤单查单故障 / 进程中断的随机回放。
 * 种子数：环境变量 TP_FUZZ_SEEDS（默认 25）。
 */
class TpMakerFuzzTest extends TpMakerTestBase {

    private static final int SEEDS = Integer.parseInt(System.getenv().getOrDefault("TP_FUZZ_SEEDS", "25"));
    private static final int FIRST = Integer.parseInt(System.getenv().getOrDefault("TP_FUZZ_FIRST", "0"));

    @ParameterizedTest
    @EnumSource(FakeBinance.Occupancy.class)
    void case16_randomReplayConverges(FakeBinance.Occupancy occupancy) {
        int crashes = 0, tpFills = 0, placed = 0;
        for (int seed = FIRST; seed < FIRST + SEEDS; seed++) {
            resetFast();
            setUpTp();
            fake.occupancy = occupancy;
            Random r = new Random(seed * 31L + occupancy.ordinal());
            fake.shrinkOversize = r.nextBoolean();
            fake.gtxExpires = r.nextBoolean();
            StringBuilder log = new StringBuilder(occupancy + " seed " + seed);
            long skew = 0;
            for (int step = 0; step < 30; step++) {
                LiveFuzzSupport.randomExchange(this, r);
                fake.cancelFails = r.nextInt(5) == 0;
                fake.userTradesFail = r.nextInt(8) == 0;
                if (r.nextInt(5) == 0) {
                    fake.nextResting(new FakeBinance.Kind[]{FakeBinance.Kind.REJECT,
                            FakeBinance.Kind.TIMEOUT_FILLED, FakeBinance.Kind.TIMEOUT_LOST}[r.nextInt(3)]);
                }
                // 挂单随机成交一部分或全部
                for (var order : fake.workingResting()) {
                    if (r.nextInt(3) == 0) {
                        double done = order.executed.doubleValue() / order.quantity.doubleValue();
                        fake.fill(order.clientOrderId, r.nextBoolean() ? 1.0 : Math.min(1.0, done + r.nextDouble()));
                    }
                }
                int action = r.nextInt(10);
                boolean crashed = LiveFuzzSupport.step(this, r, () -> act(action));
                if (crashed) crashes++;
                if (r.nextBoolean()) {
                    LiveFuzzSupport.age(this);
                    ageTpRows(1);
                    skew += 61_000;
                }
                advance(skew);
                LiveFuzzSupport.finishWorkingMarket(this, r);
                // 多数情况下对账线程跟得上
                if (r.nextInt(3) > 0) {
                    fake.lookupFails = false;
                    fake.cancelFails = false;
                    tick();
                }
                log.append("\n ").append(step).append(" a").append(action).append(crashed ? " CRASH" : "")
                        .append(fake.cancelFails ? " nocancel" : "").append(fake.lookupFails ? " nolookup" : "")
                        .append(" ex ").append(exchangeNet()).append(" loc ")
                        .append(fastLocal().stripTrailingZeros().toPlainString());
                assertTrue(fake.longQty().signum() >= 0 && fake.shortQty().signum() >= 0, "仓位反向 " + log);
                assertTrue(fake.longQty().signum() == 0 || fake.shortQty().signum() == 0, "多空同时存在 " + log);
                assertTrue(fake.workingResting().size() <= 1 || crashed, "两张挂单 " + log);
            }
            calmAll();
            for (int i = 0; i < 6; i++) {
                LiveFuzzSupport.age(this);
                ageTpRows(11);
                skew += 400_000;
                advance(skew);
                poll();
                tick();
            }
            // 平掉剩下的，再对账
            if (fastPosition() != null) trades().executeClose(fastPosition());
            for (int i = 0; i < 4; i++) {
                LiveFuzzSupport.age(this);
                ageTpRows(11);
                skew += 400_000;
                advance(skew);
                poll();
                tick();
            }
            String trace = log.toString();
            assertEquals(0, exchangeNet().compareTo(fastLocal()), () -> "数量不一致 " + fake.longQty() + " "
                    + fastLocal() + " " + trace);
            assertTrue(tpRows().stream().noneMatch(row -> row.getActiveFlag() != null), () -> tpRows() + trace);
            assertTrue(fake.workingResting().isEmpty(), trace);
            BigDecimal filled = fake.restingOrders().stream().map(o -> o.executed)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal booked = tpOrders().stream().map(Order::getFilledQuantity)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            assertEquals(0, filled.compareTo(booked), () -> "挂单成交 " + filled + " 入账 " + booked + " " + trace);
            assertTrue(tpRows().stream().noneMatch(TpOrder::getFeePending), trace);
            placed += fake.restingOrders().size();
            tpFills += (int) fake.restingOrders().stream().filter(o -> o.executed.signum() > 0).count();
        }
        System.out.println("FUZZ_TP " + occupancy + " seeds=" + SEEDS + " crashes=" + crashes
                + " placed=" + placed + " tpFills=" + tpFills);
        assertTrue(tpFills > 0, "回放没有覆盖到挂单成交");
    }

    private void calmAll() {
        fake.cancelFails = false;
        fake.userTradesFail = false;
        LiveFuzzSupport.calm(this);
    }

    private void act(int action) {
        switch (action) {
            case 0 -> buy();
            case 1 -> sell();
            case 2 -> {
                if (fastPosition() != null) trades().executeStopLossClose(fastPosition());
            }
            case 3 -> {
                if (fastPosition() != null) trades().executeClose(fastPosition());
            }
            case 4 -> poll();
            default -> tick();
        }
    }
}
