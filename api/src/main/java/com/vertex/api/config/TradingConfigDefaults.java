package com.vertex.api.config;

import java.util.Map;

/**
 * 各模块向设置页面提供自己的 yaml 默认值（只用于展示、校验和发送测试消息）。
 */
public interface TradingConfigDefaults {

    /** 某个发送方 yaml 里的 Telegram 配置 */
    record Telegram(String botToken, String chatId, String apiUrl) {
        @Override
        public String toString() {
            return "Telegram[apiUrl=" + apiUrl + "]";
        }
    }

    /** 键 → yaml 值 */
    default Map<String, String> values() {
        return Map.of();
    }

    default Telegram telegram() {
        return null;
    }
}
