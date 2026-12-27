package com.vertex.service.order.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.vertex.api.trading.TargetBarLevel;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.strategy.TargetRebalance;
import com.vertex.model.entity.strategy.TargetState;
import com.vertex.model.entity.quote.KLineInterval;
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
import com.vertex.service.order.support.InMemoryDb;
import com.vertex.service.quote.store.KLineStore;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * TARGET 调仓测试的内存替身：Mapper 接到内存表，持仓管理和调仓都用真实的服务类。
 */
final class TargetTestFixture {

    static final long H4 = KLineInterval.H4.getMillis();
    static final long STRATEGY_ID = 7L;
    static final long ACCOUNT_ID = 3L;
    static final long BAR = 1_700_000_000_000L / H4 * H4;

    final InMemoryDb db = new InMemoryDb();
    final StrategyRefMapper strategies = mock(StrategyRefMapper.class);
    final PositionMapper positions = db.mapper(PositionMapper.class, Position.class);
    final OrderMapper orders = db.mapper(OrderMapper.class, Order.class);
    final TargetStateMapper states = db.mapper(TargetStateMapper.class, TargetState.class);
    final TargetRebalanceMapper rebalances = db.mapper(TargetRebalanceMapper.class, TargetRebalance.class);
    /** 当前价，null 表示取不到价格 */
    final AtomicReference<BigDecimal> price = new AtomicReference<>(new BigDecimal("3000"));
    final PaperTradingService paper = spy(new PaperTradingService(mock(KLineStore.class)));
    final ExchangeAccountServiceImpl accounts = mock(ExchangeAccountServiceImpl.class);
    final BinanceFuturesClient futures = mock(BinanceFuturesClient.class);
    final CompositeTradeNotifier notifier = mock(CompositeTradeNotifier.class);
    final Strategy strategy = targetStrategy();
    /** 是否给调仓事务套上事务模拟，默认与线上一致 */
    boolean transactional = true;

    final PositionManagementService positionManagement =
            new PositionManagementService(positions, orders, strategies);
    TargetRebalanceTransaction transaction;
    TargetPositionService service;
    TradeExecutionService trades;

    TargetTestFixture() {
        doAnswer(invocation -> price.get()).when(paper).getCurrentPrice(any(), any());
        ExchangeAccount account = new ExchangeAccount();
        account.setMarketType(MarketType.USDM);
        when(accounts.getAccountEntity(ACCOUNT_ID)).thenReturn(account);
        when(strategies.selectById(STRATEGY_ID)).thenReturn(strategy);
        // 重新创建服务等价于进程重启：内存表（数据库）保留
        restart();
    }

