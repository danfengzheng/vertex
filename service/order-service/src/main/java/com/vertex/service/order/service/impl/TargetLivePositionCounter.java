package com.vertex.service.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.vertex.api.config.ITargetLivePositionCounter;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionStatus;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 设置页面关闭慢腿实盘前展示的持仓数 */
@Service
@RequiredArgsConstructor
public class TargetLivePositionCounter implements ITargetLivePositionCounter {

    private final PositionMapper positionMapper;
    private final StrategyRefMapper strategyRefMapper;

    @Override
    public int countOpen() {
        List<Position> open = positionMapper.selectList(new LambdaQueryWrapper<Position>()
                .eq(Position::getStatus, PositionStatus.OPEN)
                .eq(Position::getTradeMode, ExecutionMode.LIVE)
                .isNotNull(Position::getStrategyId));
        if (open.isEmpty()) return 0;
        Map<Long, Strategy> strategies = strategyRefMapper.selectBatchIds(
                        open.stream().map(Position::getStrategyId).collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(Strategy::getId, s -> s));
        int count = 0;
        for (Position position : open) {
            Strategy strategy = strategies.get(position.getStrategyId());
            // 策略查不到（如已删除）就无法判断是不是慢腿，不能少算
            if (strategy == null) throw new IllegalStateException("持仓的策略查不到: " + position.getId());
            if (strategy.getStrategyType() == StrategyType.TARGET) count++;
        }
        return count;
    }
}
