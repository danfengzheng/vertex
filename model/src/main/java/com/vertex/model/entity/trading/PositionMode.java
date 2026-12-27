package com.vertex.model.entity.trading;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 合约账户持仓模式（币安 positionSide/dual 查询结果）。
 * <ul>
 *   <li>{@code HEDGE}：双向持仓（Hedge/Dual Position Mode），多空分开持有。</li>
 *   <li>{@code ONE_WAY}：单向持仓（One-way Mode），多空互相抵消。</li>
 *   <li>{@code UNKNOWN}：查询失败，无法确定。</li>
 * </ul>
 */
@Getter
@AllArgsConstructor
public enum PositionMode {

    HEDGE("HEDGE", "双向持仓"),
    ONE_WAY("ONE_WAY", "单向持仓"),
    UNKNOWN("UNKNOWN", "查询失败");

    private final String code;
    private final String description;

    public boolean isHedge() {
        return this == HEDGE;
    }
}
