package com.vertex.service.strategy.engine;

/**
 * @deprecated 已被 Strategy.tradingPausedUntil 持久化冷静期机制替代。
 *             见 TradeExecutionService.applyShortCooldown()。
 *             此类保留为空壳仅为不破坏编译；后续清理可删除。
 */
@Deprecated
public class PositionClosedCooldownHandler {
    // intentionally empty — no longer a @Component, no longer wired anywhere
}
