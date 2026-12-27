package com.vertex.admin.web.watchdog;

import com.sun.net.httpserver.HttpServer;
import com.vertex.service.quote.watchdog.TelegramAlerter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.boot.web.server.WebServer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link WebWatchdog} 自检告警测试。
 * <p>
 * 用真实本地 Socket / HTTP 服务验证连接层判定：正常 200、返回 401、只接受连接不响应（模拟本次事故）、
 * 拒绝连接。告警阈值 / 提醒间隔 / 恢复通知 / alert 抛异常用可注入时钟 + 可注入健康检查实现验证，不长时间 sleep。
 * </p>
 */
class WebWatchdogTest {

    WebWatchdog watchdog;
    WebWatchdogProperties props;
    TelegramAlerter alerter;
    AtomicLong clock;

    @BeforeEach
    void setUp() {
        props = new WebWatchdogProperties();
        props.setEnabled(true);
        props.setIntervalSeconds(60);
        props.setTimeoutMs(500);       // 短超时，测试用
        props.setFailureThreshold(3);
        props.setRemindMinutes(30);

        alerter = Mockito.mock(TelegramAlerter.class);
        watchdog = new WebWatchdog(props, alerter);
        clock = new AtomicLong(0);
        watchdog.setClock(clock::get);
    }

    @AfterEach
    void tearDown() {
        watchdog.shutdown();
    }

    private HttpServer startHttpServer(int status) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/actuator/health", exchange -> {
            byte[] body = ("{\"status\":\"UP\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        return server;
    }

    @Test
    void http200_isHealthy() throws Exception {
        HttpServer server = startHttpServer(200);
        try {
            watchdog.setPort(server.getAddress().getPort());
            assertTrue(watchdog.isHealthy());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void http401_isHealthy() throws Exception {
        HttpServer server = startHttpServer(401);
        try {
            watchdog.setPort(server.getAddress().getPort());
            assertTrue(watchdog.isHealthy());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void acceptsButNeverResponds_isFailure() throws Exception {
        // 模拟本次事故：端口能连上，但服务器收下连接后不返回任何响应
        try (ServerSocket ss = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            Thread acceptor = new Thread(() -> {
                try {
                    while (true) {
                        Socket s = ss.accept();
                        // 接受后不响应，保持连接挂起
                        try {
                            s.setSoTimeout(60_000);
                        } catch (Exception ignored) {
                        }
                    }
                } catch (IOException ignored) {
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            watchdog.setPort(ss.getLocalPort());
            assertFalse(watchdog.isHealthy(), "read timeout should count as failure");
        }
    }

    @Test
    void connectionRefused_isFailure() throws Exception {
        // 占用一个端口后关闭，拿到一个确定无监听者的端口
        int port;
        try (ServerSocket ss = new ServerSocket(0)) {
            port = ss.getLocalPort();
        }
        watchdog.setPort(port);
        assertFalse(watchdog.isHealthy());
    }

    @Test
    void threshold_triggersSingleAlert_thenReminds() {
        watchdog.setPort(8080);
        watchdog.setHealthChecker(p -> false); // 持续失败

        // 连续失败 3 次达阈值 → 首次告警
        watchdog.checkOnce();
        watchdog.checkOnce();
        watchdog.checkOnce();
        verify(alerter, times(1)).alert(Mockito.anyString());
        assertEquals(3, watchdog.consecutiveFailures());

        // 未到提醒间隔（remindMinutes=30 分钟）不再发
        watchdog.checkOnce();
        watchdog.checkOnce();
        verify(alerter, times(1)).alert(Mockito.anyString());

        // 推进 31 分钟 → 再次提醒
        clock.addAndGet(31L * 60_000L);
        watchdog.checkOnce();
        verify(alerter, times(2)).alert(Mockito.anyString());
    }

    @Test
    void recovery_sendsRecoveryNotification() {
        watchdog.setPort(8080);
        watchdog.setHealthChecker(p -> false);

        watchdog.checkOnce();
        watchdog.checkOnce();
        watchdog.checkOnce();
        verify(alerter, times(1)).alert(Mockito.anyString());

        // 恢复
        watchdog.setHealthChecker(p -> true);
        watchdog.checkOnce();
        ArgumentCaptor<String> cap = ArgumentCaptor.forClass(String.class);
        verify(alerter, times(2)).alert(cap.capture());
        assertTrue(cap.getValue().contains("已恢复"), "recovery message expected, got: " + cap.getValue());
        assertEquals(0, watchdog.consecutiveFailures());
    }

    @Test
    void alertThrows_doesNotStopChecking() {
        watchdog.setPort(8080);
        doThrow(new RuntimeException("alert boom")).when(alerter).alert(Mockito.anyString());

        // 达阈值后 alert 抛异常，但检查继续、失败计数照常
        watchdog.setHealthChecker(p -> false);
        watchdog.checkOnce();
        watchdog.checkOnce();
        watchdog.checkOnce();
        assertEquals(3, watchdog.consecutiveFailures());

        // 恢复后仍能正常判定
        watchdog.setHealthChecker(p -> true);
        watchdog.checkOnce();
        assertEquals(0, watchdog.consecutiveFailures());
    }

    @Test
    void alertMessage_keepsHtmlTagsAndEscapesDynamicContent() {
        watchdog.setPort(8080);
        watchdog.setHealthChecker(p -> false);
        watchdog.checkOnce();
        watchdog.checkOnce();
        watchdog.checkOnce();

        ArgumentCaptor<String> cap = ArgumentCaptor.forClass(String.class);
        verify(alerter, times(1)).alert(cap.capture());
        String msg = cap.getValue();
        // 固定的 <b> 标签保留（不转义），Telegram 才能渲染粗体
        assertTrue(msg.contains("<b>Web 接口无响应</b>"), "fixed <b> should be kept, got: " + msg);
        assertFalse(msg.contains("&lt;b&gt;"), "fixed tags must not be escaped, got: " + msg);
        assertTrue(msg.contains("jstack"));

        // escapeHtml 只作用于动态内容
        assertEquals("a &lt;b&gt; &amp; c", WebWatchdog.escapeHtml("a <b> & c"));
    }

    @Test
    void applicationReady_resolvesActualPortAndStartsThread() throws Exception {
        int actualPort = 43217;
        ServletWebServerApplicationContext ctx = mock(ServletWebServerApplicationContext.class);
        WebServer webServer = mock(WebServer.class);
        when(webServer.getPort()).thenReturn(actualPort);
        when(ctx.getWebServer()).thenReturn(webServer);
        ApplicationReadyEvent event = mock(ApplicationReadyEvent.class);
        when(event.getApplicationContext()).thenReturn(ctx);

        watchdog.onApplicationReady(event);

        // 端口从 ServletWebServerApplicationContext 取到，线程启动
        assertNotNull(watchdog.thread(), "watchdog thread should be started after ApplicationReadyEvent");
        assertEquals(actualPort, watchdog.port());
        assertTrue(watchdog.thread().isAlive());
    }
}
