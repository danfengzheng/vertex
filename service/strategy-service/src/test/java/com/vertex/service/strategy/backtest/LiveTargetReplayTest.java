package com.vertex.service.strategy.backtest;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.vertex.api.trading.ITradeExecutionListener;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.TargetRebalance;
import com.vertex.model.entity.strategy.TargetState;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionStatus;
import com.vertex.model.vo.strategy.TargetBacktestResultVO;
import com.vertex.model.vo.strategy.TargetBacktestResultVO.RebalanceRecord;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.mapper.TargetRebalanceMapper;
import com.vertex.service.order.mapper.TargetStateMapper;
import com.vertex.service.order.service.TradeExecutionListenerImpl;
import com.vertex.service.order.service.impl.TradeExecutionService;
import com.vertex.service.order.support.FakeBinance;
import com.vertex.service.order.support.LiveHarness;
import com.vertex.service.order.task.FuturesOrderFillTask;
import com.vertex.service.order.task.StopLossChecker;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.mapper.TargetStateRefMapper;
import com.vertex.service.strategy.target.TargetAlerts;
import com.vertex.service.strategy.target.TargetStrategyProcessor;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 用实盘路径 + 假币安回放 2024-01-01 起的历史（数据目录 V015_DATA，未设置时跳过）。
 * 正常回放的调仓时间、前后档数、止损次数与 {@link TargetBacktestService} 完全一致；
 * 另跑一遍随机注入超时、拒单、部分成交（固定种子），核对三处一致。
 */
class LiveTargetReplayTest {

    private static final long M5 = KLineInterval.M5.getMillis();
    private static final long H4 = KLineInterval.H4.getMillis();
    private static final long START = 1704067200000L;
    private static final long END = 1797984000000L;
    private static final BigDecimal CAPITAL = new BigDecimal("10000");
    private static final long SLOW = 7L;

    private static TargetPaperReplayTest.Data data;

    @BeforeAll
    static void loadData() throws IOException {
        String dir = System.getenv("V015_DATA");
        Assumptions.assumeTrue(dir != null && !dir.isBlank(), "未设置 V015_DATA，跳过历史回放");
        Assumptions.assumeTrue(Files.exists(Paths.get(dir, "h4.csv")), "V015_DATA 下没有 h4.csv，跳过历史回放");
        data = TargetPaperReplayTest.Data.load(Paths.get(dir));
    }

    @ParameterizedTest(name = "止损 {0}")
    @ValueSource(strings = {"0", "0.08"})
    void liveReplayMatchesBacktestRebalancesAndStopCount(String stop) throws Exception {
        TargetBacktestResultVO futures = reference(new BigDecimal(stop), new BigDecimal("0.0002"), true);
        TargetBacktestResultVO spot = reference(new BigDecimal(stop), BigDecimal.ZERO, false);
        try (Replay replay = new Replay(new BigDecimal(stop), null)) {
            replay.run();

            List<String> expected = new ArrayList<>();
            for (RebalanceRecord r : futures.getRebalances()) {
                if ("INITIAL".equals(r.getReason()) || "REBALANCE".equals(r.getReason())) {
                    expected.add(r.getTime() + ":" + r.getFromLevel() + "->" + r.getToLevel());
                }
            }
            List<TargetRebalance> rows = replay.rows();
            assertEquals(List.of(), rows.stream().filter(r -> !"SUCCESS".equals(r.getStatus())).toList());
            List<String> actual = rows.stream()
                    .map(r -> (r.getBarTime() + H4) + ":" + r.getFromLevel() + "->" + r.getToLevel()).toList();
            assertEquals(expected, actual);
            assertEquals(spot.getStopLossCount().longValue(), replay.stops, "止损次数");
            replay.assertThreeWay("结束");
            System.out.println("V015_LIVE_REPLAY stop=" + stop + " rebalances=" + actual.size()
                    + " stops=" + replay.stops + " orders=" + replay.h.fake.orders.size());
        }
    }

    @Test
    void replayWithRandomFaultsEndsConsistent() throws Exception {
        for (String stop : new String[]{"0", "0.08"}) {
            Faults faults = new Faults(20261228L);
            try (Replay replay = new Replay(new BigDecimal(stop), faults)) {
                replay.run();
                replay.assertThreeWay("结束");
                assertTrue(faults.counts.size() == FakeBinance.Kind.values().length, "每种结果都要出现 " + faults.counts);
                System.out.println("V015_LIVE_FAULTS stop=" + stop + " faults=" + faults.counts
                        + " lookupOutages=" + faults.outages + " checks=" + replay.checks
                        + " stops=" + replay.stops + " orders=" + replay.h.fake.orders.size()
                        + " records=" + replay.rows().size());
            }
        }
    }

