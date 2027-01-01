package com.vertex.service.strategy.backtest;

import com.vertex.common.core.GlobalError;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.strategy.BacktestConfigDTO;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyTp;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.service.quote.source.rest.BinanceFuturesHistoryClient;
import com.vertex.service.strategy.mapper.StrategyTpMapper;
import org.springframework.jdbc.BadSqlGrammarException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 回测里的止盈挂单：限价单挂在合约上，合约价穿过挂单价 1 个 tick 才算成交，
 * 按挂单价成交、无滑点、收 maker 费。止损和信号仍按现货判断。
 */
final class BacktestTakeProfitMaker {

    static final String MAKER = "MAKER";
    static final String TAKER = "TAKER";
    static final BigDecimal DEFAULT_FEE = new BigDecimal("0.0002");
    private static final BigDecimal MAX_FEE = new BigDecimal("0.01");

    private BacktestTakeProfitMaker() {
    }

    /**
     * @param feeRate 挂单费率；null 表示本次按市价止盈
     * @param note    策略开关开着但没按挂单回测的原因
     */
    record Plan(BigDecimal feeRate, String note) {
        boolean on() {
            return feeRate != null;
        }
    }

    /** 决定本次是否按挂单回测。显式要求但不适用时报错；跟随策略开关时不适用则按市价并说明原因 */
    static Plan plan(BacktestConfigDTO config, Strategy strategy, StrategyTpMapper switches) {
        BigDecimal explicitFee = config.getMakerFeeRate();
        if (explicitFee != null && (explicitFee.signum() < 0 || explicitFee.compareTo(MAX_FEE) > 0)) {
            throw error("maker 手续费率应在 0～0.01 之间");
        }
        if (Boolean.FALSE.equals(config.getTpMaker())) return new Plan(null, null);
        boolean explicit = Boolean.TRUE.equals(config.getTpMaker());
        StrategyTp row = findSwitch(switches, strategy.getId());
        if (!explicit && (row == null || !Integer.valueOf(1).equals(row.getEnabled()))) {
            return new Plan(null, null);
        }
        String unsupported = unsupported(strategy);
        if (unsupported != null) {
            if (explicit) throw error("无法按止盈挂单回测：" + unsupported);
            return new Plan(null, "策略打开了止盈挂单，但" + unsupported + "，本次按市价止盈回测");
        }
        BigDecimal fee = explicitFee != null ? explicitFee
                : row != null && row.getMakerFeeRate() != null ? row.getMakerFeeRate() : DEFAULT_FEE;
        return new Plan(fee, null);
    }

    private static String unsupported(Strategy s) {
        if (StrategyType.isTarget(s.getStrategyType())) return "只支持信号类策略";
        if (s.getLeverage() == null || s.getLeverage() <= 1) return "回测按现货处理（杠杆不大于 1）";
        if (positive(s.getTakeProfitSize1()) && positive(s.getTakeProfitPct1())) return "不支持分阶段止盈";
        if (s.getTakeProfitPct() == null && !positive(s.getAtrTakeProfitMultiplier())) return "策略没有配置止盈";
        return null;
    }

    private static boolean positive(BigDecimal v) {
        return v != null && v.signum() > 0;
    }

    private static StrategyTp findSwitch(StrategyTpMapper switches, Long strategyId) {
        if (switches == null) return null;
        try {
            return switches.selectById(strategyId);
        } catch (BadSqlGrammarException e) {
            return null; // 没执行 V57
        }
    }

    /** 判成交需要的合约数据 */
    record Market(Map<Long, KLine> bars, BigDecimal tick, BigDecimal feeRate) {

        /** 换算到合约口径（开仓价 × 同样的比例）再对齐价格步长，与实盘 TpMakerService.makerPrice 一致 */
        BigDecimal price(BigDecimal takeProfit, BigDecimal entryPrice, BigDecimal triggerBase, boolean isShort) {
            return takeProfit.multiply(entryPrice).divide(triggerBase, 10, RoundingMode.HALF_UP).divide(tick, 0, isShort ? RoundingMode.DOWN : RoundingMode.CEILING).multiply(tick);
        }

        /** 当根合约价是否穿过挂单价至少 1 个 tick；缺这根合约 K 线时无法确认，按未成交 */
        boolean crossed(long openTime, BigDecimal price, boolean isShort) {
            KLine bar = bars.get(openTime);
            if (bar == null) return false;
            return isShort
                    ? bar.getLow() != null && bar.getLow().compareTo(price.subtract(tick)) <= 0
                    : bar.getHigh() != null && bar.getHigh().compareTo(price.add(tick)) >= 0;
        }
    }

    /** 加载失败一律报错，不退回现货价、不改跑市价版 */
    static Market load(BinanceFuturesHistoryClient client, BacktestFuturesData.FuturesData futures,
                       Strategy strategy, long startTime, List<KLine> mainKlines, Set<Long> filledOpenTimes,
                       BigDecimal feeRate) {
        if (client == null || !BacktestFuturesData.SOURCE_FUTURES.equals(futures.source())) {
            throw error("开启了止盈挂单回测，但没有可用的合约数据，无法判断挂单是否成交。"
                    + "请检查合约行情接口，或关闭止盈挂单后再回测");
        }
        KLineInterval interval = strategy.getInterval();
        List<Long> openTimes = mainKlines.stream()
                .filter(k -> k.getOpenTime() >= startTime && !Boolean.FALSE.equals(k.getClosed()))
                .map(KLine::getOpenTime)
                .filter(t -> !filledOpenTimes.contains(t))
                .toList();
        Map<Long, KLine> bars;
        try {
            bars = client.bars(strategy.getSymbol(), interval, openTimes);
        } catch (Exception e) {
            throw error("取不到合约最高最低价，无法按止盈挂单回测：" + e.getMessage());
        }
        BigDecimal tick;
        try {
            tick = client.tickSize(strategy.getSymbol());
        } catch (Exception e) {
            throw error("取不到合约价格步长 tickSize，无法按止盈挂单回测：" + e.getMessage());
        }
        if (tick == null || tick.signum() <= 0) throw error("合约价格步长 tickSize 无效");
        return new Market(bars, tick, feeRate);
    }

    private static BizException error(String message) {
        return new BizException(GlobalError.PARAM_ERROR.getCode(), message);
    }
}
