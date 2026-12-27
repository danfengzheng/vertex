package com.vertex.service.strategy.service.impl;

import com.vertex.api.trading.IPositionService;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.strategy.StrategyUpdateDTO;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.service.StrategyDataWarmupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class StrategyUpdateGuardTest {

    @Mock private StrategyMapper strategyMapper;
    @Mock private StrategyDataWarmupService dataWarmupService;
    @Mock private ObjectProvider<IPositionService> positionService;
    @Mock private IPositionService positions;
    @Mock private com.vertex.service.strategy.config.TargetLiveProperties targetLiveProperties;
    @Mock private com.vertex.service.strategy.mapper.TargetStateRefMapper targetStateRefMapper;
    @Mock private com.vertex.service.strategy.mapper.TargetRebalanceRefMapper targetRebalanceRefMapper;
    @Mock private com.vertex.service.strategy.mapper.OrderRefMapper orderRefMapper;
    @InjectMocks private StrategyServiceImpl service;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        Strategy s = new Strategy();
        s.setId(7L);
        s.setSymbol("ETHUSDT");
        s.setExecutionMode(ExecutionMode.PAPER);
        when(strategyMapper.selectById(7L)).thenReturn(s);
        when(positionService.getIfAvailable()).thenReturn(positions);
        when(positions.hasOpenPosition(7L)).thenReturn(true);
    }

    @Test
    void modeChangeIsRejectedWithOpenPosition() {
        assertThrows(BizException.class, () -> service.update(dto(ExecutionMode.LIVE)));
        verify(strategyMapper, never()).updateById(any(Strategy.class));
    }

    @Test
    void unchangedFieldsAreAllowedWithOpenPosition() {
        service.update(dto(ExecutionMode.PAPER));
        verify(strategyMapper).updateById(any(Strategy.class));
    }

    @Test
    void modeChangeIsAllowedWithoutPosition() {
        when(positions.hasOpenPosition(7L)).thenReturn(false);
        service.update(dto(ExecutionMode.LIVE));
        verify(strategyMapper).updateById(any(Strategy.class));
    }

    private static StrategyUpdateDTO dto(ExecutionMode mode) {
        StrategyUpdateDTO d = new StrategyUpdateDTO();
        d.setId(7L);
        d.setSymbol("ETHUSDT");
        d.setExecutionMode(mode);
        return d;
    }
}
