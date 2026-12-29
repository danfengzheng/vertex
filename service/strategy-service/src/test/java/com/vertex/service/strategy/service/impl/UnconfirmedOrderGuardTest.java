package com.vertex.service.strategy.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.vertex.api.trading.IExchangeAccountService;
import com.vertex.api.trading.IPositionService;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.strategy.StrategyUpdateDTO;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.support.LiveHarness;
import com.vertex.service.strategy.config.TargetLiveProperties;
import com.vertex.service.strategy.mapper.*;
import com.vertex.service.strategy.service.StrategyDataWarmupService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 有未确认的实盘合约订单时：SIGNAL 不能删除，SIGNAL / TARGET 不能改杠杆和保证金模式 */
class UnconfirmedOrderGuardTest {

    private LiveHarness h;
    private StrategyMapper strategies;
    private StrategyServiceImpl service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        h = new LiveHarness();
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(h.dataSource);
        factory.setConfiguration(new MybatisConfiguration());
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
        TargetLiveProperties live = new TargetLiveProperties();
        live.setTargetLiveEnabled(true);
        service = new StrategyServiceImpl(strategies, List.of(), mock(StrategyDataWarmupService.class), positions,
                accounts, live, template.getMapper(TargetStateRefMapper.class),
                template.getMapper(TargetRebalanceRefMapper.class), template.getMapper(OrderRefMapper.class));
    }

    @AfterEach
    void tearDown() {
        h.close();
    }

    private void strategy(StrategyType type) {
        Strategy s = LiveHarness.liveTarget(8);
        s.setStrategyType(type);
        s.setEnabled(0);
        h.insert(s);
    }

    private void order(OrderStatus status, ExecutionMode mode, MarketType market) {
        Order order = new Order();
        order.setStrategyId(8L);
        order.setAccountId(LiveHarness.ACCOUNT_ID);
        order.setExchange("binance");
        order.setSymbol("ETHUSDT");
        order.setSide(OrderSide.BUY);
        order.setOrderType(OrderType.MARKET);
        order.setQuantity(BigDecimal.ONE);
        order.setStatus(status);
        order.setTradeMode(mode);
        order.setMarketType(market);
        h.bean(OrderMapper.class).insert(order);
    }

    private static StrategyUpdateDTO update() {
        StrategyUpdateDTO dto = new StrategyUpdateDTO();
        dto.setId(8L);
        return dto;
    }

    @ParameterizedTest
    @EnumSource(value = MarketType.class, names = {"USDM", "COINM"})
    void signalCannotBeDeletedWithAnUnconfirmedContractOrder(MarketType market) {
        strategy(StrategyType.SIGNAL);
        order(OrderStatus.SUBMITTED, ExecutionMode.LIVE, market);
        BizException e = assertThrows(BizException.class, () -> service.delete(8L));
        assertTrue(e.getMessage().contains("未确认的实盘合约订单"), e.getMessage());
        assertNotNull(strategies.selectById(8L));
    }

    @ParameterizedTest
    @CsvSource({"SUBMITTED,LIVE,SPOT", "SUBMITTED,PAPER,USDM", "FILLED,LIVE,USDM", "PENDING,LIVE,USDM"})
    void otherOrdersDoNotBlockDeleteOrLeverage(OrderStatus status, ExecutionMode mode, MarketType market) {
        strategy(StrategyType.SIGNAL);
        order(status, mode, market);
        StrategyUpdateDTO dto = update();
        dto.setLeverage(5);
        service.update(dto);
        assertEquals(5, strategies.selectById(8L).getLeverage());
        service.delete(8L);
        assertNull(strategies.selectById(8L));
    }

    @ParameterizedTest
    @EnumSource(StrategyType.class)
    void leverageAndMarginTypeAreLockedButOtherFieldsAreNot(StrategyType type) {
        strategy(type);
        order(OrderStatus.SUBMITTED, ExecutionMode.LIVE, MarketType.USDM);
        StrategyUpdateDTO leverage = update();
        leverage.setLeverage(5);
        StrategyUpdateDTO margin = update();
        margin.setMarginType(MarginType.CROSS);
        for (StrategyUpdateDTO dto : List.of(leverage, margin)) {
            BizException e = assertThrows(BizException.class, () -> service.update(dto));
            assertTrue(e.getMessage().contains("杠杆和保证金模式"), e.getMessage());
        }
        assertEquals(2, strategies.selectById(8L).getLeverage());
        assertEquals(MarginType.ISOLATED, strategies.selectById(8L).getMarginType());

        StrategyUpdateDTO same = update();
        same.setLeverage(2);
        same.setMarginType(MarginType.ISOLATED);
        same.setDescription("x");
        // 整表单提交时 TARGET 的止损比例、费率照原值带上
        same.setStopLossPct(new BigDecimal("8"));
        same.setFeeRate(new BigDecimal("0.0005"));
        service.update(same);
        assertEquals("x", strategies.selectById(8L).getDescription());
    }

    /** 带 vxs 订单号的现货单能核实，未确认期间策略不能删除、不能改账户和交易对 */
    @org.junit.jupiter.api.Test
    void unconfirmedTrackedSpotOrderLocksTheStrategy() {
        strategy(StrategyType.SIGNAL);
        order(OrderStatus.SUBMITTED, ExecutionMode.LIVE, MarketType.SPOT);
        h.jdbc.update("UPDATE trd_order SET client_order_id = 'vxs1'");

        BizException e = assertThrows(BizException.class, () -> service.delete(8L));
        assertTrue(e.getMessage().contains("未确认的现货实盘订单"), e.getMessage());
        StrategyUpdateDTO symbol = update();
        symbol.setSymbol("BTCUSDT");
        StrategyUpdateDTO account = update();
        account.setAccountId(99L);
        for (StrategyUpdateDTO dto : List.of(symbol, account)) {
            assertThrows(BizException.class, () -> service.update(dto));
        }
        assertEquals("ETHUSDT", strategies.selectById(8L).getSymbol());
        assertEquals(LiveHarness.ACCOUNT_ID, strategies.selectById(8L).getAccountId());

        h.jdbc.update("UPDATE trd_order SET status = 'CANCELLED'");
        service.delete(8L);
        assertNull(strategies.selectById(8L));
    }
}
