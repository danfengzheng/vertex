package com.vertex.api.trading;

import com.vertex.model.vo.strategy.StrategyUpdateResultVO;

import java.math.BigDecimal;

/**
 * TARGET 策略修改止损比例时，连同已有持仓的止损价一起保存
 */
public interface ITargetStopService {

    /**
     * 在调仓、止损共用的锁和同一个事务里执行 saveStrategy 并更新 OPEN 持仓的止损价。
     * 止损比例没有变化时只执行 saveStrategy。新止损价会立即触发（或取不到现货价）且未确认时，
     * 什么都不保存，返回 confirmRequired。
     *
     * @param newStopLossPct 新止损比例（8 = 8%），null 或 0 表示关闭
     */
    StrategyUpdateResultVO saveWithStop(Long strategyId, BigDecimal newStopLossPct, boolean confirmed,
                                        Runnable saveStrategy);
}
