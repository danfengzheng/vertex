package com.vertex.service.order.live;

import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.TargetStateMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 慢腿随机测试：调仓、止损、人工平仓、轮询核实，随机超时 / 拒单 / 部分成交 / 查单失败，
 * 任意一步（含止损、人工平仓、核实平仓单）的写库和交易所调用都可能中断重启。
 */
class LiveTargetFuzzTest extends LiveTestBase {

    private static final int SEEDS = Integer.getInteger("fuzz.seeds", 20);
    private static final int FIRST = Integer.getInteger("fuzz.first", 0);

    @Test
    void randomStepsAlwaysConvergeToTheExchange() {
        int crashes = 0;
        for (int seed = FIRST; seed < FIRST + SEEDS; seed++) {
            stopHarness();
            startHarness();
            Random r = new Random(seed);
            StringBuilder log = new StringBuilder("seed " + seed);
            int bar = 1, level = 0;
            for (int step = 0; step < 30; step++) {
                if (r.nextInt(3) == 0) {
                    bar++;
                    level = r.nextInt(5);
                }
                LiveFuzzSupport.randomExchange(this, r);
                int action = r.nextInt(7);
                int currentBar = bar, currentLevel = level;
                boolean crashed = LiveFuzzSupport.step(this, r, () -> {
                    if (action <= 2) submit(currentBar, currentLevel);
                    else if (action <= 4) close(action == 3);
                    else poll();
                });
                if (crashed) crashes++;
                if (r.nextBoolean()) LiveFuzzSupport.age(this);
                LiveFuzzSupport.finishWorking(this, r);
                log.append("\n ").append(step).append(" a").append(action).append(" bar").append(bar).append(" L")
                        .append(level).append(crashed ? " CRASH" : "").append(" ex ").append(fake.longQty())
                        .append(" loc ").append(local(SLOW).stripTrailingZeros().toPlainString());
                assertTrue(fake.longQty().signum() >= 0, log.toString());
                assertTrue(fake.longQty().compareTo(new BigDecimal("1.70")) <= 0, "重复加仓 " + log);
            }
            LiveFuzzSupport.calm(this);
            for (int i = 0; i < 5; i++) {
                LiveFuzzSupport.age(this);
                poll();
                submit(bar, level);
            }
            // 归零解锁后重新到 3 档：必须完全一致且能恢复正常
            for (int next : new int[]{0, 3}) {
                bar++;
                for (int i = 0; i < 3; i++) {
                    LiveFuzzSupport.age(this);
                    submit(bar, next);
                    poll();
                }
                assertEquals(0, fake.longQty().compareTo(local(SLOW)),
                        "ex " + fake.longQty() + " local " + local(SLOW) + " " + log);
                assertEquals(next, state().getExecutedLevel(), log.toString());
                assertQty(next == 0 ? "0" : "1.273", fake.longQty());
                assertNull(state().getPendingOrderId(), log.toString());
            }
            assertEquals(0, orders().stream().filter(o -> o.getStatus() == OrderStatus.SUBMITTED).count(),
                    log.toString());
        }
        System.out.println("FUZZ_TARGET seeds=" + SEEDS + " crashes=" + crashes);
    }

    private void close(boolean stop) {
        Position position = open(SLOW);
        if (position == null) return;
        if (stop) {
            position.setStopTriggerPrice(new BigDecimal("1"));
            trades().executeStopLossClose(position);
        } else {
            trades().executeClose(position);
        }
    }
}
