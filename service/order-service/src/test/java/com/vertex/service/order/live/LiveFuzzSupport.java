package com.vertex.service.order.live;

import com.vertex.service.order.support.FakeBinance;
import com.vertex.service.order.support.SimulatedCrash;

import java.util.List;
import java.util.Map;
import java.util.Random;

/** 随机测试的公共步骤：随机交易所结果、写库 / 交易所调用中断、挂单成交。不加 Spring 注解 */
final class LiveFuzzSupport {

    private LiveFuzzSupport() {
    }

    static void randomExchange(LiveTestBase test, Random r) {
        FakeBinance.Kind[] kinds = FakeBinance.Kind.values();
        test.fake.defaultPlan = r.nextInt(2) == 0 ? FakeBinance.Plan.of(FakeBinance.Kind.FILL)
                : new FakeBinance.Plan(kinds[r.nextInt(kinds.length)], 0.3 + r.nextDouble() * 0.5);
        test.fake.lookupFails = r.nextInt(5) == 0;
    }

    /** 执行一步；约三分之一的步骤注入一次中断，中断后换一套全新的服务对象。返回是否中断 */
    static boolean step(LiveTestBase test, Random r, Runnable action) {
        boolean database = r.nextInt(6) == 0;
        boolean http = !database && r.nextInt(6) == 0;
        if (database) test.h.crash.arm(r.nextInt(12), r.nextBoolean());
        if (http) {
            int[] left = {r.nextInt(5)};
            java.util.function.Consumer<FakeBinance.Call> hook = call -> {
                if (left[0]-- == 0) throw new SimulatedCrash("call");
            };
            if (r.nextBoolean()) test.fake.beforeHandle = hook;
            else test.fake.afterHandle = hook;
        }
        boolean crashed = false;
        try {
            action.run();
        } catch (SimulatedCrash e) {
            crashed = true;
        }
        test.fake.beforeHandle = call -> {};
        test.fake.afterHandle = call -> {};
        test.h.crash.arm(-1, false);
        if (crashed) test.h.restart();
        return crashed;
    }

    /** 越过真实时间的等待：订单年龄、拒单退避、平仓复查间隔 */
    static void age(LiveTestBase test) {
        test.h.ageOrders();
        test.h.clearBackoff();
        // 止损后的短冷静期同样按真实时间计
        test.h.jdbc.update("UPDATE stg_strategy SET trading_paused_until = NULL");
        ((Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(
                (Object) test.trades(), "closeRecheckAfter")).clear();
    }

    static void finishWorking(LiveTestBase test, Random r) {
        for (var order : List.copyOf(test.fake.orders)) {
            boolean working = order.working() && !order.resting;
            if (working && (r == null || r.nextInt(2) == 0)) {
                test.fake.finish(order.clientOrderId, r == null || r.nextBoolean() ? "FILLED" : "EXPIRED", 1.0);
            }
        }
    }

    /** 只推进市价单（止盈挂单的成交由调用方控制） */
    static void finishWorkingMarket(LiveTestBase test, Random r) {
        for (var order : List.copyOf(test.fake.orders)) {
            if (!order.resting && order.working() && r.nextInt(2) == 0) {
                test.fake.finish(order.clientOrderId, r.nextBoolean() ? "FILLED" : "EXPIRED", 1.0);
            }
        }
    }

    static void calm(LiveTestBase test) {
        test.fake.defaultPlan = FakeBinance.Plan.of(FakeBinance.Kind.FILL);
        test.fake.lookupFails = false;
        finishWorking(test, null);
    }
}
