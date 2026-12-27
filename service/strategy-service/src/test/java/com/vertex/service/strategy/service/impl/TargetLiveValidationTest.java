package com.vertex.service.strategy.service.impl;

import com.vertex.api.trading.IExchangeAccountService;
import com.vertex.api.trading.IPositionService;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.strategy.StrategyCreateDTO;
import com.vertex.model.dto.strategy.StrategyUpdateDTO;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.CapitalBase;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.strategy.TargetRebalance;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.MarginType;
import com.vertex.model.entity.trading.MarketType;
import com.vertex.model.entity.trading.PositionMode;
import com.vertex.model.entity.trading.PositionSizing;
import com.vertex.model.entity.trading.TradeMode;
import com.vertex.model.vo.trading.ExchangeAccountVO;
import com.vertex.service.strategy.config.TargetLiveProperties;
import com.vertex.service.strategy.mapper.OrderRefMapper;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.mapper.TargetRebalanceRefMapper;
import com.vertex.service.strategy.mapper.TargetStateRefMapper;
import com.vertex.service.strategy.service.StrategyDataWarmupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 第 3 期开关/校验/模式切换/复制（PHASE3-FIX B21 + PHASE3 §3） */
class TargetLiveValidationTest {

    private StrategyMapper strategyMapper = mock(StrategyMapper.class);
    private StrategyDataWarmupService warmup = mock(StrategyDataWarmupService.class);
    @SuppressWarnings("unchecked")
    private ObjectProvider<IPositionService> positions = mock(ObjectProvider.class);
    @SuppressWarnings("unchecked")
    private ObjectProvider<IExchangeAccountService> accountProvider = mock(ObjectProvider.class);
    private IExchangeAccountService accounts = mock(IExchangeAccountService.class);
    private IPositionService positionService = mock(IPositionService.class);
    private TargetStateRefMapper stateRef = mock(TargetStateRefMapper.class);
    private TargetRebalanceRefMapper rebalanceRef = mock(TargetRebalanceRefMapper.class);
    private OrderRefMapper orderRef = mock(OrderRefMapper.class);
    private TargetLiveProperties targetLive = new TargetLiveProperties();

    private StrategyServiceImpl service;

    @BeforeEach
    void setUp() {
        targetLive = new TargetLiveProperties();
        service = new StrategyServiceImpl(strategyMapper, List.of(), warmup, positions, accountProvider,
                targetLive, stateRef, rebalanceRef, orderRef);
        when(accountProvider.getIfAvailable()).thenReturn(accounts);
        when(positions.getIfAvailable()).thenReturn(positionService);
        when(accounts.getById(3L)).thenReturn(ExchangeAccountVO.builder().id(3L)
                .marketType(MarketType.USDM).build());
    }

    private static StrategyCreateDTO liveTargetDto() {
        StrategyCreateDTO dto = new StrategyCreateDTO();
        dto.setName("live-target");
        dto.setExchange("binance");
        dto.setSymbol("ETHUSDT");
        dto.setInterval(KLineInterval.H4);
        dto.setStrategyType(StrategyType.TARGET);
        dto.setTradeMode(TradeMode.AUTO);
        dto.setExecutionMode(ExecutionMode.LIVE);
        dto.setAccountId(3L);
        dto.setPositionSizing(PositionSizing.PERCENT);
        dto.setPositionRatio(new BigDecimal("0.26"));
        dto.setInitialCapital(new BigDecimal("10000"));
        dto.setLeverage(2);
        dto.setMarginType(MarginType.ISOLATED);
        dto.setStopLossPct(new BigDecimal("8"));
        dto.setFeeRate(new BigDecimal("0.0005"));
        return dto;
    }

    /** 开关关闭：创建 LIVE TARGET 被拒 */
    @Test
    void switchOffRejectsLiveTargetOnCreate() {
        targetLive.setTargetLiveEnabled(false);
        assertThrows(BizException.class, () -> service.create(liveTargetDto()));
        verify(strategyMapper, never()).insert(any(Strategy.class));
    }

    /** 开关打开：创建 LIVE TARGET（USDM + USDT）成功 */
    @Test
    void switchOnAllowsLiveTargetOnCreate() {
        targetLive.setTargetLiveEnabled(true);
        when(strategyMapper.selectCount(any())).thenReturn(0L);
        service.create(liveTargetDto());
        verify(strategyMapper).insert(any(Strategy.class));
    }

