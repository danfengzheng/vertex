package com.vertex.api.config;

/**
 * 交易设置的只读入口。{@link #current()} 只读内存，可在行情、止损、信号线程上调用。
 */
public interface ITradingConfig {

    /** 没有部署交易设置模块时使用 */
    ITradingConfig YAML_ONLY = () -> TradingOverrides.NONE;

    TradingOverrides current();
}
