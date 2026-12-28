package com.vertex.service.chain.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 链上模块总开关（vertex.chain.enabled，默认开）。
 * <p>
 * 应用顶层 {@code @ComponentScan("com.vertex")} 会直接扫到本模块的类，绕过
 * {@link ChainAnalysisAutoConfiguration} 上的条件，所以每个组件类都要标这个注解。
 * 可以和类上自己的 {@code @ConditionalOnProperty} 叠加。
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@ConditionalOnProperty(prefix = "vertex.chain", name = "enabled", havingValue = "true", matchIfMissing = true)
public @interface ConditionalOnChainEnabled {
}