    private static TargetBacktestResultVO reference(BigDecimal stopRatio, BigDecimal slippage, boolean futures) {
        TargetBacktestService service = new TargetBacktestService(null, null, null);
        List<KLine> bars = data.m5Bars.subList(1, data.m5Bars.size());
        return service.simulateSlow(bars, data.m5Bars.get(0), data.targetsByCloseTime,
                futures ? data.futuresCloses : Map.of(), futures ? data.funding : new TreeMap<>(),
                new TargetBacktestService.SlowParams(START, END, new BigDecimal("0.26"), 2,
                        new BigDecimal("0.0005"), slippage, stopRatio, CAPITAL),
                futures ? "FUTURES" : "SPOT");
    }

    private static final class Faults {
        final Random random;
        final Map<FakeBinance.Kind, Integer> counts = new EnumMap<>(FakeBinance.Kind.class);
        int outages;

        Faults(long seed) {
            random = new Random(seed);
        }

        FakeBinance.Plan next() {
            int roll = random.nextInt(100);
            FakeBinance.Kind kind = roll < 55 ? FakeBinance.Kind.FILL
                    : roll < 64 ? FakeBinance.Kind.REJECT
                    : roll < 73 ? FakeBinance.Kind.EXPIRE_PARTIAL
                    : roll < 80 ? FakeBinance.Kind.PARTIAL_WORKING
                    : roll < 86 ? FakeBinance.Kind.NEW_WORKING
                    : roll < 93 ? FakeBinance.Kind.TIMEOUT_FILLED
                    : FakeBinance.Kind.TIMEOUT_LOST;
            counts.merge(kind, 1, Integer::sum);
            return new FakeBinance.Plan(kind, 0.2 + random.nextDouble() * 0.7);
        }
    }

    private static final class Replay implements AutoCloseable {
        final LiveHarness h = new LiveHarness();
        final Faults faults;
        final TargetPaperReplayTest.ClockStore store = new TargetPaperReplayTest.ClockStore();
        final Strategy strategy = LiveHarness.liveTarget(SLOW);
        final TargetStrategyProcessor processor;
        final TradeExecutionService trades;
        final StopLossChecker checker;
        private Position open;
        long stops;
        long checks;

        Replay(BigDecimal stopRatio, Faults faults) throws Exception {
            this.faults = faults;
            store.h4.addAll(data.h4);
            strategy.setStopLossPct(stopRatio.multiply(new BigDecimal("100")));
            h.insert(strategy);
            MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(h.dataSource);
            factory.setConfiguration(new MybatisConfiguration());
            SqlSessionTemplate template = new SqlSessionTemplate(factory.getObject());
            template.getConfiguration().addMapper(TargetStateRefMapper.class);
            trades = h.bean(TradeExecutionService.class);
            checker = h.bean(StopLossChecker.class);
            processor = new TargetStrategyProcessor(store, List.of(), template.getMapper(TargetStateRefMapper.class),
                    mock(StrategyMapper.class), new TargetAlerts());
            ReflectionTestUtils.setField(processor, "tradeExecutionListener",
                    (ITradeExecutionListener) new TradeExecutionListenerImpl(trades));
            if (faults != null) h.fake.planner = call -> faults.next();
        }

        void run() {
            List<KLine> bars = data.m5Bars;
            h.fake.price = bars.get(0).getClose();
            step(START);
            for (int i = 1; i < bars.size(); i++) {
                KLine bar = bars.get(i);
                long closeTime = bar.getOpenTime() + M5;
                store.clock = closeTime;
                if (open != null && open.getStopLoss() != null && bar.getLow().compareTo(open.getStopLoss()) <= 0) {
                    stop(bar);
                }
                if (closeTime % H4 == 0 && closeTime < END) {
                    h.fake.price = bar.getClose();
                    step(closeTime);
                }
                if (closeTime == END) h.fake.price = bar.getClose();
            }
            if (faults != null) {
                settle();
            } else if (open != null) {
                trades.executeClose(open);
                open = position();
            }
        }

