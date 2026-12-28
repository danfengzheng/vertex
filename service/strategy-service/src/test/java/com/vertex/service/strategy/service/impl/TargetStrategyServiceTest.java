package com.vertex.service.strategy.service.impl;

import com.vertex.api.trading.IExchangeAccountService;
import com.vertex.api.trading.IPositionService;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.strategy.StrategyCreateDTO;
import com.vertex.model.dto.strategy.StrategyIndicatorConfig;
import com.vertex.model.dto.strategy.StrategyUpdateDTO;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.IndicatorType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.MarketType;
import com.vertex.model.entity.trading.MarginType;
import com.vertex.model.entity.trading.PositionSizing;
import com.vertex.model.entity.trading.TradeMode;
import com.vertex.model.vo.strategy.StrategyVO;
import com.vertex.model.vo.trading.ExchangeAccountVO;
import com.vertex.service.quote.source.QuoteDataSource;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.service.StrategyDataWarmupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 增删改查和复制支持 strategy_type；TARGET 参数校验；LIVE 在创建、修改、启用三处被拦住 */
class TargetStrategyServiceTest {

    private final StrategyMapper strategyMapper = mock(StrategyMapper.class);
    private final StrategyDataWarmupService warmup = mock(StrategyDataWarmupService.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<IPositionService> positions = mock(ObjectProvider.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<IExchangeAccountService> accountProvider = mock(ObjectProvider.class);
    private final IExchangeAccountService accounts = mock(IExchangeAccountService.class);
    private final IPositionService positionService = mock(IPositionService.class);
    private final com.vertex.service.strategy.config.TargetLiveProperties targetLiveProperties =
            new com.vertex.service.strategy.config.TargetLiveProperties();
    private final com.vertex.service.strategy.mapper.TargetStateRefMapper targetStateRefMapper =
            mock(com.vertex.service.strategy.mapper.TargetStateRefMapper.class);
    private final com.vertex.service.strategy.mapper.TargetRebalanceRefMapper targetRebalanceRefMapper =
            mock(com.vertex.service.strategy.mapper.TargetRebalanceRefMapper.class);
    private final com.vertex.service.strategy.mapper.OrderRefMapper orderRefMapper =
            mock(com.vertex.service.strategy.mapper.OrderRefMapper.class);
    private final StrategyServiceImpl service =
            new StrategyServiceImpl(strategyMapper, List.of(), warmup, positions, accountProvider,
                    targetLiveProperties, targetStateRefMapper, targetRebalanceRefMapper, orderRefMapper);

    @BeforeEach
    void setUp() {
        when(accountProvider.getIfAvailable()).thenReturn(accounts);
        when(accounts.getById(3L)).thenReturn(ExchangeAccountVO.builder().id(3L)
                .marketType(MarketType.USDM).build());
        when(positions.getIfAvailable()).thenReturn(positionService);
    }

    private static StrategyCreateDTO targetDto() {
        StrategyCreateDTO dto = new StrategyCreateDTO();
        dto.setName("slow-leg");
        dto.setExchange("binance");
        dto.setSymbol("ETHUSDT");
        dto.setInterval(KLineInterval.H4);
        dto.setStrategyType(StrategyType.TARGET);
        dto.setTradeMode(TradeMode.AUTO);
        dto.setExecutionMode(ExecutionMode.PAPER);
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

    private static StrategyCreateDTO signalDto() {
        StrategyCreateDTO dto = new StrategyCreateDTO();
        dto.setName("fast-leg");
        dto.setExchange("binance");
        dto.setSymbol("ETHUSDT");
        dto.setInterval(KLineInterval.M5);
        StrategyIndicatorConfig config = new StrategyIndicatorConfig();
        config.setIndicatorType(IndicatorType.RSI);
        config.setParams(Map.of("period", 14));
        dto.setIndicatorConfigs(List.of(config));
        return dto;
    }

    private Strategy created() {
        ArgumentCaptor<Strategy> captor = ArgumentCaptor.forClass(Strategy.class);
        verify(strategyMapper).insert(captor.capture());
        return captor.getValue();
    }

    private static Strategy stored(StrategyType type) {
        Strategy strategy = new Strategy();
        strategy.setId(7L);
        strategy.setName("stored");
        strategy.setExchange("binance");
        strategy.setSymbol("ETHUSDT");
        strategy.setInterval(type == StrategyType.TARGET ? KLineInterval.H4 : KLineInterval.M5);
        strategy.setStrategyType(type);
        strategy.setIndicatorConfigs(type == StrategyType.TARGET ? "[]" : "[{\"type\":\"RSI\"}]");
        strategy.setTradeMode(TradeMode.AUTO);
        strategy.setExecutionMode(ExecutionMode.PAPER);
        strategy.setAccountId(3L);
        strategy.setPositionSizing(PositionSizing.PERCENT);
        strategy.setPositionRatio(new BigDecimal("0.26"));
        strategy.setInitialCapital(new BigDecimal("10000"));
        strategy.setLeverage(2);
        strategy.setStopLossPct(new BigDecimal("8"));
        strategy.setFeeRate(new BigDecimal("0.0005"));
        strategy.setEnabled(0);
        strategy.setAutoTrade(1);
        return strategy;
    }

    // ─── 创建 ─────────────────────────────────────────────────────

    @Test
    void targetIsCreatedWithEmptyIndicatorConfigs() {
        targetDto().setIndicatorConfigs(List.of(new StrategyIndicatorConfig()));   // 即使传了指标也不保存
        service.create(targetDto());

        Strategy strategy = created();
        assertEquals(StrategyType.TARGET, strategy.getStrategyType());
        assertEquals("[]", strategy.getIndicatorConfigs());
        assertEquals(0, strategy.getEnabled());
        assertEquals(KLineInterval.H4, strategy.getInterval());
    }

    @Test
    void targetAcceptsStopLossZeroFiftyAndNull() {
        targetDto().setStopLossPct(BigDecimal.ZERO);
        service.create(targetDto());
        targetDto().setStopLossPct(new BigDecimal("50"));
        service.create(targetDto());
        targetDto().setStopLossPct(null);
        assertDoesNotThrow(() -> service.create(targetDto()));
    }

    @Test
    void targetRejectsEveryUnsupportedParameter() {
        List<Consumer<StrategyCreateDTO>> invalid = List.of(
                dto -> dto.setInterval(KLineInterval.M5),
                dto -> dto.setExecutionMode(ExecutionMode.LIVE),
                dto -> dto.setTradeMode(TradeMode.MANUAL),
                dto -> dto.setPositionSizing(PositionSizing.FIXED),
                dto -> dto.setAccountId(null),
                dto -> dto.setTakeProfitPct(new BigDecimal("5")),
                dto -> dto.setTakeProfitSize1(new BigDecimal("30")),
                dto -> dto.setMoveStopToBreakevenAfterStage(1),
                dto -> dto.setAtrStopMultiplier(new BigDecimal("2")),
                dto -> dto.setAtrTakeProfitMultiplier(new BigDecimal("3")),
                dto -> dto.setInitialStopMultiplier(new BigDecimal("3.5")),
                dto -> dto.setBreakevenActivationMultiplier(new BigDecimal("1.8")),
                dto -> dto.setTrailingActivationMultiplier(new BigDecimal("2.5")),
                dto -> dto.setTrailingDistanceMultiplier(new BigDecimal("2")),
                dto -> dto.setTrailingDropPct(new BigDecimal("5")),
                dto -> dto.setSuperTrendSlOffsetPct(new BigDecimal("1")),
                dto -> dto.setEmaTrailPeriod(21),
                dto -> dto.setEmaTrailLookback(20),
                dto -> dto.setEmaTrailBufferPct(new BigDecimal("0.5")),
                dto -> dto.setEmaTrailingEnabled(1),
                dto -> dto.setMaxHoldingBars(10),
                dto -> dto.setExitIndicatorConfigs(List.of(new StrategyIndicatorConfig())),
                dto -> dto.setExitOnOppositeVoteRatio(new BigDecimal("0.5")),
                dto -> dto.setPauseOnStopLoss(true),
                dto -> dto.setLeverage(0),
                dto -> dto.setLeverage(null),
                dto -> dto.setPositionRatio(BigDecimal.ZERO),
                dto -> dto.setPositionRatio(new BigDecimal("1.01")),
                dto -> dto.setPositionRatio(null),
                dto -> dto.setStopLossPct(new BigDecimal("-1")),
                dto -> dto.setStopLossPct(new BigDecimal("50.01")));
        for (Consumer<StrategyCreateDTO> mutation : invalid) {
            StrategyCreateDTO dto = targetDto();
            mutation.accept(dto);
            assertThrows(BizException.class, () -> service.create(dto), () -> "应该被拒绝: " + mutation);
        }
        verify(strategyMapper, never()).insert(any(Strategy.class));
    }

    @Test
    void targetRequiresAFuturesAccount() {
        when(accounts.getById(3L)).thenReturn(ExchangeAccountVO.builder().id(3L)
                .marketType(MarketType.SPOT).build());
        assertThrows(BizException.class, () -> service.create(targetDto()));

        when(accounts.getById(3L)).thenThrow(new BizException(404, "账户不存在"));
        assertThrows(BizException.class, () -> service.create(targetDto()));
        verify(strategyMapper, never()).insert(any(Strategy.class));
    }

    @Test
    void targetCannotBeSavedWhenAccountTypeCannotBeChecked() {
        when(accountProvider.getIfAvailable()).thenReturn(null);
        assertThrows(BizException.class, () -> service.create(targetDto()));
        verify(strategyMapper, never()).insert(any(Strategy.class));
    }

    @Test
    void targetCreateNormalizesEmaTrailingEnabledNullToZero() {
        // 数据库 ema_trailing_enabled 默认值是 1；若不归一，MyBatis-Plus 跳过 null 会写成 1，启用时校验失败
        StrategyCreateDTO dto = targetDto();
        dto.setEmaTrailingEnabled(null);
        service.create(dto);

        Strategy strategy = created();
        assertEquals(StrategyType.TARGET, strategy.getStrategyType());
        assertEquals(0, strategy.getEmaTrailingEnabled(), "新建 TARGET 的 emaTrailingEnabled 为 null 时应归一为 0");

        // 模拟写入后重新读出的策略（数据库默认值不会干扰，因为已写 0），随后“启用”必须成功
        when(strategyMapper.selectById(7L)).thenReturn(strategy);
        assertDoesNotThrow(() -> service.enable(7L));
        assertEquals(1, strategy.getEnabled());
    }

    @Test
    void targetUpdateNormalizesEmaTrailingEnabledNullToZero() {
        Strategy target = stored(StrategyType.TARGET);
        target.setEmaTrailingEnabled(null);
        when(strategyMapper.selectById(7L)).thenReturn(target);

        StrategyUpdateDTO dto = new StrategyUpdateDTO();
        dto.setId(7L);
        dto.setEmaTrailingEnabled(null);
        service.update(dto);

        ArgumentCaptor<Strategy> captor = ArgumentCaptor.forClass(Strategy.class);
        verify(strategyMapper).updateById(captor.capture());
        assertEquals(0, captor.getValue().getEmaTrailingEnabled(), "修改 TARGET 的 emaTrailingEnabled 为 null 时应归一为 0");
    }

    @Test
    void targetWithEmaTrailingEnabledOneIsStillRejected() {
        StrategyCreateDTO dto = targetDto();
        dto.setEmaTrailingEnabled(1);
        assertThrows(BizException.class, () -> service.create(dto));
        verify(strategyMapper, never()).insert(any(Strategy.class));
    }

    @Test
    void signalStrategyStillRequiresIndicatorsAndDefaultsToSignal() {
        StrategyCreateDTO empty = signalDto();
        empty.setIndicatorConfigs(List.of());
        assertThrows(BizException.class, () -> service.create(empty));
        StrategyCreateDTO noIndicators = signalDto();
        noIndicators.setIndicatorConfigs(null);
        assertThrows(BizException.class, () -> service.create(noIndicators));

        service.create(signalDto());
        Strategy strategy = created();
        assertEquals(StrategyType.SIGNAL, strategy.getStrategyType());
        assertTrue(strategy.getIndicatorConfigs().contains("RSI"));
    }

    // ─── 修改 ─────────────────────────────────────────────────────

    @Test
    void changingTargetToLiveIsRejectedOnUpdate() {
        when(strategyMapper.selectById(7L)).thenReturn(stored(StrategyType.TARGET));
        StrategyUpdateDTO dto = new StrategyUpdateDTO();
        dto.setId(7L);
        dto.setExecutionMode(ExecutionMode.LIVE);
        assertThrows(BizException.class, () -> service.update(dto));
        verify(strategyMapper, never()).updateById(any(Strategy.class));
    }

    @Test
    void targetRulesAreCheckedAgainOnUpdate() {
        when(strategyMapper.selectById(7L)).thenReturn(stored(StrategyType.TARGET));
        StrategyUpdateDTO dto = new StrategyUpdateDTO();
        dto.setId(7L);
        dto.setTakeProfitPct(new BigDecimal("5"));
        assertThrows(BizException.class, () -> service.update(dto));

        dto.setTakeProfitPct(null);
        dto.setIndicatorConfigs(List.of(new StrategyIndicatorConfig()));   // TARGET 不保存指标
        dto.setStopLossPct(new BigDecimal("6"));
        service.update(dto);
        ArgumentCaptor<Strategy> captor = ArgumentCaptor.forClass(Strategy.class);
        verify(strategyMapper).updateById(captor.capture());
        assertEquals("[]", captor.getValue().getIndicatorConfigs());
        assertEquals(0, new BigDecimal("6").compareTo(captor.getValue().getStopLossPct()));
    }

    @Test
    void strategyTypeCannotChangeWhileAPositionIsOpen() {
        when(strategyMapper.selectById(7L)).thenReturn(stored(StrategyType.TARGET));
        when(positionService.hasOpenPosition(7L)).thenReturn(true);
        StrategyUpdateDTO dto = new StrategyUpdateDTO();
        dto.setId(7L);
        dto.setStrategyType(StrategyType.SIGNAL);
        dto.setIndicatorConfigs(List.of(new StrategyIndicatorConfig()));
        assertThrows(BizException.class, () -> service.update(dto));
        verify(strategyMapper, never()).updateById(any(Strategy.class));
    }

    @Test
    void strategyTypeCanChangeWithoutAPosition() {
        when(strategyMapper.selectById(7L)).thenReturn(stored(StrategyType.TARGET));
        when(positionService.hasOpenPosition(7L)).thenReturn(false);
        StrategyUpdateDTO dto = new StrategyUpdateDTO();
        dto.setId(7L);
        dto.setStrategyType(StrategyType.SIGNAL);
        dto.setInterval(KLineInterval.M5);
        assertThrows(BizException.class, () -> service.update(dto), "改回 SIGNAL 必须给出指标配置");

        StrategyIndicatorConfig config = new StrategyIndicatorConfig();
        config.setIndicatorType(IndicatorType.RSI);
        dto.setIndicatorConfigs(List.of(config));
        service.update(dto);
        ArgumentCaptor<Strategy> captor = ArgumentCaptor.forClass(Strategy.class);
        verify(strategyMapper).updateById(captor.capture());
        assertEquals(StrategyType.SIGNAL, captor.getValue().getStrategyType());
        assertTrue(captor.getValue().getIndicatorConfigs().contains("RSI"));

        Strategy signal = stored(StrategyType.SIGNAL);
        when(strategyMapper.selectById(7L)).thenReturn(signal);
        StrategyUpdateDTO toTarget = new StrategyUpdateDTO();
        toTarget.setId(7L);
        toTarget.setStrategyType(StrategyType.TARGET);
        toTarget.setInterval(KLineInterval.H4);
        service.update(toTarget);
        assertEquals(StrategyType.TARGET, signal.getStrategyType());
        assertEquals("[]", signal.getIndicatorConfigs());
    }

    @Test
    void signalStrategyUpdateIsUnchangedWhenTypeIsNotSent() {
        Strategy signal = stored(StrategyType.SIGNAL);
        when(strategyMapper.selectById(7L)).thenReturn(signal);
        StrategyUpdateDTO dto = new StrategyUpdateDTO();
        dto.setId(7L);
        dto.setExecutionMode(ExecutionMode.PAPER);
        dto.setSymbol("ETHUSDT");
        service.update(dto);
        assertEquals(StrategyType.SIGNAL, signal.getStrategyType());
        assertTrue(signal.getIndicatorConfigs().contains("RSI"));
    }

    // ─── 启用、自动交易 ───────────────────────────────────────────

    @Test
    void enablingTargetOrTurningOnAutoTradeChecksTheTargetRules() {
        Strategy target = stored(StrategyType.TARGET);
        target.setExecutionMode(ExecutionMode.LIVE);   // 配置被直接改成实盘
        when(strategyMapper.selectById(7L)).thenReturn(target);

        assertThrows(BizException.class, () -> service.enable(7L));
        assertThrows(BizException.class, () -> service.setAutoTrade(7L, 1));
        assertEquals(0, target.getEnabled());

        target.setExecutionMode(ExecutionMode.PAPER);
        service.enable(7L);
        assertEquals(1, target.getEnabled());
        service.setAutoTrade(7L, 1);
        verify(warmup).warmup(org.mockito.ArgumentMatchers.eq(target), org.mockito.ArgumentMatchers.any());
    }

    // ─── 查询、复制 ───────────────────────────────────────────────

    @Test
    void copyKeepsStrategyTypeAndNeverCopiesState() {
        when(strategyMapper.selectById(7L)).thenReturn(stored(StrategyType.TARGET));
        service.copy(7L);
        ArgumentCaptor<Strategy> captor = ArgumentCaptor.forClass(Strategy.class);
        verify(strategyMapper).insert(captor.capture());
        Strategy copy = captor.getValue();
        assertEquals(StrategyType.TARGET, copy.getStrategyType());
        assertEquals("stored (副本)", copy.getName());
        assertEquals(0, copy.getEnabled());
        assertEquals("[]", copy.getIndicatorConfigs());
    }

    @Test
    void queryReturnsSignalForRowsWithoutType() {
        Strategy legacy = stored(null);
        when(strategyMapper.selectById(7L)).thenReturn(legacy);
        StrategyVO vo = service.getById(7L);
        assertEquals(StrategyType.SIGNAL, vo.getStrategyType());

        when(strategyMapper.selectById(7L)).thenReturn(stored(StrategyType.TARGET));
        assertEquals(StrategyType.TARGET, service.getById(7L).getStrategyType());
    }

    @Test
    @SuppressWarnings("unchecked")
    void divergenceExitIsNotAddedToTargetStrategies() {
        Strategy target = stored(StrategyType.TARGET);
        target.setEnabled(1);
        Strategy signal = stored(StrategyType.SIGNAL);
        signal.setId(8L);
        signal.setEnabled(1);
        when(strategyMapper.selectList(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class)))
                .thenReturn(List.of(target, signal));

        int updated = service.addDivergenceExitToRunningStrategies();

        assertEquals(1, updated);
        assertNull(target.getExitIndicatorConfigs());
        assertNotNull(signal.getExitIndicatorConfigs());
    }

}
