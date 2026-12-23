package com.vertex.service.strategy.target;

import com.vertex.service.quote.watchdog.TelegramAlerter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

/**
 * TARGET（4h 通道档位）策略的告警去重。
 * <p>
 * 补偿任务每分钟都会重新检查，同一个策略同一个原因只告警一次（WARN 日志，配置了 Telegram 时同时发送），
 * 原因消除后由调用方调用 {@link #clear} 清除，再次出现时重新告警。
 * </p>
 */
@Slf4j
@Component
public class TargetAlerts {

    @Autowired(required = false)
    private TelegramAlerter telegramAlerter;

    private final ConcurrentHashMap<String, Boolean> active = new ConcurrentHashMap<>();

    /** 已激活的告警原因 */
    static final String BAR_MISSING = "BAR_MISSING";
    static final String REST_REFRESH_FAILED = "REST_REFRESH_FAILED";
    static final String INSUFFICIENT_DATA = "INSUFFICIENT_DATA";
    static final String INVALID_KLINE = "INVALID_KLINE";
    static final String UNDETERMINED_SKIPPED = "UNDETERMINED_SKIPPED";
    static final String REBALANCE_PENDING = "REBALANCE_PENDING";

    /**
     * 告警（同一策略同一原因只发一次）。
     *
     * @return true 表示本次实际发出了告警，false 表示之前已告警过
     */
    public boolean alert(Long strategyId, String strategyName, String reason, String message) {
        String key = key(strategyId, reason);
        if (active.putIfAbsent(key, Boolean.TRUE) != null) {
            log.debug("[TargetAlert] 策略 [{}] {}：之前已告警，不重复", strategyName, reason);
            return false;
        }
        String text = "[TARGET] 策略 [" + strategyName + "] (id=" + strategyId + ") " + message;
        log.warn("[TargetAlert] reason={} {}", reason, text);
        if (telegramAlerter != null) {
            try {
                telegramAlerter.alert(text);
            } catch (Exception e) {
                log.warn("[TargetAlert] Telegram 告警发送失败: {}", e.getMessage());
            }
        }
        return true;
    }

    /** 原因消除后清除，下次再出现会重新告警 */
    public void clear(Long strategyId, String reason) {
        active.remove(key(strategyId, reason));
    }

    public boolean isActive(Long strategyId, String reason) {
        return active.containsKey(key(strategyId, reason));
    }

    private static String key(Long strategyId, String reason) {
        return strategyId + ":" + reason;
    }
}