        /** 5 分钟内先用最低价触发止损，成交价取止损价与开盘价中较低者（与回测相同） */
        private void stop(KLine bar) {
            BigDecimal fill = open.getStopLoss().min(bar.getOpen());
            h.fake.price = fill;
            long id = open.getId();
            boolean triggered = checker.checkStops(open, fill, bar.getLow());
            if (faults != null) {
                // 止损单没成交或结果未知时继续处理，直到这笔持仓平掉
                for (int round = 0; round < 40; round++) {
                    Position now = position();
                    if (now == null || now.getId() != id) break;
                    finishWorking();
                    h.ageOrders();
                    poll();
                    now = position();
                    if (now != null && now.getId() == id) {
                        now.setStopTriggerPrice(bar.getLow());
                        trades.executeStopLossClose(now);
                    }
                }
            }
            open = position();
            if (triggered && (open == null || open.getId() != id)) stops++;
        }

        private void step(long closeTime) {
            store.clock = closeTime;
            h.fake.marginBalance = equity();
            h.fake.availableBalance = h.fake.marginBalance;
            if (faults != null && faults.random.nextInt(100) < 5) {
                faults.outages++;
                h.fake.lookupFails = true;
                processor.process(strategy, closeTime);
                poll();
                h.fake.lookupFails = false;
            }
            processor.process(strategy, closeTime);
            if (faults != null) settle(closeTime);
            open = position();
        }

        private void settle(long closeTime) {
            long latestBar = closeTime - H4;
            for (int round = 0; round < 40; round++) {
                TargetState state = state();
                if (state != null && state.getPendingOrderId() == null && !Boolean.TRUE.equals(state.getCloseExtra())
                        && state.getLastBarTime() != null && state.getLastBarTime() >= latestBar && submitted() == 0) {
                    assertThreeWay("K 线 " + latestBar);
                    checks++;
                    return;
                }
                settle();
                processor.process(strategy, closeTime);
            }
            fail("40 轮后仍未收敛: " + state());
        }

        private void settle() {
            finishWorking();
            if (submitted() > 0) h.ageOrders();
            h.clearBackoff();
            poll();
        }

        private void finishWorking() {
            for (FakeBinance.FakeOrder order : h.fake.orders) {
                if (order.status.equals("NEW") || order.status.equals("PARTIALLY_FILLED")) {
                    double done = order.executed.doubleValue() / order.quantity.doubleValue();
                    h.fake.finish(order.clientOrderId, faults.random.nextBoolean() ? "FILLED" : "CANCELED",
                            faults.random.nextBoolean() ? 1.0 : done);
                }
            }
        }

        private void poll() {
            h.bean(FuturesOrderFillTask.class).pollSubmittedFuturesOrders();
        }

        private int submitted() {
            return h.jdbc.queryForObject("SELECT COUNT(*) FROM trd_order WHERE status = 'SUBMITTED'", Integer.class);
        }

        private TargetState state() {
            return h.bean(TargetStateMapper.class).selectById(SLOW);
        }

        private Position position() {
            return h.bean(PositionMapper.class).selectList(new com.baomidou.mybatisplus.core.conditions.query
                            .LambdaQueryWrapper<Position>().eq(Position::getStatus, PositionStatus.OPEN))
                    .stream().findFirst().orElse(null);
        }

        private BigDecimal equity() {
            BigDecimal equity = CAPITAL.add(h.jdbc.queryForObject(
                    "SELECT COALESCE(SUM(realized_pnl), 0) FROM trd_position", BigDecimal.class));
            Position position = position();
            if (position != null) {
                equity = equity.add(h.fake.price.subtract(position.getEntryPrice()).multiply(position.getQuantity()));
            }
            return equity;
        }

        /** 交易所净成交量、本地持仓数量、已执行档数三处一致 */
        void assertThreeWay(String where) {
            Position position = position();
            BigDecimal local = position == null ? BigDecimal.ZERO : position.getQuantity();
            assertEquals(0, h.fake.longQty().compareTo(local), where + " 交易所 " + h.fake.longQty() + " 本地 " + local);
            TargetState state = state();
            if (state.getExecutedLevel() == 0) {
                assertEquals(0, local.signum(), where + " 档数 0 但有持仓 " + local);
            }
            assertNull(state.getPendingOrderId(), where);
        }

        List<TargetRebalance> rows() {
            return h.bean(TargetRebalanceMapper.class).selectList(null).stream()
                    .sorted(Comparator.comparing(TargetRebalance::getBarTime)).toList();
        }

        @Override
        public void close() {
            h.close();
        }
    }
}
