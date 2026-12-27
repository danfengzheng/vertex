package com.vertex.service.strategy.backtest;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.vertex.api.trading.ITradeExecutionListener;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.strategy.TargetRebalance;
import com.vertex.model.entity.strategy.TargetState;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.client.BinanceFuturesClient;
import com.vertex.service.order.client.BinanceTradeClient;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.mapper.TargetRebalanceMapper;
import com.vertex.service.order.mapper.TargetStateMapper;
import com.vertex.service.order.notify.CompositeTradeNotifier;
import com.vertex.service.order.service.TradeExecutionListenerImpl;
import com.vertex.service.order.service.impl.*;
import com.vertex.service.order.support.InMemoryDb;
import com.vertex.service.order.task.StopLossChecker;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.mapper.TargetStateRefMapper;
import com.vertex.service.strategy.target.ChannelTargetCalculator;
import com.vertex.service.strategy.target.TargetAlerts;
import com.vertex.service.strategy.target.TargetStrategyProcessor;
import com.vertex.model.vo.strategy.TargetBacktestResultVO;
import com.vertex.model.vo.strategy.TargetBacktestResultVO.RebalanceRecord;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 历史回放（数据目录由环境变量 V015_DATA 指定，未设置时跳过）。
 * <p>
 * 从 2024-01-01 起逐 5 分钟推进，全部走真实组件：策略侧 {@link TargetStrategyProcessor} →
 * {@link TradeExecutionListenerImpl} → {@link TradeExecutionService} → {@link TargetPositionService} →
 * {@link PositionManagementService}；止损由现有 {@link StopLossChecker} 按 5 分钟最低价触发。
 * 每根 5 分钟 K 线内先检查止损，再在 4h 收盘时调仓，与 {@code TargetBacktestService} 的顺序一致。
 * 核对每次调仓的 K 线时间、调仓前后档数完全一致，止损次数一致；收益差异按来源拆开说明。
 * </p>
 */
class TargetPaperReplayTest {

    private static final long M5 = KLineInterval.M5.getMillis();
    private static final long H4 = KLineInterval.H4.getMillis();
    private static final long START = 1704067200000L;   // 2024-01-01T00:00Z
    private static final long END = 1797984000000L;     // 2026-12-23T00:00Z（不含）
    private static final BigDecimal CAPITAL = new BigDecimal("10000");
    private static final BigDecimal RATIO = new BigDecimal("0.26");
    private static final BigDecimal FEE = new BigDecimal("0.0005");
    private static final BigDecimal SLIPPAGE = new BigDecimal("0.0002");
    private static final BigDecimal NO_SLIPPAGE = BigDecimal.ZERO;

    private static Data data;

