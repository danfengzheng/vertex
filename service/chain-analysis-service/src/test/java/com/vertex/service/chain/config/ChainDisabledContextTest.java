package com.vertex.service.chain.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** vertex.chain.enabled=false 时，按应用的方式整包扫描也能创建上下文，且链模块不注册任何 Bean */
class ChainDisabledContextTest {

    @Configuration(proxyBeanMethods = false)
    @ComponentScan(basePackages = "com.vertex.service.chain")
    static class ScanLikeApplication {
    }

    @Test
    void contextStartsAndRegistersNoChainBeansWhenDisabled() {
        new ApplicationContextRunner()
                .withUserConfiguration(ScanLikeApplication.class)
                .withPropertyValues("vertex.chain.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    List<String> chainBeans = Arrays.stream(context.getBeanDefinitionNames())
                            .filter(name -> {
                                Class<?> type = context.getType(name);
                                return type != null && type.getName().startsWith("com.vertex.service.chain")
                                        && !type.getName().contains("ChainDisabledContextTest");
                            })
                            .toList();
                    assertThat(chainBeans).isEmpty();
                });
    }
}
