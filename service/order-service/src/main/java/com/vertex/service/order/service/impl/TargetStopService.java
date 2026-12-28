package com.vertex.service.order.service.impl;

import com.vertex.api.trading.ITargetStopService;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.vo.strategy.StrategyUpdateResultVO;
import com.vertex.service.order.mapper.StrategyRefMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * 页面修改 TARGET 策略止损比例时，让已有持仓的止损价立即跟着变。
 * <p>
 * 先拿锁再开事务、提交后才放锁：策略锁挡住调仓（加仓会重写止损价），持仓锁挡住止损和人工平仓。
 * 实时止损每轮从库里读持仓，锁内平仓前也按库里最新的止损价复核，不需要另外刷新缓存。
 * </p>
 */
@Slf4j
@Service
public class TargetStopService implements ITargetStopService {

    private final TradeExecutionService tradeExecutionService;
    private final StrategyRefMapper strategyRefMapper;
    private final PositionManagementService positionManagementService;
    private final PaperTradingService paperTradingService;
    private final TransactionTemplate transaction;

    public TargetStopService(TradeExecutionService tradeExecutionService, StrategyRefMapper strategyRefMapper,
                             PositionManagementService positionManagementService,
                             PaperTradingService paperTradingService,
                             PlatformTransactionManager transactionManager) {
        this.tradeExecutionService = tradeExecutionService;
        this.strategyRefMapper = strategyRefMapper;
        this.positionManagementService = positionManagementService;
        this.paperTradingService = paperTradingService;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    @Override
    public StrategyUpdateResultVO saveWithStop(Long strategyId, BigDecimal newStopLossPct, boolean confirmed,
                                               Runnable saveStrategy) {
        return tradeExecutionService.withTargetLocks(strategyId, () -> transaction.execute(
                status -> save(strategyId, enabled(newStopLossPct), confirmed, saveStrategy)));
    }

    private StrategyUpdateResultVO save(Long strategyId, BigDecimal newPct, boolean confirmed, Runnable saveStrategy) {
        StrategyUpdateResultVO result = new StrategyUpdateResultVO();
        // 锁内读库里的旧比例：并发保存时以实际生效的值为准
        Strategy stored = strategyRefMapper.selectById(strategyId);
        BigDecimal oldPct = stored == null ? null : enabled(stored.getStopLossPct());
        boolean changed = oldPct == null || newPct == null
                ? !Objects.equals(oldPct, newPct) : oldPct.compareTo(newPct) != 0;
        List<Position> positions = changed
                ? positionManagementService.findOpenPositionsByStrategy(strategyId) : List.of();

        if (newPct != null) {
            for (Position position : positions) {
                BigDecimal stop = TargetRebalanceTransaction.stopPrice(position, newPct);
                BigDecimal price = currentPrice(position);
                result.setStopLoss(stop);
                result.setCurrentPrice(price);
                if (!confirmed && (price == null || stop.compareTo(price) >= 0)) {
                    result.setConfirmRequired(true);
                    return result;
                }
            }
        }

        saveStrategy.run();
        for (Position position : positions) {
            BigDecimal stop = newPct == null ? null : TargetRebalanceTransaction.stopPrice(position, newPct);
            if (positionManagementService.updateStopLossIfOpen(position.getId(), stop)) {
                result.setStopUpdated(true);
                result.setStopLoss(stop);
                log.info("[Target] 策略 {} 止损比例 {} → {}，持仓 {} 止损价改为 {}",
                        strategyId, oldPct, newPct, position.getId(), stop);
            }
        }
        return result;
    }

    /** 空和 0 都是关闭 */
    private static BigDecimal enabled(BigDecimal pct) {
        return pct == null || pct.signum() <= 0 ? null : pct;
    }

    private BigDecimal currentPrice(Position position) {
        try {
            BigDecimal price = paperTradingService.getCurrentPrice(position.getExchange(), position.getSymbol());
            return price == null || price.signum() <= 0 ? null : price;
        } catch (Exception e) {
            log.warn("[Target] 查询 {} 现货价失败: {}", position.getSymbol(), e.getMessage());
            return null;
        }
    }
}
