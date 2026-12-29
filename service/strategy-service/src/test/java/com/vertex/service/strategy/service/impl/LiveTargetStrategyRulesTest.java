package com.vertex.service.strategy.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.vertex.api.trading.IExchangeAccountService;
import com.vertex.api.trading.IPositionService;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.strategy.StrategyUpdateDTO;
import com.vertex.model.entity.strategy.CapitalBase;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.support.LiveHarness;
import com.vertex.service.strategy.config.TargetLiveProperties;
import com.vertex.service.strategy.mapper.*;
import com.vertex.service.strategy.service.StrategyDataWarmupService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 实盘 TARGET 的开关与各项校验：真实 mapper + H2 + 真实账户服务（经假币安） */
class LiveTargetStrategyRulesTest {

    private LiveHarness h;
    private StrategyMapper strategies;
    private TargetLiveProperties live;
    private StrategyServiceImpl service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        h = new LiveHarness();
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(h.dataSource);
        MybatisConfiguration configuration = new MybatisConfiguration();
        factory.setConfiguration(configuration);
        SqlSessionTemplate template = new SqlSessionTemplate(factory.getObject());
        for (Class<?> mapper : List.of(StrategyMapper.class, TargetStateRefMapper.class,
                TargetRebalanceRefMapper.class, OrderRefMapper.class)) {
            template.getConfiguration().addMapper(mapper);
        }
        strategies = template.getMapper(StrategyMapper.class);

