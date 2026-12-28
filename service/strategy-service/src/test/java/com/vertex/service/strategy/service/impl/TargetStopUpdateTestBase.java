package com.vertex.service.strategy.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.vertex.api.trading.IExchangeAccountService;
import com.vertex.api.trading.IPositionService;
import com.vertex.api.trading.TargetBarLevel;
import com.vertex.model.dto.strategy.StrategyUpdateDTO;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.Position;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.service.impl.TradeExecutionService;
import com.vertex.service.order.support.LiveHarness;
import com.vertex.service.strategy.config.TargetLiveProperties;
import com.vertex.service.strategy.mapper.*;
import com.vertex.service.strategy.service.StrategyDataWarmupService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 页面改止损比例：真实 StrategyServiceImpl + 真实交易服务 + H2 + 假币安。
 * 合约成交价 3000、现货价 2970，慢腿 2 档持仓，8% 止损价 2732.4。
 */
abstract class TargetStopUpdateTestBase {

    static final long SLOW = 7L;
    static final long T0 = 1_699_992_000_000L;
    static final long H4 = 4 * 3_600_000L;

    LiveHarness h;
    StrategyMapper strategies;
    StrategyServiceImpl service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        h = new LiveHarness();
        h.spotPrice = new BigDecimal("2970");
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
        TargetLiveProperties live = new TargetLiveProperties();
        live.setTargetLiveEnabled(true);
        service = new StrategyServiceImpl(strategies, List.of(), mock(StrategyDataWarmupService.class), positions,
                accounts, live, template.getMapper(TargetStateRefMapper.class),
                template.getMapper(TargetRebalanceRefMapper.class), template.getMapper(OrderRefMapper.class));
        // 按名称装配，使回归测试在没有这个 bean 的旧代码上也能编译运行
        if (h.context().containsBean("targetStopService")) {
            ReflectionTestUtils.setField(service, "targetStopService", h.context().getBean("targetStopService"));
        }
        h.insert(LiveHarness.liveTarget(SLOW));
    }

    @AfterEach
    void tearDown() {
        h.close();
    }

    TradeExecutionService trades() {
        return h.bean(TradeExecutionService.class);
    }

    void submit(int bar, int level) {
        trades().executeTargetLevels(strategies.selectById(SLOW),
                List.of(new TargetBarLevel(T0 + bar * H4, level)));
    }

    /** 页面编辑弹窗提交的内容：止损比例总是带上 */
    static StrategyUpdateDTO edit(long id, String pct) {
        StrategyUpdateDTO dto = new StrategyUpdateDTO();
        dto.setId(id);
        dto.setStopLossPct(pct == null ? null : new BigDecimal(pct));
        dto.setFeeRate(new BigDecimal("0.0005"));
        dto.setEmaTrailingEnabled(0);
        return dto;
    }

    Position position() {
        List<Position> all = h.bean(PositionMapper.class).selectList(new LambdaQueryWrapper<Position>()
                .eq(Position::getStrategyId, SLOW).orderByDesc(Position::getId));
        return all.isEmpty() ? null : all.get(0);
    }

    BigDecimal storedPct() {
        return strategies.selectById(SLOW).getStopLossPct();
    }

    static void assertNum(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " got " + actual);
    }
}
