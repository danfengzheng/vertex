package com.vertex.admin.web.watchdog;

import com.vertex.service.quote.watchdog.TelegramAlerter;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.TaskScheduler;

import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证启用 {@link WebWatchdog} 不会让 Spring 上下文多出 Executor / TaskScheduler Bean
 * （自检线程是组件自己的单个守护线程，不是 Spring 线程池）。
 */
class WebWatchdogContextTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(TestConfig.class)
            .withPropertyValues(
                    "vertex.web-watchdog.enabled=true",
                    "vertex.web-watchdog.interval-seconds=60",
                    "vertex.web-watchdog.timeout-ms=10000",
                    "vertex.web-watchdog.failure-threshold=3",
                    "vertex.web-watchdog.remind-minutes=30");

    @Test
    void noExecutorOrTaskSchedulerBeansAdded() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(WebWatchdog.class);
            assertThat(context.getBeanNamesForType(Executor.class)).isEmpty();
            assertThat(context.getBeanNamesForType(TaskScheduler.class)).isEmpty();
        });
    }

    /**
     * 注意：不加 @Configuration / @TestConfiguration（会被 VertexApplication 的自定义 @ComponentScan 扫到，
     * 从而影响 VertexApplicationTests）。作为普通类通过 withUserConfiguration 显式注册，
     * 其中的 @Bean 方法按 lite 模式处理。
     */
    static class TestConfig {
        @Bean
        WebWatchdogProperties webWatchdogProperties() {
            return new WebWatchdogProperties();
        }

        @Bean
        WebWatchdog webWatchdog(WebWatchdogProperties props, TelegramAlerter alerter) {
            return new WebWatchdog(props, alerter);
        }

        @Bean
        TelegramAlerter telegramAlerter() {
            return Mockito.mock(TelegramAlerter.class);
        }
    }
}
