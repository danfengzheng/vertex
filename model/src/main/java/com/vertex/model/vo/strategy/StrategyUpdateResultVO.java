package com.vertex.model.vo.strategy;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 策略更新结果
 */
@Data
public class StrategyUpdateResultVO {

    /** true = 尚未保存：新止损价会立即平仓（或取不到现货价无法判断），需带 confirmStopTrigger 再提交 */
    private boolean confirmRequired;

    /** true = 现有持仓的止损价已改（confirmRequired 时为 false） */
    private boolean stopUpdated;

    /** 当前现货价；取不到或不涉及时为 null */
    private BigDecimal currentPrice;

    /** 新止损价；null 且 stopUpdated 表示止损价已清除 */
    private BigDecimal stopLoss;
}
