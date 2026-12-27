package com.vertex.model.entity.strategy;

/**
 * 资金基数（仓位计算的资金基准）。
 * <ul>
 *   <li>{@code AVAILABLE}：按账户可用余额（默认，与历史行为一致）。</li>
 *   <li>{@code EQUITY}：按账户总权益（marginBalance = 钱包余额 + 未实现盈亏）。仅 LIVE + PERCENT 生效。</li>
 * </ul>
 * null 视为 AVAILABLE（数据库列默认值也是 AVAILABLE）。
 */
public enum CapitalBase {

    AVAILABLE,
    EQUITY;

    /** null 视为 AVAILABLE：历史数据和未指定字段的请求都按可用余额处理 */
    public static CapitalBase normalize(CapitalBase base) {
        return base == null ? AVAILABLE : base;
    }

    public static boolean isEquity(CapitalBase base) {
        return base == EQUITY;
    }
}