    @BeforeAll
    static void loadData() throws IOException {
        String dir = System.getenv("V015_DATA");
        Assumptions.assumeTrue(dir != null && !dir.isBlank(), "未设置 V015_DATA，跳过历史回放");
        Assumptions.assumeTrue(Files.exists(Paths.get(dir, "h4.csv")), "V015_DATA 下没有 h4.csv，跳过历史回放");
        data = Data.load(Paths.get(dir));
        for (Class<?> type : List.of(Position.class, Order.class, TargetState.class, TargetRebalance.class, Strategy.class)) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), type);
        }
    }

    @ParameterizedTest(name = "止损 {0}")
    @ValueSource(strings = {"0", "0.08"})
    void paperReplayMatchesBacktestRebalancesAndStopCount(String stop) {
        BigDecimal stopRatio = new BigDecimal(stop);
        // 线上回测配置（合约价、资金费、滑点）与去掉各项成本后的对照，用来拆开收益差异
        TargetBacktestResultVO reference = reference(stopRatio, SLIPPAGE, true, true);
        TargetBacktestResultVO spotNoCost = reference(stopRatio, NO_SLIPPAGE, false, false);
        TargetBacktestResultVO futuresNoCost = reference(stopRatio, NO_SLIPPAGE, true, false);
        TargetBacktestResultVO futuresFunding = reference(stopRatio, NO_SLIPPAGE, true, true);
        TargetBacktestResultVO spotSlippage = reference(stopRatio, SLIPPAGE, false, false);
        Replay replay = new Replay(stopRatio);
        replay.run();

        List<String> expected = rebalances(reference);
        List<String> actual = replay.rebalances();
        assertEquals(expected.size(), actual.size(), "调仓次数不同（第 1 处不同见差异）");
        for (int i = 0; i < Math.min(expected.size(), actual.size()); i++) {
            int index = i;
            assertEquals(expected.get(index), actual.get(index), () -> "第 " + (index + 1) + " 次调仓不一致");
        }

        long spotStops = spotNoCost.getRebalances().stream().filter(r -> "STOP_LOSS".equals(r.getReason())).count();
        System.out.println("V015_REPLAY stop=" + stop
                + " rebalances=" + actual.size()
                + " replayStops=" + replay.stops
                + " backtestStops(futures)=" + reference.getStopLossCount()
                + " backtestStops(spot)=" + spotStops
                + " replayEquity=" + replay.finalEquity().setScale(2, RoundingMode.HALF_UP)
                + " filled5mBars=" + data.filledBars);
        System.out.println("V015_REPLAY_EQUITY stop=" + stop
                + " spot=" + spotNoCost.getFinalCapital()
                + " spot+slippage=" + spotSlippage.getFinalCapital()
                + " futures=" + futuresNoCost.getFinalCapital()
                + " futures+funding=" + futuresFunding.getFinalCapital()
                + " futures+funding+slippage=" + reference.getFinalCapital()
                + " replay=" + replay.finalEquity().setScale(2, RoundingMode.HALF_UP));
        // 止损次数：与同价格的回测（现货、无滑点）比较，回放的成交价与它一致；
        // 与线上回测配置的差异单独打印，供报告说明
        assertEquals(spotNoCost.getStopLossCount().longValue(), replay.stops, "止损次数与同价格回测不一致");
        assertEquals(expected.size(), reference.getRebalanceCount(), "回测的调仓次数应等于 INITIAL + REBALANCE 记录数");
        // 同价格下，模拟盘账本应重现回测的最终权益（差异只来自数量保留 10 位小数）
        assertTrue(replay.finalEquity().subtract(spotNoCost.getFinalCapital()).abs()
                        .compareTo(new BigDecimal("1")) < 0,
                "回放最终权益 " + replay.finalEquity() + " 与同价格回测 " + spotNoCost.getFinalCapital() + " 相差过大");
    }

    private static List<String> rebalances(TargetBacktestResultVO result) {
        List<String> list = new ArrayList<>();
        for (RebalanceRecord r : result.getRebalances()) {
            if ("INITIAL".equals(r.getReason()) || "REBALANCE".equals(r.getReason())) {
                list.add(r.getTime() + ":" + r.getFromLevel() + "->" + r.getToLevel());
            }
        }
        return list;
    }

    /** TargetBacktestService 慢腿单独回测：按需要切换价格来源、资金费和滑点 */
    private static TargetBacktestResultVO reference(BigDecimal stopRatio, BigDecimal slippage,
                                                    boolean futuresPrice, boolean funding) {
        TargetBacktestService service = new TargetBacktestService(null, null, null);
        // 与 loadMarketData 一致：第一根是起始前那一根，只用来取起始价格，不参与逐根模拟
        List<KLine> bars = data.m5Bars.subList(1, data.m5Bars.size());
        return service.simulateSlow(bars, data.m5Bars.get(0), data.targetsByCloseTime,
                futuresPrice ? data.futuresCloses : Map.of(),
                funding ? data.funding : new TreeMap<>(),
                new TargetBacktestService.SlowParams(START, END, RATIO, 2, FEE, slippage, stopRatio, CAPITAL),
                futuresPrice ? "FUTURES" : "SPOT");
    }

    // ─── 回放 ─────────────────────────────────────────────────────

    /** 真实的策略侧 + 订单侧组件，数据库和行情用内存替身 */
    private static final class Replay {
        final InMemoryDb db = new InMemoryDb();
        final StrategyRefMapper strategies = mock(StrategyRefMapper.class);
        final PositionMapper positions = db.mapper(PositionMapper.class, Position.class);
        final OrderMapper orders = db.mapper(OrderMapper.class, Order.class);
        final TargetStateMapper states = db.mapper(TargetStateMapper.class, TargetState.class);
        final TargetRebalanceMapper rebalances = db.mapper(TargetRebalanceMapper.class, TargetRebalance.class);
        final TargetStateRefMapper stateRefs = db.mapper(TargetStateRefMapper.class, TargetState.class);
        final ClockStore store = new ClockStore();
        final AtomicReference<BigDecimal> price = new AtomicReference<>();
        final PaperTradingService paper = spy(new PaperTradingService(store));
        final ExchangeAccountServiceImpl accounts = mock(ExchangeAccountServiceImpl.class);
        final Strategy strategy = new Strategy();
        final PositionManagementService positionManagement;
        final TargetStrategyProcessor processor;
        final TradeExecutionService trades;
        final StopLossChecker checker;
        long stops;

        Replay(BigDecimal stopRatio) {
            store.h4.addAll(data.h4);
            doAnswer(invocation -> price.get()).when(paper).getCurrentPrice(any(), any());
            ExchangeAccount account = new ExchangeAccount();
            account.setMarketType(MarketType.USDM);
            when(accounts.getAccountEntity(3L)).thenReturn(account);

            strategy.setId(7L);
            strategy.setName("replay");
            strategy.setExchange("binance");
            strategy.setSymbol("ETHUSDT");
            strategy.setInterval(KLineInterval.H4);
            strategy.setStrategyType(StrategyType.TARGET);
            strategy.setIndicatorConfigs("[]");
            strategy.setEnabled(1);
            strategy.setAutoTrade(1);
            strategy.setTradeMode(TradeMode.AUTO);
            strategy.setExecutionMode(ExecutionMode.PAPER);
            strategy.setAccountId(3L);
            strategy.setPositionSizing(PositionSizing.PERCENT);
            strategy.setPositionRatio(RATIO);
            strategy.setInitialCapital(CAPITAL);
            strategy.setStopLossPct(stopRatio.signum() > 0 ? stopRatio.multiply(new BigDecimal("100")) : BigDecimal.ZERO);
            strategy.setFeeRate(FEE);
            strategy.setLeverage(2);
            when(strategies.selectById(7L)).thenReturn(strategy);

            positionManagement = new PositionManagementService(positions, orders, strategies);
            BinanceFuturesClient futures = mock(BinanceFuturesClient.class);
            TradeFeeService tradeFeeService = new TradeFeeService(strategies, accounts, futures);
            trades = new TradeExecutionService(orders, strategies, accounts, paper, positionManagement,
                    tradeFeeService,
                    new OrderSettlementService(orders, positionManagement, tradeFeeService, strategies),
                    new FuturesCloseService(futures, positions, mock(CompositeTradeNotifier.class)),
                    mock(BinanceTradeClient.class), futures, mock(CompositeTradeNotifier.class),
                    new TradingProperties(), store);
            TargetRebalanceTransaction transaction = new TargetRebalanceTransaction(strategies, positions, orders,
                    states, rebalances, positionManagement, paper, accounts);
            ReflectionTestUtils.setField(trades, "targetPositionService",
                    new TargetPositionService(strategies, positionManagement, transaction, null,
                            new com.vertex.service.order.config.TradingProperties(), mock(CompositeTradeNotifier.class)));
            checker = new StopLossChecker(positionManagement, trades, strategies, new TradingProperties());

            processor = new TargetStrategyProcessor(store, List.of(), stateRefs, mock(StrategyMapper.class),
                    new TargetAlerts());
            ReflectionTestUtils.setField(processor, "tradeExecutionListener",
                    (ITradeExecutionListener) new TradeExecutionListenerImpl(trades));
        }

        void run() {
            List<KLine> bars = data.m5Bars;
            // 起始时刻：用起始前一根 5 分钟收盘价，按起始时已收盘的 4h 档数建仓（对应回测的 INITIAL）
            KLine previous = bars.get(0);
            price.set(previous.getClose());
            store.clock = START;
            processor.process(strategy, START);

            for (int i = 1; i < bars.size(); i++) {
                KLine bar = bars.get(i);
                long closeTime = bar.getOpenTime() + M5;
                store.clock = closeTime;
                Position open = openPosition();
                if (open != null && open.getStopLoss() != null
                        && bar.getLow().compareTo(open.getStopLoss()) <= 0) {
                    // 5 分钟内先用最低价触发止损；成交价取止损价与开盘价中较低者（与回测相同）
                    BigDecimal fill = open.getStopLoss().min(bar.getOpen());
                    price.set(fill);
                    if (checker.checkStops(open, fill, bar.getLow())) {
                        stops++;
                    }
                }
                if (closeTime % H4 == 0 && closeTime < END) {
                    // 4h 收盘调仓（最后一根收盘不调仓，对应回测的结束平仓）
                    price.set(bar.getClose());
                    processor.process(strategy, closeTime);
                }
                if (closeTime == END) {
                    price.set(bar.getClose());
                }
            }
            Position open = openPosition();
            if (open != null) {
                trades.executeClose(open);   // 结束平仓，对应回测的 END_OF_BACKTEST
            }
        }

        Position openPosition() {
            return positionManagement.findOpenPosition(7L, 3L, "binance", "ETHUSDT");
        }

        List<String> rebalances() {
            List<TargetRebalance> rows = new ArrayList<>(db.rows(TargetRebalance.class));
            rows.sort(Comparator.comparing(TargetRebalance::getBarTime));
            List<String> list = new ArrayList<>();
            for (TargetRebalance row : rows) {
                list.add((row.getBarTime() + H4) + ":" + row.getFromLevel() + "->" + row.getToLevel());
            }
            return list;
        }

        BigDecimal finalEquity() {
            BigDecimal realized = positionManagement.getTotalRealizedPnl(7L, 3L);
            BigDecimal equity = CAPITAL.add(realized == null ? BigDecimal.ZERO : realized);
            for (Position position : db.rows(Position.class)) {
                if (position.getStatus() == PositionStatus.OPEN && position.getRealizedPnl() != null) {
                    equity = equity.add(position.getRealizedPnl());
                }
            }
            return equity;
        }
    }

    /** 按回放时钟提供 K 线：只返回开盘时间不晚于当前时钟的 K 线（最新一根可能还没收盘） */
    static final class ClockStore implements KLineStore {
        volatile long clock = Long.MAX_VALUE;
        final List<KLine> h4 = new ArrayList<>();

        @Override
        public List<KLine> query(String exchange, String symbol, KLineInterval interval,
                                 Long startTime, Long endTime, int limit, boolean ascending) {
            if (interval != KLineInterval.H4) {
                return List.of();
            }
            List<KLine> result = new ArrayList<>();
            for (KLine k : h4) {
                long t = k.getOpenTime();
                if (t > clock) {
                    break;
                }
                if (startTime != null && t < startTime) {
                    continue;
                }
                if (endTime != null && t > endTime) {
                    continue;
                }
                result.add(k);
            }
            if (!ascending) {
                Collections.reverse(result);
            }
            if (limit < result.size()) {
                result = new ArrayList<>(result.subList(ascending ? result.size() - limit : 0,
                        ascending ? result.size() : limit));
            }
            return result;
        }

        @Override
        public void save(KLine kline) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void saveBatch(List<KLine> klines) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<KLine> saveBatchFillingGapsOnly(List<KLine> klines) {
            throw new UnsupportedOperationException();
        }

        @Override
        public KLine getLatest(String exchange, String symbol, KLineInterval interval) {
            List<KLine> list = query(exchange, symbol, interval, null, null, 1, false);
            return list.isEmpty() ? null : list.get(0);
        }
    }

    // ─── 数据 ─────────────────────────────────────────────────────

    static final class M5Bar {
        final long openTime;
        final BigDecimal open;
        final BigDecimal low;
        final BigDecimal close;
        final BigDecimal futuresClose;

        M5Bar(String[] p) {
            openTime = Long.parseLong(p[0]);
            open = new BigDecimal(p[1]);
            low = new BigDecimal(p[3]);
            close = new BigDecimal(p[4]);
            futuresClose = p.length > 5 ? new BigDecimal(p[5]) : null;
        }
    }

    static final class Data {
        List<KLine> m5Bars = new ArrayList<>();
        final List<KLine> h4 = new ArrayList<>();
        int filledBars;
        final NavigableMap<Long, Integer> targetsByCloseTime = new TreeMap<>();
        final Map<Long, BigDecimal> futuresCloses = new HashMap<>();
        final TreeMap<Long, BigDecimal> funding = new TreeMap<>();

        static Data load(Path dir) throws IOException {
            Data data = new Data();
            try (BufferedReader reader = Files.newBufferedReader(dir.resolve("h4.csv"))) {
                reader.readLine();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) {
                        continue;
                    }
                    String[] p = line.split(",");
                    long openTime = Long.parseLong(p[0]);
                    // 只保留在 END 前已经收盘的 4h K 线（与 TargetBacktestService.loadMarketData 相同）
                    if (openTime >= END || openTime + H4 > END) {
                        continue;
                    }
                    data.h4.add(KLine.builder().exchange("binance").symbol("ETHUSDT").interval(KLineInterval.H4)
                            .openTime(openTime).closeTime(openTime + H4 - 1)
                            .open(new BigDecimal(p[1])).high(new BigDecimal(p[2]))
                            .low(new BigDecimal(p[3])).close(new BigDecimal(p[4]))
                            .volume(BigDecimal.ONE).closed(true).build());
                }
            }
            ChannelTargetCalculator.SeriesResult series = ChannelTargetCalculator.calculateSeries(data.h4);
            assertTrue(series.valid(), series.reason());
            for (int i = 0; i < data.h4.size(); i++) {
                data.targetsByCloseTime.put(data.h4.get(i).getOpenTime() + H4, series.targets()[i]);
            }

            long first = START - M5;
            try (BufferedReader reader = Files.newBufferedReader(dir.resolve("m5.csv"))) {
                reader.readLine();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) {
                        continue;
                    }
                    String[] p = line.split(",");
                    M5Bar bar = new M5Bar(p);
                    if (bar.openTime < first || bar.openTime >= END) {
                        continue;
                    }
                    data.m5Bars.add(KLine.builder().exchange("binance").symbol("ETHUSDT").interval(KLineInterval.M5)
                            .openTime(bar.openTime).closeTime(bar.openTime + M5 - 1)
                            .open(bar.open).high(new BigDecimal(p[2])).low(bar.low).close(bar.close)
                            .volume(BigDecimal.ONE).closed(true).build());
                    // 与 BacktestFuturesData.load 一致：合约价从起始前那一根开始取（起始建仓用它）
                    if (bar.futuresClose != null) {
                        data.futuresCloses.put(bar.openTime, bar.futuresClose);
                    }
                }
            }
            try (BufferedReader reader = Files.newBufferedReader(dir.resolve("funding.csv"))) {
                reader.readLine();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) {
                        continue;
                    }
                    String[] p = line.split(",");
                    long time = Long.parseLong(p[0]);
                    if (time >= START - M5 && time <= END + M5) {
                        data.funding.put(time, new BigDecimal(p[1]));
                    }
                }
            }
            assertFalse(data.m5Bars.isEmpty());
            assertEquals(first, data.m5Bars.get(0).getOpenTime(), "需要起始前一根 5 分钟 K 线");
            // 与 TargetBacktestService.loadMarketData 相同：区间内不超过 72 根的 5 分钟缺口用上一根收盘价补齐
            TargetBacktestService.ValidatedM5 validated =
                    TargetBacktestService.normalizeAndFillM5(data.m5Bars, "binance", "ETHUSDT");
            data.m5Bars = validated.bars();
            data.filledBars = validated.filledBars();
            return data;
        }
    }
}
