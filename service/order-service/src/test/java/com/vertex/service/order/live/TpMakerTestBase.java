package com.vertex.service.order.live;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyTp;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.mapper.StrategyTpRefMapper;
import com.vertex.service.order.mapper.TpOrderMapper;
import com.vertex.service.order.support.FakeBinance;
import com.vertex.service.order.support.LiveHarness;
import com.vertex.service.order.task.TpMakerTask;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 止盈挂单：快腿开多，价格 3000、止盈 2% = 3060，数量 1.733（26% × 2 倍）。
 * 对账线程不自动跑，由 {@link #tick()} 显式触发。
 */
abstract class TpMakerTestBase extends SignalTestBase {

    @org.junit.jupiter.api.BeforeEach
    void enableTpMaker() {
        setUpTp();
    }

    /** 随机测试换环境后重新调用 */
    void setUpTp() {
        fast.setTakeProfitPct(new BigDecimal("2"));
        h.bean(com.vertex.service.order.mapper.StrategyRefMapper.class).updateById(fast);
        h.tpMakerGate(true);
        switchOn(fast);
    }

    void switchOn(Strategy strategy) {
        StrategyTp config = new StrategyTp();
        config.setStrategyId(strategy.getId());
        config.setEnabled(1);
        config.setMakerFeeRate(new BigDecimal("0.0002"));
        config.setEnabledAtMs(System.currentTimeMillis() - 1000);
        h.bean(StrategyTpRefMapper.class).insert(config);
    }

    void switchOff() {
        h.jdbc.update("UPDATE stg_strategy_tp SET enabled = 0");
    }

    /** 直接调对账器：模拟中断（Error）要能穿出来 */
    void tick() {
        h.bean(com.vertex.service.order.service.impl.TpMakerReconciler.class).runOnce();
    }

    com.vertex.service.order.service.impl.TpMakerService maker() {
        return h.bean(com.vertex.service.order.service.impl.TpMakerService.class);
    }

    /** 拨快限频与退避用的时钟（重启后要重新拨） */
    void advance(long millis) {
        java.util.function.LongSupplier base = () -> System.nanoTime() / 1_000_000 + millis;
        org.springframework.test.util.ReflectionTestUtils.setField((Object) maker(), "clock", base);
    }

    /** 挂单行的落库时间往前拨，越过“查不到不算不存在”的年龄 */
    void ageTpRows(int minutes) {
        h.jdbc.update("UPDATE trd_tp_order SET create_time = DATEADD('MINUTE', -?, create_time),"
                + " update_time = DATEADD('MINUTE', -?, update_time)", minutes, minutes);
    }

    long count(String stage) {
        return h.notifications.stream().filter(n -> n.startsWith(stage + ":")).count();
    }

    /** 告警走异步线程池：等到至少一条，再多等一会儿看有没有重复 */
    long alertsOf(String stage) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (count(stage) == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10);
        Thread.sleep(200);
        return count(stage);
    }

    List<Order> tpOrders() {
        return orders().stream().filter(o -> o.getClientOrderId() != null
                && o.getClientOrderId().startsWith("vxp")).toList();
    }

    static boolean isResting(FakeBinance.Call call) {
        String id = call.params().getOrDefault("origClientOrderId", call.params().get("newClientOrderId"));
        return id != null && id.startsWith("vxp");
    }

    /** 成交合计 = 入账合计，且本地与交易所数量一致 */
    void assertBooksMatchExchange() {
        BigDecimal exchange = exchangeNet();
        BigDecimal local = fastLocal();
        assertEquals(0, exchange.compareTo(local), "交易所 " + exchange + " 本地 " + local);
        BigDecimal filled = fake.restingOrders().stream().map(o -> o.executed)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal booked = tpOrders().stream().map(Order::getFilledQuantity)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(0, filled.compareTo(booked), "挂单成交 " + filled + " 入账 " + booked);
    }

    /** 开多并挂好止盈单 */
    Position openWithTp() {
        buy();
        tick();
        return fastPosition();
    }

    FakeBinance.FakeOrder tp() {
        List<FakeBinance.FakeOrder> working = fake.workingResting();
        org.junit.jupiter.api.Assertions.assertEquals(1, working.size(), "应恰好有一张挂单: " + fake.calls);
        return working.get(0);
    }

    List<TpOrder> tpRows() {
        return h.bean(TpOrderMapper.class).selectList(new LambdaQueryWrapper<TpOrder>().orderByAsc(TpOrder::getId));
    }

    Position position(Long id) {
        return h.bean(PositionMapper.class).selectById(id);
    }

    /** 市价只减仓单（不含挂单） */
    List<FakeBinance.Call> marketCloses() {
        return fake.orderPosts().stream().filter(c -> "MARKET".equals(c.params().get("type"))
                && "SELL".equals(c.params().get("side"))).toList();
    }
}
