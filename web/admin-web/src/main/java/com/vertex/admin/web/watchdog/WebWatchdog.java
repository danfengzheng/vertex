package com.vertex.admin.web.watchdog;

import com.vertex.service.quote.watchdog.TelegramAlerter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.function.LongSupplier;

/**
 * Web 无响应自检告警 —— 2026-12-27 线上事故（端口可连、但所有 HTTP 请求不返回）的防线。
 * <p>
 * 应用启动完成后，用<b>自己的单个守护线程</b>定时请求
 * {@code http://127.0.0.1:{实际端口}/admin/web-watchdog/ping}（无 Controller、不带 token、
 * 由 Spring Security 返回 401，不访问数据库、不进 GlobalExceptionHandler）：
 * <ul>
 *   <li>收到任何 HTTP 状态码（含 401/404/500）都算正常，说明请求链路是通的；只有连接失败或超时算失败</li>
 *   <li>每次新建连接、不复用，确保走到 Tomcat 的 Acceptor + Poller；请求结束关闭连接</li>
 *   <li>连续失败达阈值 → ERROR + {@link TelegramAlerter} 告警一次；持续失败每 remind-minutes 提醒一次；
 *       恢复后发一次恢复通知</li>
 * </ul>
 * 刻意不使用 {@code @Scheduled}（与其他任务共用线程池）、也不新增 {@code Executor}/{@code TaskScheduler}
 * Bean（会改变 @Async/@Scheduled 选用的线程池）。只告警，不自动重启、不退出进程。
 * </p>
 */
@Slf4j
@Component
@EnableConfigurationProperties(WebWatchdogProperties.class)
public class WebWatchdog {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final WebWatchdogProperties props;
    private final TelegramAlerter alerter;

    /** 实际监听端口；由 Web 服务器启动事件或上下文获取，不写死 8080。 */
    private volatile int port = -1;

    private volatile boolean running = false;
    private volatile Thread thread;

    private volatile int consecutiveFailures = 0;
    private volatile boolean inFailure = false;
    private volatile long lastAlertMs = 0;

    /** 可注入的时钟（测试用），默认取系统时间。 */
    private volatile LongSupplier clock = System::currentTimeMillis;

    /** 可注入的健康检查实现（测试用），默认走真实 HTTP 请求。 */
    private volatile HealthChecker healthChecker;

    public WebWatchdog(WebWatchdogProperties props, TelegramAlerter alerter) {
        this.props = props;
        this.alerter = alerter;
    }

    /** 健康检查抽象：返回 true 表示链路通（任何 HTTP 状态码都算）。 */
    @FunctionalInterface
    interface HealthChecker {
        boolean healthy(int port);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady(ApplicationReadyEvent event) {
        if (!props.isEnabled()) {
            log.info("[WebWatchdog] disabled by config");
            return;
        }
        resolvePort(event.getApplicationContext());
        if (port <= 0) {
            log.warn("[WebWatchdog] cannot resolve actual web port, watchdog not started");
            return;
        }
        startThread();
    }

    /** 从 ServletWebServerApplicationContext 或 WebServerInitializedEvent 拿实际端口。 */
    private void resolvePort(ApplicationContext ctx) {
        if (ctx instanceof ServletWebServerApplicationContext webCtx) {
            int p = webCtx.getWebServer().getPort();
            if (p > 0) {
                port = p;
                return;
            }
        }
        log.warn("[WebWatchdog] no ServletWebServerApplicationContext, falling back to server.port");
    }

    /**
     * 兜底：如果 ApplicationReady 时端口仍未知（例如非 Servlet 容器），
     * 监听 WebServerInitializedEvent 补一次。
     */
    @EventListener(WebServerInitializedEvent.class)
    public void onWebServerInitialized(WebServerInitializedEvent event) {
        if (port <= 0 && event.getWebServer() != null) {
            port = event.getWebServer().getPort();
        }
    }

    private synchronized void startThread() {
        if (running) {
            return;
        }
        running = true;
        thread = new Thread(this::runLoop, "web-watchdog");
        thread.setDaemon(true);
        thread.start();
        log.info("[WebWatchdog] started. port={} interval={}s timeout={}ms threshold={} remind={}min",
                port, props.getIntervalSeconds(), props.getTimeoutMs(),
                props.getFailureThreshold(), props.getRemindMinutes());
    }

