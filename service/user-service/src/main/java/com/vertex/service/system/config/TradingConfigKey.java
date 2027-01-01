package com.vertex.service.system.config;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.regex.Pattern;

/** 允许出现在交易设置里的键（固定白名单） */
public enum TradingConfigKey {

    TP_MAKER_LIVE("trading.tp-maker-live-enabled", "止盈挂单（实盘）", Type.BOOLEAN, null, null),
    TARGET_LIVE("trading.target-live-enabled", "慢腿实盘", Type.BOOLEAN, null, null),
    REALTIME_STOP("trading.realtime-stop-enabled", "实时止损止盈", Type.BOOLEAN, null, null),
    REALTIME_TP_MAX_PULLBACK("trading.realtime-tp-max-pullback-pct", "实时止盈最大回吐", Type.DECIMAL, "0", "1"),
    MAX_SLIPPAGE("trading.slippage.max-slippage-pct", "最大滑点", Type.DECIMAL, "0.1", "5"),
    LIMIT_PRICE("trading.slippage.limit-price-pct", "限价容忍度", Type.DECIMAL, "0.05", "2"),
    MIN_EVAL_INTERVAL("strategy.min-eval-interval-ms", "策略评估最小间隔", Type.INTEGER, "1000", "60000"),
    BOT_TOKEN("telegram.bot-token", "Bot Token", Type.SECRET, null, null),
    CHAT_ID("telegram.chat-id", "Chat ID", Type.TEXT, null, null);

    public enum Type { BOOLEAN, DECIMAL, INTEGER, SECRET, TEXT }

    /** 发送方把 token 拼进 URL、把 chat id 拼进 JSON，字符必须受限 */
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9:_-]{10,200}");
    private static final Pattern CHAT = Pattern.compile("-?\\d{1,20}|@[A-Za-z0-9_]{3,64}");

    public final String key;
    /** 错误提示里用的名称 */
    public final String label;
    public final Type type;
    public final String min;
    public final String max;

    TradingConfigKey(String key, String label, Type type, String min, String max) {
        this.key = key;
        this.label = label;
        this.type = type;
        this.min = min;
        this.max = max;
    }

    public static Optional<TradingConfigKey> of(String key) {
        for (TradingConfigKey k : values()) {
            if (k.key.equals(key)) return Optional.of(k);
        }
        return Optional.empty();
    }

    /**
     * 校验并归一化页面提交的值（密钥项传明文）。
     *
     * @throws IllegalArgumentException 不合格；异常信息不含提交的值
     */
    public String normalize(String raw) {
        String value = raw == null ? "" : raw.trim();
        switch (type) {
            case BOOLEAN -> {
                if (!value.equals("true") && !value.equals("false")) {
                    throw new IllegalArgumentException(label + " 必须是 true 或 false");
                }
                return value;
            }
            case DECIMAL, INTEGER -> {
                BigDecimal number;
                try {
                    // 限制长度，避免超长指数写法
                    if (value.length() > 20) throw new NumberFormatException();
                    number = new BigDecimal(value);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(label + " 必须是数字");
                }
                if (number.compareTo(new BigDecimal(min)) < 0 || number.compareTo(new BigDecimal(max)) > 0) {
                    throw new IllegalArgumentException(label + " 必须在 " + min + "～" + max + " 之间");
                }
                if (type == Type.INTEGER && number.stripTrailingZeros().scale() > 0) {
                    throw new IllegalArgumentException(label + " 必须是整数");
                }
                return number.stripTrailingZeros().toPlainString();
            }
            case SECRET -> {
                if (!TOKEN.matcher(value).matches()) {
                    throw new IllegalArgumentException(label + " 格式不对");
                }
                return value;
            }
            default -> {
                if (!CHAT.matcher(value).matches()) {
                    throw new IllegalArgumentException(label + " 应为数字 ID 或 @频道名");
                }
                return value;
            }
        }
    }
}