    static void initTables() {
        for (Class<?> type : List.of(Position.class, Order.class, TargetState.class, TargetRebalance.class, Strategy.class)) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), type);
        }
    }

    /**
     * 重新创建服务，等价于进程重启：内存表（数据库）保留。
     * transactional=true 时给 {@link TargetRebalanceTransaction#apply} 套上事务模拟
     * （失败回滚到快照），与线上 @Transactional 的效果一致；false 用于验证没有事务时的最坏情况。
     */
    void restart() {
        transaction = new TargetRebalanceTransaction(strategies, positions, orders, states, rebalances,
                positionManagement, paper, accounts);
        if (transactional) {
            TargetRebalanceTransaction real = transaction;
            transaction = mock(TargetRebalanceTransaction.class,
                    withSettings().spiedInstance(real).defaultAnswer(CALLS_REAL_METHODS));
            try {
                doAnswer(invocation -> {
                    db.snapshot();
                    try {
                        Object result = invocation.callRealMethod();
                        db.commit();
                        return result;
                    } catch (Throwable failure) {
                        db.rollback();
                        throw failure;
                    }
                }).when(transaction).apply(any(), any());
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
        }
        service = new TargetPositionService(strategies, positionManagement, transaction, null, new TradingProperties(), notifier);
        TradeFeeService tradeFeeService = new TradeFeeService(strategies, accounts, futures);
        trades = new TradeExecutionService(orders, strategies, accounts, paper, positionManagement,
                tradeFeeService,
                new OrderSettlementService(orders, positionManagement, tradeFeeService, strategies),
                new FuturesCloseService(futures, positions, notifier) {
                    @Override
                    void sleep(long millis) {
                    }
                },
                mock(BinanceTradeClient.class), futures, notifier, new TradingProperties(), mock(KLineStore.class));
        ReflectionTestUtils.setField(trades, "targetPositionService", service);
    }

    /** 让指定的 Mapper 调用（实体简名:方法名）失败一次 */
    void failOnce(String step) {
        java.util.concurrent.atomic.AtomicBoolean failed = new java.util.concurrent.atomic.AtomicBoolean();
        db.beforeCall((type, method) -> {
            if (!failed.get() && (type.getSimpleName() + ":" + method).equals(step)) {
                failed.set(true);
                throw new RuntimeException("database down at " + step);
            }
        });
    }

    /** 与 TradeExecutionService 内部相同的持仓锁 */
    ReentrantLock lock(Long positionId) {
        return trades.positionCloseLock(positionId);
    }

    /** 不经过 TradeExecutionService，直接调用调仓服务（调用方视为已持有策略锁） */
    void process(TargetBarLevel... levels) {
        service.process(strategy, List.of(levels), trades::positionCloseLock);
    }

    List<Position> positions() {
        return db.rows(Position.class);
    }

    List<Order> orders() {
        return db.rows(Order.class);
    }

    TargetState state() {
        List<TargetState> rows = db.rows(TargetState.class);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<TargetRebalance> rebalances() {
        return db.rows(TargetRebalance.class);
    }

    static Strategy targetStrategy() {
        Strategy strategy = new Strategy();
        strategy.setId(STRATEGY_ID);
        strategy.setName("slow-leg");
        strategy.setExchange("binance");
        strategy.setSymbol("ETHUSDT");
        strategy.setInterval(KLineInterval.H4);
        strategy.setStrategyType(StrategyType.TARGET);
        strategy.setIndicatorConfigs("[]");
        strategy.setEnabled(1);
        strategy.setAutoTrade(1);
        strategy.setTradeMode(TradeMode.AUTO);
        strategy.setExecutionMode(ExecutionMode.PAPER);
        strategy.setAccountId(ACCOUNT_ID);
        strategy.setPositionSizing(PositionSizing.PERCENT);
        strategy.setPositionRatio(new BigDecimal("0.26"));
        strategy.setInitialCapital(new BigDecimal("10000"));
        strategy.setStopLossPct(new BigDecimal("8"));
        strategy.setFeeRate(new BigDecimal("0.0005"));
        strategy.setLeverage(2);
        strategy.setMarginType(MarginType.ISOLATED);
        return strategy;
    }

    /** 与回测相同的数量公式，测试里独立写一遍用来核对 */
    static BigDecimal qty(BigDecimal equity, int level, BigDecimal price) {
        java.math.MathContext mc = java.math.MathContext.DECIMAL128;
        return equity.multiply(new BigDecimal("0.26")).multiply(BigDecimal.valueOf(2))
                .multiply(new BigDecimal("0.98")).multiply(new BigDecimal("0.9995"))
                .multiply(BigDecimal.valueOf(level)).divide(new BigDecimal("4"), mc).divide(price, mc);
    }

    /** 订单数量列的小数位，向下截断（与 TargetRebalanceTransaction.trade 一致） */
    static BigDecimal orderQuantity(BigDecimal quantity) {
        return quantity.setScale(10, RoundingMode.DOWN);
    }

    /** 成交额 × 0.0005，保留 10 位（与 PaperTradingService.simulateFill 一致） */
    static BigDecimal fee(BigDecimal quantity, BigDecimal price) {
        return quantity.multiply(price).multiply(new BigDecimal("0.0005")).setScale(10, RoundingMode.HALF_UP);
    }
}
