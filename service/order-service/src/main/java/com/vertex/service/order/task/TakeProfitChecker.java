package com.vertex.service.order.task;

import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionSide;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.service.impl.TradeExecutionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 单个持仓的止盈判断与平仓，由轮询（{@link StopLossTakeProfitTask}）和
 * 实时检查（{@link RealtimeStopLossMonitor}）共用，须在止损检查未触发后调用。
 * <p>仅在止损专用线程上调用，非线程安全。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "vertex.trading", name = "enabled", havingValue = "true")
public class TakeProfitChecker {

    /** 交易设置表的覆盖值；未部署时全部用 yaml */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.api.config.ITradingConfig tradingConfig = com.vertex.api.config.ITradingConfig.YAML_ONLY;

    private final TradeExecutionService tradeExecutionService;
    private final StrategyRefMapper strategyRefMapper;
    private final TradingProperties tradingProperties;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.service.order.service.impl.TpMakerService tpMaker;

    /** positionId → 最近一次止盈平仓尝试。与止损的重试间隔相互独立，止盈失败不会推迟止损 */
    private final Map<Long, Attempt> lastAttempt = new HashMap<>();

    private record Attempt(int stage, long endedAt) {}

    /**
     * 检查止盈，触发则平仓。分阶段止盈（size1 > 0）优先于单级止盈：
     * Σ size = 100% 时末档全平；Σ size < 100% 时剩余仓位由止损族接管退出。
     *
     * @param currentPrice 最新价
     * @param bestPrice    需要覆盖的最有利价格（SHORT 为最低价，LONG 为最高价）；轮询时等于 currentPrice
     * @return true 表示已触及止盈
     */
    public boolean checkTakeProfit(Position position, BigDecimal currentPrice, BigDecimal bestPrice) {
        boolean isShort = position.getSide() == PositionSide.SHORT;
        Strategy strategy = position.getStrategyId() != null
                ? strategyRefMapper.selectById(position.getStrategyId()) : null;
        if (strategy != null && isStagedTpEnabled(strategy)) {
            return handleStagedTakeProfit(position, currentPrice, bestPrice, isShort, strategy);
        }
        BigDecimal takeProfit = position.getTakeProfit();
        if (takeProfit == null || !reached(takeProfit, currentPrice, bestPrice, isShort)) {
            return false;
        }
        // 止盈挂单刚核实有效时由它成交，否则按市价止盈
        if (tpMaker != null && tpMaker.covers(position)) return false;
        log.info("[TP] Take profit triggered: {} {} side={} currentPrice={} bestPrice={} takeProfit={}",
                position.getExchange(), position.getSymbol(), position.getSide(),
                currentPrice, bestPrice, takeProfit);
        closeAll(position);
        return true;
    }

    /** 清理已平仓持仓的重试记录 */
    void retainOnly(Collection<Position> openPositions) {
        lastAttempt.keySet().retainAll(
                openPositions.stream().map(Position::getId).collect(Collectors.toSet()));
    }

    /**
     * 最新价到达止盈价，或两次推送之间曾触及且最新价回吐不超过允许幅度。
     * 平仓按市价成交，回吐过多时宁可继续持有，避免以远差于止盈价的价格离场。
     */
    private boolean reached(BigDecimal trigger, BigDecimal currentPrice, BigDecimal bestPrice, boolean isShort) {
        if (isShort ? currentPrice.compareTo(trigger) <= 0 : currentPrice.compareTo(trigger) >= 0) {
            return true;
        }
        boolean touched = isShort ? bestPrice.compareTo(trigger) <= 0 : bestPrice.compareTo(trigger) >= 0;
        if (!touched) return false;
        BigDecimal maxPullback = trigger.multiply(tradingConfig.current()
                        .realtimeTpMaxPullbackPct(tradingProperties.getRealtimeTpMaxPullbackPct()))
                .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
        return currentPrice.subtract(trigger).abs().compareTo(maxPullback) <= 0;
    }

    private void closeAll(Position position) {
        attempt(position, () -> {
            tradeExecutionService.executeClose(position);
            tradeExecutionService.applyShortCooldown(position.getStrategyId());
        });
    }

    /** 同一档位平仓未成功（或成交未回报）时，间隔一个轮询周期再试 */
    private void attempt(Position position, Runnable close) {
        int stage = position.getTakeProfitStage() == null ? 0 : position.getTakeProfitStage();
        Attempt last = lastAttempt.get(position.getId());
        long minGapNanos = tradingProperties.getSlTpCheckInterval() * 1_000_000L;
        if (last != null && last.stage() == stage && System.nanoTime() - last.endedAt() < minGapNanos) {
            log.debug("[TP] Position {} close attempted recently, waiting before retry", position.getId());
            return;
        }
        try {
            close.run();
        } finally {
            lastAttempt.put(position.getId(), new Attempt(stage, System.nanoTime()));
        }
    }

