package com.vertex.service.strategy.target;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.vertex.common.core.GlobalError;
import com.vertex.common.core.context.UserContext;
import com.vertex.common.core.exception.BizException;
import com.vertex.common.core.page.PageResult;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.strategy.TargetRebalance;
import com.vertex.model.entity.strategy.TargetState;
import com.vertex.model.vo.strategy.TargetRebalanceVO;
import com.vertex.model.vo.strategy.TargetStateVO;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.mapper.TargetRebalanceRefMapper;
import com.vertex.service.strategy.mapper.TargetStateRefMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 4h 趋势分档（TARGET）策略的只读查询：档位状态和调仓记录。
 * <p>
 * 只对 TARGET 策略开放，其他类型明确报错；数据权限与 {@code StrategyServiceImpl.getById} 一致：
 * 非管理员只能查看自己的策略（没有权限时和不存在的策略一样返回“策略不存在”）。
 * 不依赖 order-service 主代码，状态表和调仓记录表通过 strategy-service 自己的 Ref Mapper 读取。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TargetStrategyQueryService {

    private final StrategyMapper strategyMapper;
    private final TargetStateRefMapper targetStateRefMapper;
    private final TargetRebalanceRefMapper targetRebalanceRefMapper;

    /**
     * 当前档位状态。状态表还没有该策略的记录时返回 processed=false 和明确的“尚未处理”，不报错。
     */
    public TargetStateVO getState(Long strategyId) {
        requireTargetStrategy(strategyId);
        TargetState state = targetStateRefMapper.selectById(strategyId);
        if (state == null) {
            return TargetStateVO.builder()
                    .strategyId(strategyId)
                    .processed(Boolean.FALSE)
                    .message("尚未处理")
                    .build();
        }
        return TargetStateVO.builder()
                .strategyId(strategyId)
                .processed(Boolean.TRUE)
                .executedLevel(state.getExecutedLevel() == null ? 0 : state.getExecutedLevel())
                .stopLocked(Boolean.TRUE.equals(state.getStopLocked()))
                .lastBarTime(state.getLastBarTime())
                .createTime(state.getCreateTime())
                .updateTime(state.getUpdateTime())
                .build();
    }

    /**
     * 调仓记录分页，按 4h K 线时间倒序（同一时间再按 id 倒序）。
     */
    public PageResult<TargetRebalanceVO> pageRebalances(Long strategyId, Integer pageNum, Integer pageSize) {
        requireTargetStrategy(strategyId);
        int num = pageNum == null || pageNum < 1 ? 1 : pageNum;
        int size = pageSize == null || pageSize < 1 ? 10 : Math.min(pageSize, 100);
        Page<TargetRebalance> page = targetRebalanceRefMapper.selectPage(new Page<>(num, size),
                new LambdaQueryWrapper<TargetRebalance>()
                        .eq(TargetRebalance::getStrategyId, strategyId)
                        .orderByDesc(TargetRebalance::getBarTime)
                        .orderByDesc(TargetRebalance::getId));
        List<TargetRebalanceVO> records = page.getRecords() == null ? List.of()
                : page.getRecords().stream().map(TargetStrategyQueryService::toVO).toList();
        return PageResult.of(page.getTotal(), records);
    }

    /**
     * 校验策略存在、当前用户可查看、且类型为 TARGET。
     * 数据权限与 {@code StrategyServiceImpl.getById} 完全一致。
     */
    private Strategy requireTargetStrategy(Long strategyId) {
        Strategy strategy = strategyId == null ? null : strategyMapper.selectById(strategyId);
        if (strategy == null) {
            throw new BizException(GlobalError.STRATEGY_NOT_FOUND);
        }
        if (!UserContext.isAdmin()) {
            Long currentUserId = UserContext.getUserId();
            if (currentUserId != null && !currentUserId.equals(strategy.getCreateBy())) {
                throw new BizException(GlobalError.STRATEGY_NOT_FOUND);
            }
        }
        if (!StrategyType.isTarget(strategy.getStrategyType())) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(), "该策略不是 4h 趋势分档策略，无法查看档位信息");
        }
        return strategy;
    }

    private static TargetRebalanceVO toVO(TargetRebalance r) {
        return TargetRebalanceVO.builder()
                .id(r.getId())
                .strategyId(r.getStrategyId())
                .barTime(r.getBarTime())
                .reason(r.getReason())
                .fromLevel(r.getFromLevel())
                .targetLevel(r.getTargetLevel())
                .toLevel(r.getToLevel())
                .quantity(r.getQuantity())
                .price(r.getPrice())
                .equity(r.getEquity())
                .orderId(r.getOrderId())
                .status(r.getStatus())
                .message(r.getMessage())
                .createTime(r.getCreateTime())
                .build();
    }
}
