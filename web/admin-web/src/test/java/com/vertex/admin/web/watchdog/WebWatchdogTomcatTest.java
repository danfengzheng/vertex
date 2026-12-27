package com.vertex.admin.web.watchdog;

import com.vertex.admin.web.config.JwtProperties;
import com.vertex.admin.web.config.JwtUtil;
import com.vertex.admin.web.config.SecurityConfig;
import com.vertex.admin.web.security.Http401EntryPoint;
import com.vertex.admin.web.security.JwtAuthFilter;
import com.vertex.common.core.config.TokenProperties;
import com.vertex.service.quote.watchdog.TelegramAlerter;
import org.apache.tomcat.util.net.NioEndpoint;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 Tomcat 集成测试：启动内嵌 Tomcat + 现有 SecurityConfig（不连数据库，其余 Bean 用 mock），
 * 验证 ping 地址返回 401、WebWatchdog.isHealthy=true；随后停掉 Poller 线程模拟事故，
 * 验证端口仍可连接但 isHealthy=false。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {WebWatchdogTomcatTest.TestConfig.class, SecurityConfig.class})
class WebWatchdogTomcatTest {

    @Autowired
    ServletWebServerApplicationContext server;

    @Autowired
    TestRestTemplate rest;

    @Test
    void pingReturns401_thenStoppingPollerMakesUnhealthy() throws Exception {
        int port = server.getWebServer().getPort();

        // 1. ping 地址返回 401（不连数据库、不进 GlobalExceptionHandler）
        ResponseEntity<String> resp = rest.getForEntity(
                "http://127.0.0.1:" + port + "/admin/web-watchdog/ping", String.class);
        assertEquals(HttpStatus.UNAUTHORIZED, resp.getStatusCode(), "ping should return 401 via Spring Security");
        assertNotNull(resp.getBody());
        assertTrue(resp.getBody().contains("未登录或token已过期"), "401 body should come from Http401EntryPoint");

        // 2. 自检正常：任何状态码都算链路通
        WebWatchdog watchdog = newWebWatchdog(port);
        watchdog.setPort(port);
        assertTrue(watchdog.isHealthy(), "ping returns 401, link is up -> healthy");

        // 3. 停掉 Tomcat Poller 线程，模拟 12-27 事故（端口能连、请求不返回）
        NioEndpoint.Poller poller = stopPoller(server);
        assertNotNull(poller, "unable to locate Tomcat NioEndpoint.Poller via reflection");

        // 端口仍能建立 TCP 连接
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 2000);
            assertTrue(s.isConnected(), "port should still accept connections after poller stopped");
        }

        // 但请求不返回 → 自检失败
        assertFalse(watchdog.isHealthy(), "after poller stopped, health check should time out / fail");

        // 恢复：重新启动 poller 后自检恢复（destroy 后无法重启，此处不再验证，只验证"停 poller → 不健康"）
    }

    private WebWatchdog newWebWatchdog(int port) {
        WebWatchdogProperties props = new WebWatchdogProperties();
        props.setEnabled(true);
        props.setTimeoutMs(3000);
        props.setIntervalSeconds(60);
        props.setFailureThreshold(3);
        props.setRemindMinutes(30);
        TelegramAlerter alerter = Mockito.mock(TelegramAlerter.class);
        WebWatchdog watchdog = new WebWatchdog(props, alerter);
        watchdog.setPort(port);
        return watchdog;
    }

    /** 通过反射找到并停掉内嵌 Tomcat 的 NioEndpoint.Poller，模拟 Poller 线程死掉。 */
    private NioEndpoint.Poller stopPoller(ServletWebServerApplicationContext ctx) throws Exception {
        TomcatWebServer webServer = (TomcatWebServer) ctx.getWebServer();
        org.apache.catalina.Service service = webServer.getTomcat().getService();
        // 遍历 Connector 找 ProtocolHandler → Endpoint → NioEndpoint
        for (org.apache.catalina.connector.Connector connector : service.findConnectors()) {
            Object handler = connector.getProtocolHandler();
            // AbstractProtocol#getEndpoint()
            Method getEndpoint = findMethod(handler.getClass(), "getEndpoint");
            if (getEndpoint == null) {
                continue;
            }
            Object endpoint = getEndpoint.invoke(handler);
            if (endpoint instanceof NioEndpoint nio) {
                Method getPoller = findMethod(NioEndpoint.class, "getPoller");
                if (getPoller != null) {
                    getPoller.setAccessible(true);
                    NioEndpoint.Poller poller = (NioEndpoint.Poller) getPoller.invoke(nio);
                    Method destroy = NioEndpoint.Poller.class.getDeclaredMethod("destroy");
                    destroy.setAccessible(true);
                    destroy.invoke(poller);
                    return poller;
                }
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> type, String name) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // 继续向父类查找
            }
        }
        return null;
    }

    /**
     * 注意：不加 @Configuration / @TestConfiguration（会被 VertexApplication 的自定义 @ComponentScan 扫到，
     * 从而影响 VertexApplicationTests）。只保留 @EnableAutoConfiguration(exclude=...) 用于排除数据源/MyBatis 等
     * 自动配置，作为普通类通过 @SpringBootTest(classes=...) 显式注册，其中 @Bean 方法按 lite 模式处理。
     */
    @org.springframework.boot.autoconfigure.EnableAutoConfiguration(exclude = {
            org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration.class,
            org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration.class,
            com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration.class,
            com.baomidou.mybatisplus.autoconfigure.DdlAutoConfiguration.class,
            com.baomidou.mybatisplus.autoconfigure.IdentifierGeneratorAutoConfiguration.class,
            com.baomidou.mybatisplus.autoconfigure.MybatisPlusInnerInterceptorAutoConfiguration.class,
            com.baomidou.mybatisplus.autoconfigure.MybatisPlusLanguageDriverAutoConfiguration.class,
            com.vertex.service.farb.config.FarbAutoConfiguration.class,
            com.vertex.service.mm.config.MmAutoConfiguration.class,
    }, excludeName = {
            "com.alibaba.druid.spring.boot3.autoconfigure.DruidDataSourceAutoConfigure",
    })
    static class TestConfig {
        @Bean
        TokenProperties tokenProperties() {
            return new TokenProperties();
        }

        @Bean
        JwtProperties jwtProperties() {
            JwtProperties p = new JwtProperties();
            p.setSecret("vertex-admin-secret-key-change-in-production");
            p.setExpirationSeconds(86400);
            return p;
        }

        @Bean
        JwtUtil jwtUtil(JwtProperties jwtProperties) {
            return new JwtUtil(jwtProperties);
        }

        @Bean
        Http401EntryPoint http401EntryPoint() {
            return new Http401EntryPoint();
        }

        @Bean
        JwtAuthFilter jwtAuthFilter(JwtUtil jwtUtil, TokenProperties tokenProperties) {
            return new JwtAuthFilter(jwtUtil, tokenProperties);
        }
    }
}
