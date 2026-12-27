package com.vertex.admin.web.watchdog;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Web 无响应自检告警配置。
 * <p>
 * yaml 前缀 {@code vertex.web-watchdog}。用独立守护线程定时请求
 * {@code http://127.0.0.1:{port}/actuator/health}，检测 Web 层（Acceptor + Poller）
 * 是否还能正常响应，用于根治 2026-12-27 的「端口可连但所有 HTTP 请求不返回」事故。
 * </p>
 */
@Data
@ConfigurationProperties(prefix = "vertex.web-watchdog")
public class WebWatchdogProperties {

    /** 是否启用。默认开。 */
    private boolean enabled = true;

    /** 自检间隔（秒）。默认 60s。 */
    private int intervalSeconds = 60;

    /** 单次请求超时（毫秒）。默认 10000ms。 */
    private int timeoutMs = 10_000;

    /** 连续失败达到该次数后触发首次告警。默认 3。 */
    private int failureThreshold = 3;

    /** 持续失败时再次提醒的间隔（分钟）。默认 30。 */
    private int remindMinutes = 30;
}
