package com.vertex.service.order.live;

import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.PositionMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 快慢两腿同账户、同交易对的随机测试：两腿可能同为多头。
 * 奇数种子打开滑点保护（快腿挂限价单）。结束时数量三方一致，已实现盈亏等于成交额减全部手续费。
 */
class LiveTwoLegFuzzTest extends SignalTestBase {

    private static final int SEEDS = Integer.getInteger("fuzz.seeds", 10);
    private static final int FIRST = Integer.getInteger("fuzz.first", 0);

    @Test
    void bothLegsConvergeAndEveryFeeIsBookedOnce() {
        int crashes = 0, fills = 0;
        for (int seed = FIRST; seed < FIRST + SEEDS; seed++) {
            resetFast();
            boolean limit = seed % 2 != 0;
            if (limit) h.enableSlippage();
            Random r = new Random(seed * 7919L + 13);
            StringBuilder log = new StringBuilder("seed " + seed);
            int bar = 1, level = 0;
            for (int step = 0; step < 45; step++) {
                if (r.nextInt(3) == 0) {
                    bar++;
                    level = r.nextInt(5);
                }
                LiveFuzzSupport.randomExchange(this, r);
                fake.cancelFails = r.nextInt(6) == 0;
                int action = r.nextInt(10), b = bar, l = level;
                boolean crashed = LiveFuzzSupport.step(this, r, () -> act(action, b, l));
                if (crashed) crashes++;
                if (r.nextBoolean()) LiveFuzzSupport.age(this);
                LiveFuzzSupport.finishWorking(this, r);
                log.append("\n ").append(step).append(" a").append(action).append(" bar").append(bar).append(" L")
                        .append(level).append(" ").append(fake.defaultPlan.kind()).append(crashed ? " CRASH" : "")
                        .append(" exL ").append(fake.longQty()).append(" exS ").append(fake.shortQty())
                        .append(" slow ").append(local(SLOW).stripTrailingZeros().toPlainString())
                        .append(" fast ").append(fastLocal().stripTrailingZeros().toPlainString());
                assertTrue(fake.longQty().signum() >= 0 && fake.shortQty().signum() >= 0, log.toString());
                assertTrue(fake.longQty().compareTo(new BigDecimal("3.40")) <= 0
                        && fake.shortQty().compareTo(new BigDecimal("1.70")) <= 0, "超量 " + log);
            }
            LiveFuzzSupport.calm(this);
            fake.cancelFails = false;
            for (int i = 0; i < 5; i++) {
                LiveFuzzSupport.age(this);
                poll();
                submit(bar, level);
            }
            check(log);
            for (int next : new int[]{0, 3}) {
                bar++;
                for (int i = 0; i < 3; i++) {
                    LiveFuzzSupport.age(this);
                    submit(bar, next);
                    poll();
                }
            }
            check(log);
            assertQty("1.273", local(SLOW));
            if (open(FAST) != null) trades().executeClose(open(FAST));
            check(log);
            assertQty("1.273", fake.longQty());
            bar++;
            for (int i = 0; i < 3; i++) {
                LiveFuzzSupport.age(this);
                submit(bar, 0);
                poll();
            }
            check(log);
            assertEquals(0, fake.longQty().signum() + fake.shortQty().signum(), log.toString());
            // 进程中断时没记完的手续费由轮询补记
            LiveFuzzSupport.age(this);
            poll();
            checkPnl(log);
            fills += (int) fake.orders.stream().filter(o -> o.executed.signum() > 0).count();
        }
        System.out.println("FUZZ_TWO_LEGS seeds=" + SEEDS + " crashes=" + crashes + " fills=" + fills);
    }

    private void act(int action, int bar, int level) {
        Position fastLeg = open(FAST), slowLeg = open(SLOW);
        switch (action) {
            case 0, 1 -> buy();
            case 2 -> sell();
            case 3, 4, 5 -> submit(bar, level);
            case 6 -> {
                if (fastLeg != null) trades().executeStopLossClose(fastLeg);
            }
            case 7 -> {
                if (slowLeg != null) {
                    slowLeg.setStopTriggerPrice(new BigDecimal("1"));
                    trades().executeStopLossClose(slowLeg);
                }
            }
            default -> poll();
        }
    }

    private void check(StringBuilder log) {
        BigDecimal fastQty = fastLocal();
        assertTrue(same(fake.longQty(), local(SLOW).add(fastQty.max(BigDecimal.ZERO))),
                "long " + fake.longQty() + " slow " + local(SLOW) + " fast " + fastQty + " " + log);
        assertTrue(same(fake.shortQty(), fastQty.min(BigDecimal.ZERO).negate()), "short " + log);
        assertEquals(0, orders().stream().filter(o -> o.getStatus() == OrderStatus.SUBMITTED).count(), log.toString());
        assertEquals(0, orders().stream().filter(o -> Boolean.TRUE.equals(o.getCloseExtra())).count(), log.toString());
        if (open(FAST) != null) assertNotNull(open(FAST).getStopLoss(), log.toString());
    }

    private void checkPnl(StringBuilder log) {
        assertEquals(0, orders().stream().filter(o -> Boolean.TRUE.equals(o.getFeePending())).count(), log.toString());
        BigDecimal expected = BigDecimal.ZERO;
        for (var o : fake.orders) {
            expected = expected.add("SELL".equals(o.side) ? o.quote : o.quote.negate())
                    .subtract(o.quote.multiply(fake.feeRate));
        }
        double actual = h.bean(PositionMapper.class).selectList(null).stream()
                .mapToDouble(p -> p.getRealizedPnl().doubleValue()).sum();
        assertEquals(expected.doubleValue(), actual, 0.001, log.toString());
    }
}
