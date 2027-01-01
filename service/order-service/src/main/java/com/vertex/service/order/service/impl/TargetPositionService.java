package com.vertex.service.order.service.impl;

import com.vertex.api.trading.TargetBarLevel;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.TradeMode;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.notify.CompositeTradeNotifier;
import com.vertex.service.order.service.impl.TargetRebalanceTransaction.Outcome;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * TARGET（4h 通道档位）策略的模拟盘调仓服务。
 * <p>
 * 入口是 {@link TradeExecutionService#executeTargetLevels}：先拿每策略锁
 * （{@code strategyLocks}），再调用 {@link #process}。每次处理：
 * </p>
 * <ol>
 *   <li>重新读取策略，确认仍然启用、auto_trade=1、TARGET、PAPER。LIVE 在这里直接拒绝，
 *       不依赖创建/修改/启用时的校验。</li>
 *   <li>取持仓锁（与止损、止盈、人工平仓共用 {@code positionCloseLocks}）。止损线程正在平仓时
 *       本次跳过，等下一次提交。</li>
 *   <li>{@link TargetRebalanceTransaction#apply} 在一个事务里完成订单、持仓、状态、调仓记录。</li>
 *   <li>事务提交后再发成交通知。</li>
 * </ol>
 * <p>
 * 锁次序：本服务只按“策略锁 → 持仓锁”的顺序加锁；止损/止盈/人工平仓路径只取持仓锁，
 * 从不获取策略锁，因此不会形成环，也不会死锁。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TargetPositionService {

    /** 交易设置表的覆盖值；未部署时全部用 yaml */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.api.config.ITradingConfig tradingConfig = com.vertex.api.config.ITradingConfig.YAML_ONLY;

    private final StrategyRefMapper strategyRefMapper;
    private final PositionManagementService positionManagementService;
    private final TargetRebalanceTransaction transaction;
    private final LiveTargetRebalanceService liveTargetRebalanceService;
    private final com.vertex.service.order.config.TradingProperties tradingProperties;
    private final CompositeTradeNotifier compositeTradeNotifier;

    /** 重复告警去重：key = strategyId:reason */
    private final ConcurrentHashMap<String, Boolean> activeAlerts = new ConcurrentHashMap<>();

    /**
     * 处理一批 4h K 线的档数。调用方必须已持有该策略的策略锁。
     *
     * @param strategy       策略（这里会重新读取，不使用可能过期的配置）
     * @param levels         K 线时间及档数（升序）
     * @param positionLocks  按持仓 ID 取持仓锁，与止损线程共用同一把锁
     */
    public void process(Strategy strategy, List<TargetBarLevel> levels,
                        Function<Long, ReentrantLock> positionLocks) {
        Objects.requireNonNull(positionLocks, "positionLocks");
        Long strategyId = strategy == null ? null : strategy.getId();
        if (strategyId == null || levels == null || levels.isEmpty()) {
            return;
        }

        // 1. 重新读策略，确认仍启用、auto_trade=1、TARGET、PAPER
        Strategy fresh = strategyRefMapper.selectById(strategyId);
        if (fresh == null || !StrategyType.isTarget(fresh.getStrategyType())) {
            return;
        }
        if (fresh.getExecutionMode() == ExecutionMode.LIVE) {
            processLive(strategyId, fresh, levels, positionLocks);
            return;
        }
        if (fresh.getExecutionMode() != ExecutionMode.PAPER) {
            alert(strategyId, "LIVE_BLOCKED", "策略 [" + fresh.getName() + "] 是 TARGET 策略，执行模式为 "
                    + fresh.getExecutionMode() + "。TARGET 只允许模拟盘（PAPER）或实盘（LIVE），已拒绝调仓");
            return;
        }
        if (!Integer.valueOf(1).equals(fresh.getEnabled()) || !Integer.valueOf(1).equals(fresh.getAutoTrade())) {
            return;
        }
        if (fresh.getTradeMode() == TradeMode.MANUAL) {
            alert(strategyId, "MANUAL_BLOCKED", "策略 [" + fresh.getName() + "] 是 TARGET 策略，交易模式必须为 AUTO，"
                    + "当前为 MANUAL，已跳过调仓");
            return;
        }

        // 2. 持仓锁：止损线程正在平仓时不得同时加减仓
        Position position = positionManagementService.findOpenPosition(
                strategyId, fresh.getAccountId(), fresh.getExchange(), fresh.getSymbol());
        Outcome outcome;
        if (position == null) {
            outcome = apply(strategyId, fresh, levels);
        } else {
            ReentrantLock lock = positionLocks.apply(position.getId());
            if (!lock.tryLock()) {
                log.info("[Target] 策略 [{}] 的持仓 {} 正在被止损或人工平仓，本次不调仓，稍后重试",
                        fresh.getName(), position.getId());
                return;
            }
            try {
                outcome = apply(strategyId, fresh, levels);
            } finally {
                lock.unlock();
            }
        }
        if (outcome == null) {
            return;
        }
        clearAlerts(strategyId);

        // 4. 事务提交后再通知；通知失败不影响已提交的数据
        if (outcome.order() != null) {
            try {
                compositeTradeNotifier.notifyOrderFilled(outcome.order());
            } catch (Exception e) {
                log.warn("[Target] 策略 [{}] 订单 {} 的成交通知发送失败: {}",
                        fresh.getName(), outcome.order().getId(), e.getMessage());
            }
        }
    }

    /** 实盘调仓：独立检查开关（不依赖创建/启用时的校验） */
    private void processLive(Long strategyId, Strategy fresh, List<TargetBarLevel> levels,
                             Function<Long, ReentrantLock> positionLocks) {
        if (!tradingConfig.current().targetLive(tradingProperties.isTargetLiveEnabled())) {
            alert(strategyId, "LIVE_BLOCKED", "策略 [" + fresh.getName() + "] 是 TARGET 策略，实盘开关未打开，已拒绝调仓");
            return;
        }
        activeAlerts.remove(strategyId + ":LIVE_BLOCKED"); // 开关再次关闭时能再记一次
        if (!Integer.valueOf(1).equals(fresh.getEnabled()) || !Integer.valueOf(1).equals(fresh.getAutoTrade())) {
            return;
        }
        if (fresh.getTradeMode() == TradeMode.MANUAL) {
            alert(strategyId, "MANUAL_BLOCKED", "策略 [" + fresh.getName() + "] 是 TARGET 策略，交易模式必须为 AUTO，"
                    + "当前为 MANUAL，已跳过调仓");
            return;
        }
        // 持仓锁由实盘服务按阶段获取：加仓请求在途时不能挡住止损
        try {
            liveTargetRebalanceService.rebalance(fresh, levels, positionLocks);
        } catch (TargetRetryException e) {
            liveTargetRebalanceService.alert(fresh, "RETRY", "调仓未完成，稍后重试: " + e.getMessage());
        } catch (Exception e) {
            log.error("[Target] 策略 [{}] 实盘调仓失败，稍后重试", fresh.getName(), e);
            liveTargetRebalanceService.alert(fresh, "FAILED", "实盘调仓失败，稍后重试: " + e.getMessage());
        }
    }

    private Outcome apply(Long strategyId, Strategy strategy, List<TargetBarLevel> levels) {
        try {
            return transaction.apply(strategy, levels);
        } catch (TargetRetryException e) {
            // 已回滚：档数、last_bar_time 都没变，下次重新提交同一根 K 线
            alert(strategyId, "RETRY", "策略 [" + strategy.getName() + "] 调仓未完成，稍后重试: " + e.getMessage());
            return null;
        } catch (Exception e) {
            log.error("[Target] 策略 [{}] 调仓失败，已回滚，稍后重试", strategy.getName(), e);
            alert(strategyId, "FAILED", "策略 [" + strategy.getName() + "] 调仓失败，已回滚，稍后重试: " + e.getMessage());
            return null;
        }
    }

    /** 同一策略同一原因只告警一次，处理成功后清除 */
    private void alert(Long strategyId, String reason, String message) {
        String key = strategyId + ":" + reason;
        if (activeAlerts.putIfAbsent(key, Boolean.TRUE) != null) {
            log.debug("[TargetAlert] strategy={} reason={} (已告警过，不重复)", strategyId, reason);
            return;
        }
        log.warn("[TargetAlert] strategy={} reason={} {}", strategyId, reason, message);
    }

    private void clearAlerts(Long strategyId) {
        String prefix = strategyId + ":";
        activeAlerts.keySet().removeIf(key -> key.startsWith(prefix));
    }

    /** 测试与监控用：当前处于告警中的原因数量 */
    int activeAlertCount() {
        return activeAlerts.size();
    }
}