        ObjectProvider<IPositionService> positions = mock(ObjectProvider.class);
        when(positions.getIfAvailable()).thenReturn(h.bean(IPositionService.class));
        ObjectProvider<IExchangeAccountService> accounts = mock(ObjectProvider.class);
        when(accounts.getIfAvailable()).thenReturn(h.bean(IExchangeAccountService.class));
        live = new TargetLiveProperties();
        live.setTargetLiveEnabled(true);
        service = new StrategyServiceImpl(strategies, List.of(), mock(StrategyDataWarmupService.class), positions,
                accounts, live, template.getMapper(TargetStateRefMapper.class),
                template.getMapper(TargetRebalanceRefMapper.class), template.getMapper(OrderRefMapper.class));
    }

    @AfterEach
    void tearDown() {
        h.close();
    }

    private Strategy target(long id, boolean enabled) {
        Strategy s = LiveHarness.liveTarget(id);
        s.setEnabled(enabled ? 1 : 0);
        s.setAutoTrade(0);
        return h.insert(s);
    }

    private Strategy signal(long id, boolean enabled) {
        Strategy s = LiveHarness.liveTarget(id);
        s.setName("fast-" + id);
        s.setStrategyType(StrategyType.SIGNAL);
        s.setEnabled(enabled ? 1 : 0);
        s.setAutoTrade(0);
        return h.insert(s);
    }

    private static StrategyUpdateDTO update(long id) {
        StrategyUpdateDTO dto = new StrategyUpdateDTO();
        dto.setId(id);
        return dto;
    }

    private Strategy stored(long id) {
        return strategies.selectById(id);
    }

    private static String message(org.junit.jupiter.api.function.Executable action) {
        return assertThrows(BizException.class, action).getMessage();
    }

    @Test
    void switchOffRejectsUpdateEnableAndAutoTrade() {
        live.setTargetLiveEnabled(false);
        target(7, false);
        StrategyUpdateDTO dto = update(7);
        dto.setDescription("x");
        assertTrue(message(() -> service.update(dto)).contains("模拟盘"));
        assertTrue(message(() -> service.enable(7L)).contains("模拟盘"));
        assertTrue(message(() -> service.setAutoTrade(7L, 1)).contains("模拟盘"));
        assertEquals(0, stored(7).getEnabled());
        assertEquals(0, stored(7).getAutoTrade());
    }

    @Test
    void enableAndAutoTradeRequireHedgeModeAndAFreshQuery() {
        target(7, false);
        h.fake.hedge = false;
        assertTrue(message(() -> service.enable(7L)).contains("双向持仓"));
        assertTrue(message(() -> service.setAutoTrade(7L, 1)).contains("双向持仓"));
        h.fake.hedge = true;
        h.fake.modeQueryFails = true;
        // 查询失败与单向持仓分开提示，仍然拒绝启用
        String failed = message(() -> service.enable(7L));
        assertTrue(failed.contains("无法查询账户持仓模式") && failed.contains("API 密钥"), failed);
        assertTrue(!failed.contains("切换为双向持仓"), failed);
        assertEquals(0, stored(7).getEnabled());
        h.fake.modeQueryFails = false;
        service.enable(7L);
        service.setAutoTrade(7L, 1);
        assertEquals(1, stored(7).getAutoTrade());
        // 不走缓存：切回单向后立即拒绝
        h.fake.hedge = false;
        assertThrows(BizException.class, () -> service.setAutoTrade(7L, 1));
    }

    @Test
    void legsOnOneSymbolMustShareLeverageAndMarginModeBothWays() {
        Strategy fast = signal(8, true);
        fast.setLeverage(3);
        strategies.updateById(fast);
        target(7, false);
        assertTrue(message(() -> service.enable(7L)).contains("一致"));

        fast.setLeverage(2);
        fast.setMarginType(MarginType.CROSS);
        strategies.updateById(fast);
        assertTrue(message(() -> service.enable(7L)).contains("一致"));

        fast.setMarginType(MarginType.ISOLATED);
        strategies.updateById(fast);
        service.enable(7L);

        // 反过来：有启用的实盘 TARGET 时，改或启用 SIGNAL 也要一致
        StrategyUpdateDTO leverage = update(8);
        leverage.setLeverage(5);
        assertTrue(message(() -> service.update(leverage)).contains("一致"));
        assertEquals(2, stored(8).getLeverage());
        Strategy other = signal(9, false);
        other.setLeverage(5);
        strategies.updateById(other);
        assertThrows(BizException.class, () -> service.enable(9L));
        assertThrows(BizException.class, () -> service.setAutoTrade(9L, 1));
    }

    @Test
    void updatingAnEnabledLiveTargetCannotBypassEnableChecks() {
        signal(8, true);
        target(7, false);
        service.enable(7L);
        StrategyUpdateDTO leverage = update(7);
        leverage.setLeverage(4);
        assertTrue(message(() -> service.update(leverage)).contains("一致"));
        h.fake.hedge = false;
        StrategyUpdateDTO any = update(7);
        any.setDescription("x");
        assertTrue(message(() -> service.update(any)).contains("双向持仓"));
        assertEquals(2, stored(7).getLeverage());
    }

    private void openPosition(long strategyId) {
        Position position = new Position();
        position.setStrategyId(strategyId);
        position.setAccountId(LiveHarness.ACCOUNT_ID);
        position.setExchange("binance");
        position.setSymbol("ETHUSDT");
        position.setSide(PositionSide.LONG);
        position.setQuantity(BigDecimal.ONE);
        position.setEntryPrice(BigDecimal.TEN);
        position.setStatus(PositionStatus.OPEN);
        position.setTradeMode(ExecutionMode.LIVE);
        h.bean(PositionMapper.class).insert(position);
    }

    private void submittedOrder(long strategyId) {
        Order order = new Order();
        order.setStrategyId(strategyId);
        order.setAccountId(LiveHarness.ACCOUNT_ID);
        order.setExchange("binance");
        order.setSymbol("ETHUSDT");
        order.setSide(OrderSide.BUY);
        order.setOrderType(OrderType.MARKET);
        order.setQuantity(BigDecimal.ONE);
        order.setStatus(OrderStatus.SUBMITTED);
        order.setTradeMode(ExecutionMode.LIVE);
        h.bean(OrderMapper.class).insert(order);
    }

    private void assertLockedIdentity(long id) {
        assertThrows(BizException.class, () -> service.delete(id));
        StrategyUpdateDTO symbol = update(id);
        symbol.setSymbol("BTCUSDT");
        assertThrows(BizException.class, () -> service.update(symbol));
        StrategyUpdateDTO account = update(id);
        account.setAccountId(99L);
        assertThrows(BizException.class, () -> service.update(account));
        StrategyUpdateDTO type = update(id);
        type.setStrategyType(StrategyType.SIGNAL);
        assertThrows(BizException.class, () -> service.update(type));
        assertNotNull(stored(id));
    }

    @Test
    void targetWithPositionCannotBeDeletedOrRepointed() {
        target(7, false);
        openPosition(7);
        assertLockedIdentity(7);
    }

    @Test
    void targetWithUnconfirmedOrderCannotBeDeletedOrRepointed() {
        target(7, false);
        submittedOrder(7);
        assertLockedIdentity(7);
    }

    @Test
    void signalDeletionKeepsItsOldBehaviour() {
        signal(8, false);
        openPosition(8);
        submittedOrder(8);
        service.delete(8L);
        assertNull(stored(8));
    }

    @Test
    void signalSymbolChangeIsNotBlockedByAnUnconfirmedOrder() {
        signal(8, false);
        submittedOrder(8);
        StrategyUpdateDTO symbol = update(8);
        symbol.setSymbol("BTCUSDT");
        service.update(symbol);
        assertEquals("BTCUSDT", stored(8).getSymbol());
    }

    @Test
    void unsetMarginModeEqualsIsolated() {
        Strategy fast = signal(8, true);
        h.jdbc.update("UPDATE stg_strategy SET leverage = 1, margin_type = NULL WHERE id = ?", fast.getId());
        target(7, false);
        h.jdbc.update("UPDATE stg_strategy SET leverage = 1, margin_type = 'ISOLATED' WHERE id = 7");
        service.enable(7L);
        assertEquals(1, stored(7).getEnabled());
    }

    @Test
    void targetWithAnyHistoryCannotSwitchBetweenPaperAndLive() {
        for (String history : List.of("state", "rebalance", "order")) {
            h.jdbc.update("DELETE FROM stg_strategy");
            h.jdbc.update("DELETE FROM stg_target_state");
            h.jdbc.update("DELETE FROM stg_target_rebalance");
            h.jdbc.update("DELETE FROM trd_order");
            target(7, false);
            switch (history) {
                case "state" -> h.jdbc.update("INSERT INTO stg_target_state (strategy_id) VALUES (7)");
                case "rebalance" -> h.jdbc.update("INSERT INTO stg_target_rebalance (id, strategy_id, bar_time, reason,"
                        + " from_level, target_level, to_level, status) VALUES (1, 7, 1, 'REBALANCE', 0, 1, 1, 'SUCCESS')");
                default -> {
                    submittedOrder(7);
                    h.jdbc.update("UPDATE trd_order SET status = 'FILLED'");
                }
            }
            StrategyUpdateDTO paper = update(7);
            paper.setExecutionMode(ExecutionMode.PAPER);
            assertTrue(message(() -> service.update(paper)).contains("复制"), history);
            assertEquals(ExecutionMode.LIVE, stored(7).getExecutionMode());
        }
    }

    @Test
    void copyOfALiveTargetIsPaperAndDisabled() {
        Strategy source = target(7, true);
        source.setCapitalBase(CapitalBase.EQUITY);
        strategies.updateById(source);
        Long id = service.copy(7L);
        Strategy copy = stored(id);
        assertEquals(ExecutionMode.PAPER, copy.getExecutionMode());
        assertEquals(0, copy.getEnabled());
        assertEquals(CapitalBase.EQUITY, copy.getCapitalBase());
    }

    // ─── 同账户同交易对的实盘策略冲突（含两个 SIGNAL） ─────────────

    /** 持仓模式查询是这项检查唯一会发给交易所的请求 */
    private void assertNoModeQuery() {
        assertTrue(h.fake.callsTo("/positionSide/dual").isEmpty());
    }

    private Strategy signal(long id, boolean enabled, java.util.function.Consumer<Strategy> change) {
        Strategy s = signal(id, enabled);
        change.accept(s);
        strategies.updateById(s);
        return s;
    }

    private void assertRejected(long id, String... parts) {
        for (org.junit.jupiter.api.function.Executable action : List.<org.junit.jupiter.api.function.Executable>of(
                () -> service.enable(id), () -> service.setAutoTrade(id, 1))) {
            String message = message(action);
            for (String part : parts) assertTrue(message.contains(part), message);
        }
        assertEquals(0, stored(id).getEnabled());
        assertEquals(0, stored(id).getAutoTrade());
    }

    @Test
    void signalsWithDifferentLeverageCannotBothRun() {
        signal(8, true);
        signal(9, false, s -> s.setLeverage(5));
        assertRejected(9, "fast-8", "杠杆 5", "杠杆 2", "一致");
    }

    @Test
    void signalsWithDifferentMarginModeCannotBothRun() {
        signal(8, true);
        signal(9, false, s -> s.setMarginType(MarginType.CROSS));
        assertRejected(9, "fast-8", "全仓", "逐仓");
    }

    @Test
    void twoSignalsNeedAHedgeModeAccount() {
        signal(8, true);
        signal(9, false);
        h.fake.hedge = false;
        assertRejected(9, "fast-8", "双向持仓");
        h.fake.hedge = true;
        h.fake.modeQueryFails = true;
        assertRejected(9, "无法查询账户持仓模式");
        h.fake.modeQueryFails = false;
        service.enable(9L);
        service.setAutoTrade(9L, 1);
        assertEquals(1, stored(9).getEnabled());
        assertEquals(1, stored(9).getAutoTrade());
    }

    @Test
    void aSingleLiveSignalSendsNoRequest() {
        signal(8, false);
        h.fake.hedge = false;
        service.enable(8L);
        service.setAutoTrade(8L, 1);
        StrategyUpdateDTO leverage = update(8);
        leverage.setLeverage(5);
        service.update(leverage);
        assertNoModeQuery();
    }

    @Test
    void paperDeletedAndStoppedStrategiesWithoutLivePositionsDoNotCount() {
        signal(10, true, s -> {
            s.setExecutionMode(ExecutionMode.PAPER);
            s.setLeverage(5);
        });
        signal(11, true, s -> s.setLeverage(5));
        strategies.deleteById(11L);
        signal(12, false, s -> s.setLeverage(5));
        openPosition(12);
        h.jdbc.update("UPDATE trd_position SET trade_mode = 'PAPER'");
        signal(9, false);
        h.fake.hedge = false;
        service.enable(9L);
        service.setAutoTrade(9L, 1);
        assertNoModeQuery();
    }

    @Test
    void spotStrategiesAreNotChecked() {
        h.jdbc.update("UPDATE trd_exchange_account SET market_type = 'SPOT'");
        signal(8, true);
        signal(9, false, s -> s.setLeverage(5));
        service.enable(9L);
        service.setAutoTrade(9L, 1);
        assertNoModeQuery();
    }

    @Test
    void stoppedStrategyStillHoldingALivePositionCounts() {
        signal(8, false, s -> s.setLeverage(5));
        openPosition(8);
        signal(9, false);
        assertRejected(9, "fast-8", "已停用但有未平仓持仓", "杠杆 5");
    }

    @Test
    void editingAnEnabledStrategyChecksOnlyConflictFields() {
        signal(8, true);
        signal(9, true, s -> s.setLeverage(5));
        // 冲突已经存在：改止损和停用都不能被挡住
        StrategyUpdateDTO stop = update(9);
        stop.setStopLossPct(new BigDecimal("3"));
        stop.setLeverage(5);
        stop.setMarginType(MarginType.ISOLATED);
        service.update(stop);
        assertEquals(0, new BigDecimal("3").compareTo(stored(9).getStopLossPct()));

        StrategyUpdateDTO leverage = update(9);
        leverage.setLeverage(4);
        StrategyUpdateDTO margin = update(9);
        margin.setMarginType(MarginType.CROSS);
        StrategyUpdateDTO auto = update(9);
        auto.setAutoTrade(1);
        for (StrategyUpdateDTO dto : List.of(leverage, margin, auto)) {
            assertTrue(message(() -> service.update(dto)).contains("fast-8"));
        }
        assertEquals(5, stored(9).getLeverage());
        service.disable(9L);
        assertEquals(0, stored(9).getEnabled());
    }

    @Test
    void movingAnEnabledStrategyIntoAConflictIsRejected() {
        signal(8, true);
        signal(9, true, s -> {
            s.setLeverage(5);
            s.setSymbol("BTCUSDT");
        });
        signal(10, true, s -> {
            s.setLeverage(5);
            s.setAccountId(99L);
        });
        signal(11, true, s -> {
            s.setLeverage(5);
            s.setExecutionMode(ExecutionMode.PAPER);
        });
        StrategyUpdateDTO symbol = update(9);
        symbol.setSymbol("ETHUSDT");
        StrategyUpdateDTO account = update(10);
        account.setAccountId(LiveHarness.ACCOUNT_ID);
        StrategyUpdateDTO mode = update(11);
        mode.setExecutionMode(ExecutionMode.LIVE);
        for (StrategyUpdateDTO dto : List.of(symbol, account, mode)) {
            assertTrue(message(() -> service.update(dto)).contains("fast-8"), dto.getId().toString());
        }
    }

    @Test
    void editingAnEnabledTargetStopIsNotBlockedByAStoppedHolder() {
        signal(8, false, s -> s.setLeverage(5));
        target(7, true);
        openPosition(8);
        StrategyUpdateDTO stop = update(7);
        stop.setStopLossPct(new BigDecimal("8"));
        service.update(stop);
        StrategyUpdateDTO margin = update(7);
        margin.setLeverage(3);
        assertTrue(message(() -> service.update(margin)).contains("fast-8"));
        assertTrue(message(() -> service.enable(7L)).contains("fast-8"));
    }
}
