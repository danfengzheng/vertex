package com.vertex.service.order.live;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.vertex.api.trading.TargetBarLevel;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.TargetRebalance;
import com.vertex.model.entity.strategy.TargetState;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.*;
import com.vertex.service.order.service.impl.TradeExecutionService;
import com.vertex.service.order.support.FakeBinance;
import com.vertex.service.order.support.LiveHarness;
import com.vertex.service.order.task.FuturesOrderFillTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 默认数量（权益 10000、26%、2 倍、价格 3000）：1 档 0.424，2 档 0.848，3 档 1.273，4 档 1.697 */
abstract class LiveTestBase {

    static final long H4 = 4 * 3_600_000L;
    static final long T0 = 1_699_992_000_000L;
    static final long SLOW = 7L;

    LiveHarness h;
    FakeBinance fake;
    Strategy slow;

    @BeforeEach
    void startHarness() {
        h = new LiveHarness();
        fake = h.fake;
        slow = h.insert(LiveHarness.liveTarget(SLOW));
    }

    @AfterEach
    void stopHarness() {
        h.close();
    }

    static long bar(int n) {
        return T0 + n * H4;
    }

    static BigDecimal qty(String value) {
        return new BigDecimal(value);
    }

    TradeExecutionService trades() {
        return h.bean(TradeExecutionService.class);
    }

    void submit(int barIndex, int level) {
        trades().executeTargetLevels(slow, List.of(new TargetBarLevel(bar(barIndex), level)));
    }

    void poll() {
        h.bean(FuturesOrderFillTask.class).pollSubmittedFuturesOrders();
    }

    TargetState state() {
        return h.bean(TargetStateMapper.class).selectById(SLOW);
    }

    List<Order> orders() {
        return h.bean(OrderMapper.class).selectList(new LambdaQueryWrapper<Order>().orderByAsc(Order::getId));
    }

    Order lastOrder() {
        List<Order> all = orders();
        return all.get(all.size() - 1);
    }

    List<TargetRebalance> rebalances() {
        return h.bean(TargetRebalanceMapper.class).selectList(null).stream()
                .sorted(Comparator.comparing(TargetRebalance::getBarTime)).toList();
    }

    TargetRebalance rebalance(int barIndex) {
        return rebalances().stream().filter(r -> r.getBarTime() == bar(barIndex)).findFirst().orElseThrow();
    }

    Position open(long strategyId) {
        return h.bean(PositionMapper.class).selectOne(new LambdaQueryWrapper<Position>()
                .eq(Position::getStrategyId, strategyId).eq(Position::getStatus, PositionStatus.OPEN));
    }

    BigDecimal local(long strategyId) {
        Position position = open(strategyId);
        return position == null ? BigDecimal.ZERO : position.getQuantity();
    }

    static void assertQty(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " got " + actual);
    }

    /** 三处一致：假币安多头腿净成交量、本地持仓数量、已执行档数 */
    void assertThreeWay(String quantity, int level) {
        assertQty(quantity, fake.longQty());
        assertQty(quantity, local(SLOW));
        assertEquals(level, state().getExecutedLevel(), "已执行档数");
    }

    long alerts(String containing) {
        return h.notifications.stream().filter(n -> n.startsWith("TARGET_ALERT:") && n.contains(containing)).count();
    }

    /** 告警走异步线程池 */
    void awaitAlert(String containing) {
        long deadline = System.currentTimeMillis() + 3000;
        while (alerts(containing) == 0 && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
        }
        org.junit.jupiter.api.Assertions.assertTrue(alerts(containing) > 0,
                "没有收到告警 " + containing + ": " + h.notifications);
    }
}