    /** 开关打开但非 USDM 账户：创建 LIVE TARGET 被拒 */
    @Test
    void switchOnRejectsNonUsdmAccount() {
        targetLive.setTargetLiveEnabled(true);
        when(accounts.getById(3L)).thenReturn(ExchangeAccountVO.builder().id(3L)
                .marketType(MarketType.COINM).build());
        assertThrows(BizException.class, () -> service.create(liveTargetDto()));
    }

    /** 开关打开但非 USDT 报价：创建 LIVE TARGET 被拒 */
    @Test
    void switchOnRejectsNonUsdtQuote() {
        targetLive.setTargetLiveEnabled(true);
        StrategyCreateDTO dto = liveTargetDto();
        dto.setSymbol("ETHUSDC");
        assertThrows(BizException.class, () -> service.create(dto));
    }

    /** 启用 LIVE TARGET：账户不是双向持仓被拒 */
    @Test
    void enableLiveTargetRequiresHedgeMode() {
        targetLive.setTargetLiveEnabled(true);
        Strategy s = liveTargetStrategy();
        when(strategyMapper.selectById(7L)).thenReturn(s);
        when(accounts.getPositionMode(3L)).thenReturn(PositionMode.ONE_WAY);
        assertThrows(BizException.class, () -> service.enable(7L));
        verify(strategyMapper, never()).updateById(s);
    }

    /** 启用 LIVE TARGET：双向持仓 + 无冲突 → 成功 */
    @Test
    void enableLiveTargetWithHedgeSucceeds() {
        targetLive.setTargetLiveEnabled(true);
        Strategy s = liveTargetStrategy();
        when(strategyMapper.selectById(7L)).thenReturn(s);
        when(accounts.getPositionMode(3L)).thenReturn(PositionMode.HEDGE);
        when(strategyMapper.selectList(any())).thenReturn(List.of());
        service.enable(7L);
        verify(strategyMapper).updateById(s);
    }

    /** 模式切换：已有调仓记录的 TARGET 不能 PAPER↔LIVE */
    @Test
    void targetWithHistoryCannotSwitchMode() {
        targetLive.setTargetLiveEnabled(true);
        Strategy s = liveTargetStrategy();
        s.setExecutionMode(ExecutionMode.PAPER);
        when(strategyMapper.selectById(7L)).thenReturn(s);
        when(rebalanceRef.selectCount(any())).thenReturn(1L);

        StrategyUpdateDTO dto = new StrategyUpdateDTO();
        dto.setId(7L);
        dto.setExecutionMode(ExecutionMode.LIVE);
        assertThrows(BizException.class, () -> service.update(dto));
        verify(strategyMapper, never()).updateById(any(Strategy.class));
    }

    /** 复制 TARGET：副本固定 PAPER 且未启用，并复制 capitalBase */
    @Test
    void copyTargetForcesPaperAndCopiesCapitalBase() {
        Strategy s = liveTargetStrategy();
        s.setCapitalBase(CapitalBase.EQUITY);
        when(strategyMapper.selectById(7L)).thenReturn(s);
        when(strategyMapper.selectCount(any())).thenReturn(0L);
        service.copy(7L);
        org.mockito.ArgumentCaptor<Strategy> captor = org.mockito.ArgumentCaptor.forClass(Strategy.class);
        verify(strategyMapper).insert(captor.capture());
        Strategy copy = captor.getValue();
        assertEquals(ExecutionMode.PAPER, copy.getExecutionMode());
        assertEquals(0, copy.getEnabled());
        assertEquals(CapitalBase.EQUITY, copy.getCapitalBase());
    }

    private static Strategy liveTargetStrategy() {
        Strategy s = new Strategy();
        s.setId(7L);
        s.setName("live-target");
        s.setExchange("binance");
        s.setSymbol("ETHUSDT");
        s.setInterval(KLineInterval.H4);
        s.setStrategyType(StrategyType.TARGET);
        s.setIndicatorConfigs("[]");
        s.setEnabled(0);
        s.setAutoTrade(1);
        s.setTradeMode(TradeMode.AUTO);
        s.setExecutionMode(ExecutionMode.LIVE);
        s.setAccountId(3L);
        s.setPositionSizing(PositionSizing.PERCENT);
        s.setPositionRatio(new BigDecimal("0.26"));
        s.setInitialCapital(new BigDecimal("10000"));
        s.setLeverage(2);
        s.setMarginType(MarginType.ISOLATED);
        s.setStopLossPct(new BigDecimal("8"));
        s.setFeeRate(new BigDecimal("0.0005"));
        return s;
    }
}
