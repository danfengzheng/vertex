package com.vertex.service.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.vertex.model.entity.strategy.StrategyTp;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.MarketType;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionStatus;
import com.vertex.model.entity.trading.TpOrder;
import com.vertex.model.entity.trading.TpOrder.State;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.mapper.StrategyTpRefMapper;
import com.vertex.service.order.mapper.TpOrderMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 持仓页的止盈挂单状态。只读，批量查询；查不出来（没执行 V57 等）时返回空，不影响持仓查询。
 */
@Slf4j
@Service
public class TpOrderStatusService {

    /** 交易设置表的覆盖值；未部署时全部用 yaml */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.api.config.ITradingConfig tradingConfig = com.vertex.api.config.ITradingConfig.YAML_ONLY;

    public static final String RESTING = "RESTING";
    public static final String MARKET = "MARKET";
    public static final String ABNORMAL = "ABNORMAL";

    /** 状态不明或数量对不上持续这么久才算异常 */
    private static final Duration ABNORMAL_AFTER = Duration.ofMinutes(1);
    /** 与挂单服务一致：连续第 3 次挂不上后停止重试 */
    private static final int REJECT_LIMIT = 3;

    @Autowired(required = false)
    private TpOrderMapper tpOrderMapper;
    @Autowired(required = false)
    private StrategyTpRefMapper strategyTpMapper;
    @Autowired
    private TradingProperties properties;

    /**
     * @param reason RESTING 时为空；否则 GATE_OFF / NOT_RESTING / UNKNOWN / QUANTITY_MISMATCH / REJECTED
     */
    public record Status(String status, String reason) {
    }

    /** 只返回适用挂单的持仓 */
    public Map<Long, Status> statuses(Collection<Position> positions) {
        if (tpOrderMapper == null || strategyTpMapper == null) return Map.of();
        List<Position> live = positions.stream()
                .filter(p -> p.getStatus() == PositionStatus.OPEN && p.getTradeMode() == ExecutionMode.LIVE
                        && p.getMarketType() == MarketType.USDM && p.getStrategyId() != null)
                .toList();
        if (live.isEmpty()) return Map.of();
        try {
            Map<Long, StrategyTp> switches = strategyTpMapper.selectBatchIds(
                            live.stream().map(Position::getStrategyId).collect(Collectors.toSet())).stream()
                    .collect(Collectors.toMap(StrategyTp::getStrategyId, s -> s));
            // 雪花 ID 递增，按 ID 倒序即从新到旧
            Map<Long, List<TpOrder>> rows = tpOrderMapper.selectList(new LambdaQueryWrapper<TpOrder>()
                            .in(TpOrder::getPositionId, live.stream().map(Position::getId).toList())
                            .orderByDesc(TpOrder::getId))
                    .stream().collect(Collectors.groupingBy(TpOrder::getPositionId));
            Map<Long, Status> result = new HashMap<>();
            for (Position position : live) {
                Status status = status(position, switches.get(position.getStrategyId()),
                        rows.getOrDefault(position.getId(), List.of()));
                if (status != null) result.put(position.getId(), status);
            }
            return result;
        } catch (RuntimeException e) {
            log.debug("[TpMaker] Position status unavailable: {}", e.getMessage());
            return Map.of();
        }
    }

    private Status status(Position position, StrategyTp config, List<TpOrder> rows) {
        TpOrder active = rows.stream().filter(r -> r.getActiveFlag() != null).findFirst().orElse(null);
        if (active == null) {
            if (config == null || !Integer.valueOf(1).equals(config.getEnabled())) return null;
            Long createdAt = TpMakerReconciler.createdAtMs(position);
            if (createdAt == null || config.getEnabledAtMs() == null || createdAt <= config.getEnabledAtMs()) {
                return null;
            }
            if (!tradingConfig.current().tpMakerLive(properties.isTpMakerLiveEnabled())) {
                return new Status(MARKET, "GATE_OFF");
            }
            boolean rejected = rows.size() >= REJECT_LIMIT
                    && rows.stream().limit(REJECT_LIMIT).allMatch(r -> r.getState() == State.REJECTED);
            return rejected ? new Status(ABNORMAL, "REJECTED") : new Status(MARKET, "NOT_RESTING");
        }
        boolean stale = active.getUpdateTime() != null && Duration.between(active.getUpdateTime(),
                LocalDateTime.now(ZoneOffset.UTC)).compareTo(ABNORMAL_AFTER) > 0;
        if (active.getState() == State.UNKNOWN) {
            return stale ? new Status(ABNORMAL, "UNKNOWN") : new Status(MARKET, "NOT_RESTING");
        }
        if (active.getState() != State.RESTING) return new Status(MARKET, "NOT_RESTING");
        if (!quantityMatches(position, active)) {
            return stale ? new Status(ABNORMAL, "QUANTITY_MISMATCH") : new Status(MARKET, "NOT_RESTING");
        }
        // 闸门关掉后残留的挂单会被撤，这期间市价止盈照常
        return tradingConfig.current().tpMakerLiveKnownOff(properties.isTpMakerLiveEnabled())
                ? new Status(MARKET, "GATE_OFF") : new Status(RESTING, null);
    }

    private static boolean quantityMatches(Position position, TpOrder row) {
        BigDecimal step = row.getStepSize();
        if (step == null || step.signum() <= 0 || position.getQuantity() == null) return true;
        BigDecimal held = position.getQuantity().divide(step, 0, RoundingMode.DOWN).multiply(step);
        return held.compareTo(row.getQuantity().subtract(row.getBookedQty())) == 0;
    }
}
