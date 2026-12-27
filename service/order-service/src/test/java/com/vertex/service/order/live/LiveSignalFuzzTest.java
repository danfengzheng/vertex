package com.vertex.service.order.live;

import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.PositionMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** 快腿随机测试：开仓、反手、分阶段止盈、止损、人工平仓、核实；超时、拒单、部分成交、中断重启。
 * 奇数种子打开滑点保护：开仓是限价单，挂着分多次成交，撤单偶尔超时。
 */
class LiveSignalFuzzTest extends SignalTestBase {

    private static final int SEEDS = Integer.getInteger("fuzz.seeds", 30);
    private static final int FIRST = Integer.getInteger("fuzz.first", 0);
    private static final BigDecimal FULL = new BigDecimal("1.697");

    @Test
    void randomStepsAlwaysConvergeToTheExchange() {
        int crashes = 0, fills = 0;
        for (int seed = FIRST; seed < FIRST + SEEDS; seed++) {
            resetFast();
            boolean limit = seed % 2 != 0;
            if (limit) h.enableSlippage();
            h.jdbc.update("UPDATE stg_strategy SET take_profit_pct1 = 5, take_profit_size1 = 40, "
                    + "take_profit_pct2 = 10, take_profit_size2 = 60, move_stop_to_breakeven_after_stage = 1 "
                    + "WHERE id = ?", FAST);
            Random r = new Random(seed);
            StringBuilder log = new StringBuilder("seed " + seed);
            for (int step = 0; step < 30; step++) {
                LiveFuzzSupport.randomExchange(this, r);
                fake.cancelFails = limit && r.nextInt(5) == 0;
                int action = r.nextInt(7);
                boolean crashed = LiveFuzzSupport.step(this, r, () -> act(action));
                if (crashed) crashes++;
                if (r.nextBoolean()) LiveFuzzSupport.age(this);
                if (limit) progressResting(r);
                else LiveFuzzSupport.finishWorking(this, r);
                log.append("\n ").append(step).append(" a").append(action).append(" ").append(fake.defaultPlan.kind())
                        .append(fake.lookupFails ? " nolookup" : "").append(crashed ? " CRASH" : "")
                        .append(" ex ").append(exchangeNet()).append(" loc ")
                        .append(fastLocal().stripTrailingZeros().toPlainString());
                assertTrue(fake.longQty().compareTo(FULL) <= 0 && fake.shortQty().compareTo(FULL) <= 0,
                        "重复开仓 " + log);
                assertTrue(fake.longQty().signum() == 0 || fake.shortQty().signum() == 0, "多空同时存在 " + log);
                assertTrue(openPositions().size() <= 1, log.toString());
            }
            LiveFuzzSupport.calm(this);
            fake.cancelFails = false;
            for (int i = 0; i < 4; i++) {
                LiveFuzzSupport.age(this);
                poll();
            }
            verify(log);
            // 仍能正常开仓、反手、平仓
            buy();
            LiveFuzzSupport.age(this);
            sell();
            assertEquals(0, FULL.compareTo(fake.shortQty()), () -> "反手后 " + fake.shortQty() + " " + log);
            verify(log);
            trades().executeClose(fastPosition());
            assertQty("0", fake.shortQty());
            verify(log);
            verifyPnl(log);
            fills += (int) fake.orders.stream().filter(o -> o.executed.signum() > 0).count();
        }
        System.out.println("FUZZ_SIGNAL seeds=" + SEEDS + " crashes=" + crashes + " fills=" + fills);
    }

    private void verify(StringBuilder log) {
        assertTrue(same(exchangeNet(), fastLocal()), "ex " + exchangeNet() + " local " + fastLocal() + " " + log);
        assertEquals(0, orders().stream().filter(o -> o.getStatus() == OrderStatus.SUBMITTED).count(), log.toString());
        assertEquals(0, orders().stream().filter(o -> Boolean.TRUE.equals(o.getFeePending())).count(),
                log.toString());
        assertEquals(0, orders().stream().filter(o -> Boolean.TRUE.equals(o.getCloseExtra())).count(),
                log.toString());
        if (fastPosition() != null) assertNotNull(fastPosition().getStopLoss(), log.toString());
    }

    /** 挂单随机：不动、按新价格再成交一部分、全部成交、撤销 */
    private void progressResting(Random r) {
        for (var order : List.copyOf(fake.orders)) {
            if (!order.status.equals("NEW") && !order.status.equals("PARTIALLY_FILLED")) continue;
            int what = r.nextInt(4);
            if (what == 0) continue;
            double done = order.executed.doubleValue() / order.quantity.doubleValue();
            BigDecimal price = fake.price;
            fake.price = BigDecimal.valueOf(2940 + r.nextInt(121));
            if (what == 1) fake.finish(order.clientOrderId, "PARTIALLY_FILLED", done + r.nextDouble() * (1 - done));
            else if (what == 2) fake.finish(order.clientOrderId, "FILLED", 1.0);
            else fake.finish(order.clientOrderId, "CANCELED", done);
            fake.price = price;
        }
    }

    /** 全部平掉之后：已实现盈亏合计 = 卖出额 − 买入额 − 全部手续费 */
    private void verifyPnl(StringBuilder log) {
        BigDecimal expected = BigDecimal.ZERO;
        for (var o : fake.orders) {
            expected = expected.add("SELL".equals(o.side) ? o.quote : o.quote.negate())
                    .subtract(o.quote.multiply(fake.feeRate));
        }
        double actual = h.bean(PositionMapper.class).selectList(null).stream()
                .mapToDouble(p -> p.getRealizedPnl().doubleValue()).sum();
        assertEquals(expected.doubleValue(), actual, 0.001, log.toString());
    }

    private List<Position> openPositions() {
        return h.bean(PositionMapper.class).selectList(null).stream()
                .filter(p -> p.getStatus() == PositionStatus.OPEN).toList();
    }

    private void act(int action) {
        Position position = fastPosition();
        if (action == 0) {
            buy();
        } else if (action == 1) {
            sell();
        } else if (action == 2 && position != null) {
            int stage = position.getTakeProfitStage() == null ? 0 : position.getTakeProfitStage();
            if (stage < 2) {
                trades().executePartialClose(position,
                        position.getInitialQuantity().multiply(new BigDecimal(stage == 0 ? "0.4" : "0.6")), stage + 1);
            }
        } else if (action == 3 && position != null) {
            trades().executeStopLossClose(position);
        } else if (action == 4 && position != null) {
            trades().executeClose(position);
        } else {
            poll();
        }
    }
}
