package com.vertex.api.trading;

/**
 * 一根 4h K 线及其目标档数（慢腿 / TARGET 策略）。
 *
 * @param barTime     4h K 线开盘时间（毫秒）
 * @param targetLevel 该根 K 线收盘时计算出的档数 0~4
 */
public record TargetBarLevel(long barTime, int targetLevel) {

    public TargetBarLevel {
        if (targetLevel < 0 || targetLevel > 4) {
            throw new IllegalArgumentException("目标档数必须在 0~4 之间: " + targetLevel);
        }
    }
}