    private void runLoop() {
        while (running) {
            try {
                Thread.sleep(Math.max(1, props.getIntervalSeconds()) * 1000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            try {
                checkOnce();
            } catch (Throwable t) {
                // 捕获 Throwable（含 OutOfMemoryError），保证一次异常不会让周期任务停掉
                log.error("[WebWatchdog] check loop error: {}", t.getMessage(), t);
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        running = false;
        Thread t = thread;
        if (t != null) {
            t.interrupt();
        }
        log.info("[WebWatchdog] stopped");
    }

    /**
     * 单次自检 + 告警判定。包内可见，便于测试直接调用。
     */
    void checkOnce() {
        if (port <= 0) {
            return;
        }
        boolean healthy = isHealthy();
        long now = clock.getAsLong();

        if (healthy) {
            if (inFailure) {
                // 恢复：发一次恢复通知
                String msg = "✅ <b>Web 接口已恢复</b>\n"
                        + "端口: " + escapeHtml(String.valueOf(port)) + "\n"
                        + "Time: " + escapeHtml(LocalDateTime.now().format(TS_FMT));
                safeAlert(msg);
                log.info("[WebWatchdog] recovered on port {}", port);
            }
            consecutiveFailures = 0;
            inFailure = false;
            lastAlertMs = 0;
            return;
        }

        consecutiveFailures++;
        if (consecutiveFailures >= props.getFailureThreshold()) {
            boolean first = !inFailure;
            long remindMs = (long) props.getRemindMinutes() * 60_000L;
            if (first || now - lastAlertMs >= remindMs) {
                String msg = "🚨 <b>Web 接口无响应</b>\n"
                        + "端口: " + escapeHtml(String.valueOf(port)) + "\n"
                        + "连续失败: " + escapeHtml(String.valueOf(consecutiveFailures)) + " 次\n"
                        + "登录与页面均不可用。重启前请先执行 jstack 并备份日志。\n"
                        + "Time: " + escapeHtml(LocalDateTime.now().format(TS_FMT));
                safeAlert(msg);
                log.error("[WebWatchdog] ALERT: web unresponsive on port {} ({} consecutive failures)",
                        port, consecutiveFailures);
                lastAlertMs = now;
                inFailure = true;
            }
        }
    }

    /**
     * 请求一次 {@code /admin/web-watchdog/ping}。该地址无 Controller、不带 token，由 Spring Security
     * 直接返回 401（不访问数据库、不进 GlobalExceptionHandler）。任何 HTTP 状态码都算正常；
     * 仅连接失败 / 超时算失败。每次新建连接、不复用、结束关闭。
     */
    boolean isHealthy() {
        HealthChecker checker = healthChecker;
        if (checker != null) {
            try {
                return checker.healthy(port);
            } catch (Throwable t) {
                return false;
            }
        }
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://127.0.0.1:" + port + "/admin/web-watchdog/ping");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(props.getTimeoutMs());
            conn.setReadTimeout(props.getTimeoutMs());
            conn.setRequestMethod("GET");
            conn.setUseCaches(false);
            conn.setRequestProperty("Connection", "close");
            conn.getResponseCode(); // 只要拿到状态码（任意值）即算链路通
            return true;
        } catch (Exception ex) {
            // 连接失败 / 超时 / 无法读取状态码 → 失败
            log.debug("[WebWatchdog] health check failed: {}", ex.getMessage());
            return false;
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void safeAlert(String message) {
        try {
            alerter.alert(message);
        } catch (Throwable t) {
            // alert 抛异常（含 OOM）也不能中断检查
            log.error("[WebWatchdog] alert failed: {}", t.getMessage(), t);
        }
    }

    /** 只转义动态内容里的 HTML 特殊字符（固定 &lt;b&gt; 标签由调用方保留）。 */
    static String escapeHtml(String text) {
        if (text == null) {
            return null;
        }
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    // ─── 测试注入点 ────────────────────────────────────────────────

    void setPort(int port) {
        this.port = port;
    }

    void setClock(LongSupplier clock) {
        this.clock = clock;
    }

    void setHealthChecker(HealthChecker checker) {
        this.healthChecker = checker;
    }

    int consecutiveFailures() {
        return consecutiveFailures;
    }

    /** 测试观测：当前线程对象（仅测试用）。 */
    Thread thread() {
        return thread;
    }

    /** 测试观测：当前端口（仅测试用）。 */
    int port() {
        return port;
    }
}
