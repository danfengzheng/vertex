package com.vertex.service.order.service.impl;

import com.vertex.api.trading.TargetBarLevel;
import com.vertex.model.entity.strategy.TargetState;

import java.util.Comparator;
import java.util.List;

/**
 * TARGET（4h 通道档位）策略的档位推进规则，模拟盘与实盘共用。
 * <p>
 * 输入策略当前状态与一批未处理的 K 线档数，输出“本次应调到哪一档、锁定状态、最后一根 K 线”。
 * 规则（与 TargetBacktestService 慢腿一致）：
 * </p>
 * <ol>
 *   <li>已执行档数 &gt; 0 但没有持仓：被止损或人工平掉，档数归 0 并锁定。</li>
 *   <li>锁定期间目标为 0；某根 K 线档数为 0 时解锁，解锁的那次不开仓。</li>
 *   <li>中间各根 K 线只推进锁定/解锁状态，只按最后一根的档数调仓。</li>
 * </ol>
 */
public final class TargetLevelResolver {

    private TargetLevelResolver() {
    }

    /** 一次推进的结果；{@code null} 表示没有待处理的 K 线 */
    public record Resolution(
            List<TargetBarLevel> pending,
            int fromLevel,
            int target,
            boolean locked,
            long barTime,
            int latestRaw) {
    }

    /**
     * @param state       当前状态（可能为 null，视为从未处理过）
     * @param levels      未处理（可含已处理，会被过滤）的 K 线档数，任意顺序
     * @param hasPosition 当前是否有未平仓持仓
     * @return 推进结果；没有待处理 K 线时返回 null
     */
    public static Resolution resolve(TargetState state, List<TargetBarLevel> levels, boolean hasPosition) {
        int executed = state == null || state.getExecutedLevel() == null ? 0 : state.getExecutedLevel();
        boolean locked = state != null && Boolean.TRUE.equals(state.getStopLocked());
        long lastBarTime = state == null || state.getLastBarTime() == null
                ? Long.MIN_VALUE : state.getLastBarTime();

        List<TargetBarLevel> pending = levels.stream()
                .filter(level -> level != null && level.barTime() > lastBarTime)
                .sorted(Comparator.comparingLong(TargetBarLevel::barTime))
                .toList();
        if (pending.isEmpty()) {
            return null;
        }

        // 已执行档数 > 0 但没有持仓：被止损或人工平掉，不依赖平仓回调，进程中途退出也不会漏判
        if (executed > 0 && !hasPosition) {
            executed = 0;
            locked = true;
        }

        // 中间各根只用来推进解锁；最后一根决定是否调仓
        int latestRaw = 0;
        for (int i = 0; i < pending.size(); i++) {
            int raw = pending.get(i).targetLevel();
            if (i == pending.size() - 1) {
                latestRaw = raw;
            } else if (locked && raw == 0) {
                locked = false;
            }
        }
        int target;
        if (locked) {
            target = 0;
            if (latestRaw == 0) {
                locked = false;
            }
        } else {
            target = latestRaw;
        }
        long barTime = pending.get(pending.size() - 1).barTime();
        return new Resolution(pending, executed, target, locked, barTime, latestRaw);
    }
}
