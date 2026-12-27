package com.vertex.service.order.service.impl;

import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.Order;
import com.vertex.service.order.notify.CompositeTradeNotifier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

/**
 * TARGET 实盘告警：走现有通知渠道，同一策略同一原因去重；持续存在时每隔一段时间再发一次，
 * 恢复（{@link #clear}）后可立即再次告警。通知失败不影响交易。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LiveTargetAlerts {

    static final long REPEAT_AFTER_MS = Duration.ofMinutes(30).toMillis();

    private final CompositeTradeNotifier notifier;
    private final ConcurrentHashMap<String, Long> lastSent = new ConcurrentHashMap<>();

    public void alert(Strategy strategy, String reason, String message) {
        String key = strategy.getId() + ":" + reason;
        long now = System.currentTimeMillis();
        Long previous = lastSent.get(key);
        if (previous != null && now - previous < REPEAT_AFTER_MS) {
            return;
        }
        lastSent.put(key, now);
        log.warn("[TargetAlert] strategy={} reason={} {}", strategy.getId(), reason, message);
        try {
            Order about = new Order();
            about.setStrategyId(strategy.getId());
            about.setAccountId(strategy.getAccountId());
            about.setExchange(strategy.getExchange());
            about.setSymbol(strategy.getSymbol());
            about.setCreateBy(strategy.getCreateBy());
            notifier.notifyCloseFailureAsync(about, "TARGET_ALERT", "策略 [" + strategy.getName() + "] " + message);
        } catch (Exception e) {
            log.warn("[TargetAlert] 告警通知失败: {}", e.getMessage());
        }
    }

    public void clear(Long strategyId) {
        String prefix = strategyId + ":";
        lastSent.keySet().removeIf(key -> key.startsWith(prefix));
    }
}