    /**
     * 是否启用了分阶段止盈：size1 > 0 即启用，启用后与 takeProfitPct / atrTakeProfitMultiplier 互斥。
     */
    private boolean isStagedTpEnabled(Strategy s) {
        return s.getTakeProfitSize1() != null
                && s.getTakeProfitSize1().compareTo(BigDecimal.ZERO) > 0
                && s.getTakeProfitPct1() != null
                && s.getTakeProfitPct1().compareTo(BigDecimal.ZERO) > 0;
    }

    /**
     * 处理分阶段止盈：检查下一档是否触达，若触达则部分平 / 末档扫尾。
     * 「一次扫描只推进一级」：单根 K 线穿越多档时分多轮处理，避免跨阶段状态耦合。
     *
     * @return 本轮是否触发了平仓动作（true = 已触发，外层 triggered 置 true）
     */
    private boolean handleStagedTakeProfit(Position position, BigDecimal currentPrice, BigDecimal bestPrice,
                                            boolean isShort, Strategy strategy) {
        int currentStage = position.getTakeProfitStage() == null ? 0 : position.getTakeProfitStage();
        // 收集已配置的档（pct & size 均 > 0，且必须是连续前缀）
        List<BigDecimal> pcts  = new ArrayList<>(3);
        List<BigDecimal> sizes = new ArrayList<>(3);
        appendStageIfConfigured(pcts, sizes, strategy.getTakeProfitPct1(), strategy.getTakeProfitSize1());
        if (!pcts.isEmpty()) {
            appendStageIfConfigured(pcts, sizes, strategy.getTakeProfitPct2(), strategy.getTakeProfitSize2());
        }
        if (pcts.size() == 2) {
            appendStageIfConfigured(pcts, sizes, strategy.getTakeProfitPct3(), strategy.getTakeProfitSize3());
        }
        int totalStages = pcts.size();
        if (currentStage >= totalStages) return false;   // 全部档已触发完毕（理论上仓位已平）

        int nextStage = currentStage + 1;
        BigDecimal nextPct = pcts.get(currentStage)
                .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
        BigDecimal entry = position.triggerBasePrice();
        BigDecimal trigger = isShort
                ? entry.multiply(BigDecimal.ONE.subtract(nextPct))
                : entry.multiply(BigDecimal.ONE.add(nextPct));

        if (!reached(trigger, currentPrice, bestPrice, isShort)) return false;

        boolean isLastConfigured = (nextStage == totalStages);
        BigDecimal sumSize = BigDecimal.ZERO;
        for (BigDecimal s : sizes) sumSize = sumSize.add(s);
        boolean sumIsFull = sumSize.compareTo(BigDecimal.valueOf(100)) >= 0;

        // 末档扫尾条件：是最后已配置档 + Σ ≥ 100% → 调 executeClose 平剩余全部；
        // 否则按 size_i × initialQuantity 计算 partialQty 走 executePartialClose
        if (isLastConfigured && sumIsFull) {
            log.info("[Staged TP] Last stage sweep: position={} stage {}->{} price={} trigger={}",
                    position.getId(), currentStage, nextStage, currentPrice, trigger);
            // 末档扫尾相当于整个 TP 全平，和单级 TP 一样触发冷静期
            closeAll(position);
            return true;
        }

        BigDecimal initialQty = position.getInitialQuantity() != null
                ? position.getInitialQuantity() : position.getQuantity();
        BigDecimal sizePct = sizes.get(currentStage)
                .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
        BigDecimal partialQty = initialQty.multiply(sizePct)
                .setScale(10, RoundingMode.HALF_UP);

        log.info("[Staged TP] Stage {}->{} triggered: position={} pct={}% size={}% price={} trigger={} partialQty={}",
                currentStage, nextStage, position.getId(),
                pcts.get(currentStage), sizes.get(currentStage),
                currentPrice, trigger, partialQty);

        attempt(position, () -> tradeExecutionService.executePartialClose(position, partialQty, nextStage));
        return true;
    }

    private void appendStageIfConfigured(List<BigDecimal> pcts, List<BigDecimal> sizes,
                                          BigDecimal pct, BigDecimal size) {
        if (pct != null && pct.compareTo(BigDecimal.ZERO) > 0
                && size != null && size.compareTo(BigDecimal.ZERO) > 0) {
            pcts.add(pct);
            sizes.add(size);
        }
    }
}
