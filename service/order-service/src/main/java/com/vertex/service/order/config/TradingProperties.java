package com.vertex.service.order.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * 交易模块配置
 */
@Data
@Component
@ConfigurationProperties(prefix = "vertex.trading")
public class TradingProperties {

    /** 是否启用交易模块 */
    private boolean enabled = false;

    /**
     * 是否允许 TARGET（慢腿）策略走合约实盘。默认 false：
     * 关闭时 LIVE 的 TARGET 在创建/修改/启用/开自动交易/执行处全部拒绝。
     */
    private boolean targetLiveEnabled = false;

    /** 默认执行模式 */
    private String defaultExecutionMode = "PAPER";

    /** 止盈止损轮询间隔（毫秒），同时也是平仓未成功时的最短重试间隔 */
    private long slTpCheckInterval = 10_000;

    /** 是否启用行情推送驱动的实时止损止盈；关闭后仅靠轮询 */
    private boolean realtimeStopEnabled = true;

    /** 实时止损止盈处理推送行情的间隔（毫秒），即收到行情后的最大检查延迟 */
    private long realtimeStopInterval = 500;

    /** 两次推送之间触及止盈价后又回落时，最新价距止盈价不超过此百分比才平仓（0.1 = 0.1%） */
    private java.math.BigDecimal realtimeTpMaxPullbackPct = new java.math.BigDecimal("0.1");

    /** 合约实盘“止盈改挂单”的全局闸门，默认关闭；关闭时不新挂，已有的撤掉 */
    private boolean tpMakerLiveEnabled = false;

    /** 币安配置 */
    private Binance binance = new Binance();

    /** 滑点保护配置 */
    private Slippage slippage = new Slippage();

    /** Telegram 通知配置 */
    private Telegram telegram = new Telegram();

    @Data
    public static class Binance {
        /** API 地址 */
        private String apiUrl = "https://api.binance.com";
        /** 请求超时窗口（毫秒） */
        private int recvWindow = 5000;
    }

    @Data
    public static class Slippage {
        /** 是否启用滑点保护（默认关闭，兼容现有行为） */
        private boolean enabled = false;
        /** 最大允许滑点百分比（信号价 vs 当前市价），超过则拒绝执行。默认 1.0 = 1% */
        private BigDecimal maxSlippagePct = new BigDecimal("1.0");
        /** LIMIT 单价格容忍度百分比，基于当前市价计算限价。默认 0.5 = 0.5% */
        private BigDecimal limitPricePct = new BigDecimal("0.5");
    }

    @Data
    public static class Telegram {
        /** 是否启用 Telegram 通知 */
        private boolean enabled = false;
        /** Bot Token（从 @BotFather 获取） */
        private String botToken;
        /** Chat ID（用户或群组 ID） */
        private String chatId;
        /** API 地址（支持自定义代理） */
        private String apiUrl = "https://api.telegram.org";
    }
}
