package com.vertex.model.entity.strategy;

/**
 * 策略类型
 * <ul>
 *   <li>{@code SIGNAL}：指标信号策略（原有流程：指标 → 投票 → 信号 → 下单）。
 *       数据库列带默认值 SIGNAL，历史行与未指定类型的请求都按 SIGNAL 处理。</li>
 *   <li>{@code TARGET}：4h 通道档位策略（慢腿）。不走指标、投票和出场流程，
 *       每根 4h K 线收盘后按目标档数调仓，本期只允许模拟盘。</li>
 * </ul>
 */
public enum StrategyType {

    SIGNAL,
    TARGET;

    /** null 视为 SIGNAL：历史数据和未指定类型的请求都按指标信号策略处理 */
    public static StrategyType normalize(StrategyType type) {
        return type == null ? SIGNAL : type;
    }

    public static boolean isTarget(StrategyType type) {
        return type == TARGET;
    }
}
