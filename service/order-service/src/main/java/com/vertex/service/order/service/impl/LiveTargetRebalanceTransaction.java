package com.vertex.service.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.TargetRebalance;
import com.vertex.model.entity.strategy.TargetState;
import com.vertex.model.entity.trading.Order;
import com.vertex.model.entity.trading.OrderSide;
import com.vertex.model.entity.trading.OrderStatus;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionSide;
import com.vertex.model.entity.trading.PositionStatus;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.mapper.TargetRebalanceMapper;
import com.vertex.service.order.mapper.TargetStateMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;

/**
 * TARGET 实盘调仓的数据库事务边界。事务里<b>不调用交易所</b>。
 * <ol>
 *   <li>{@link #prepare}（事务一）：写订单（SUBMITTED + 自定义订单号）和 {@code stg_target_state} 的
 *       pending 字段。不动持仓、档数、last_bar_time。</li>
 *   <li>{@link #settle}（事务二）：抢占订单终态，同一事务里更新持仓、止损价、档数、last_bar_time、
 *       调仓记录并清空 pending。任一步失败全部回滚，订单仍是 SUBMITTED。
 *       下单后、核实 pending、止损线程核实三处共用。</li>
 * </ol>
 * 状态一律在事务内重新读取，不使用调用方手里的旧对象。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LiveTargetRebalanceTransaction {

    /** 自定义订单号前缀：与 vxo（开仓）/ vxc（平仓）区分 */
    static final String ORDER_ID_PREFIX = "vxt";
    static final String REASON_REBALANCE = "REBALANCE";
    static final String STATUS_SUCCESS = "SUCCESS";
    static final String STATUS_PARTIAL = "PARTIAL";
    static final String STATUS_SKIPPED = "SKIPPED";
    static final String STATUS_FAILED = "FAILED";
    /** 加仓被明确拒绝的次数上限 */
    static final int MAX_INCREASE_ATTEMPTS = 3;
    private static final long[] INCREASE_RETRY_SECONDS = {60};
    private static final long[] REDUCE_RETRY_SECONDS = {60, 120, 300};
    private static final int QTY_SCALE = 10;

    private final OrderMapper orderMapper;
    private final TargetStateMapper targetStateMapper;
    private final TargetRebalanceMapper targetRebalanceMapper;
    private final PositionManagementService positionManagementService;
    private final PositionMapper positionMapper;
    private final OrderSettlementService settlement;

    /** 本次调仓的依据；随 pending 字段落库，进程重启后能还原 */
    record Plan(long barTime, int fromLevel, int rawLevel, int toLevel, boolean locked,
                BigDecimal equity, Long prePositionId) {
    }

    /** settle 的结果 */
    record Settlement(boolean applied, boolean closeExtra, boolean filled, boolean fullyFilled,
                      boolean gaveUp, int attempts, Long prePositionId) {
        static final Settlement SKIPPED = new Settlement(false, false, false, false, false, 0, null);
    }

    /** 事务一。order 由调用方填好除 id / clientOrderId / status 以外的字段 */
    @Transactional(rollbackFor = Exception.class)
    public void prepare(Order order, Plan plan) {
        Loaded loaded = load(order.getStrategyId());
        TargetState state = loaded.state();
        if (state.getPendingOrderId() != null) {
            throw new TargetRetryException("策略已有未确认订单 " + state.getPendingOrderId());
        }
        order.setStatus(OrderStatus.SUBMITTED);
        orderMapper.insert(order);
        order.setClientOrderId(ORDER_ID_PREFIX + order.getId());
        orderMapper.updateById(order);

        resetRetryIfChanged(state, plan.barTime(), plan.toLevel());
        state.setPendingOrderId(order.getId());
        state.setPendingBarTime(plan.barTime());
        state.setPendingFromLevel(plan.fromLevel());
        state.setPendingRawLevel(plan.rawLevel());
        state.setPendingToLevel(plan.toLevel());
        state.setPendingLocked(plan.locked());
        state.setPendingEquity(plan.equity());
        state.setPendingPrePositionId(plan.prePositionId());
        save(state, loaded.isNew());
    }

    /**
     * 事务二。result 为已经得到最终结果的订单：FILLED（filledQuantity 是真实成交量）或 REJECTED（零成交）。
     */
    @Transactional(rollbackFor = Exception.class)
    public Settlement settle(Strategy strategy, Order result) {
        // 有成交时与终态一起标记手续费待记：事务提交后退出，由轮询任务补记
        boolean hasFill = result.getStatus() == OrderStatus.FILLED && result.getFilledQuantity() != null
                && result.getFilledQuantity().signum() > 0;
        result.setFeePending(hasFill ? Boolean.TRUE : null);
        if (!settlement.claimResult(result)) {
            result.setFeePending(null);
            log.info("[Target] 策略 [{}] 订单 {} 已被其他线程结算，跳过", strategy.getName(), result.getId());
            return Settlement.SKIPPED;
        }
        TargetState state = targetStateMapper.selectById(strategy.getId());
        if (state == null || !result.getId().equals(state.getPendingOrderId())) {
            // 回滚抢占：订单保持 SUBMITTED，不能在没有入账的情况下变成终态
            throw new IllegalStateException("订单 " + result.getId() + " 不是策略 " + strategy.getId()
                    + " 当前的未确认订单，放弃入账");
        }
        Plan plan = new Plan(
                state.getPendingBarTime(),
                state.getPendingFromLevel(),
                state.getPendingRawLevel(),
                state.getPendingToLevel(),
                Boolean.TRUE.equals(state.getPendingLocked()),
                state.getPendingEquity(),
                state.getPendingPrePositionId());
        boolean increase = !result.isReduceOnly();
        BigDecimal filled = result.getStatus() == OrderStatus.FILLED && result.getFilledQuantity() != null
                ? result.getFilledQuantity() : BigDecimal.ZERO;
        clearPending(state);

        if (filled.signum() <= 0) {
            boolean gaveUp = reject(state, plan, result.getId(), increase, result.getErrorMsg());
            save(state, false);
            return new Settlement(true, false, false, false, gaveUp, state.getAttempts(), plan.prePositionId());
        }

        boolean fully = filled.compareTo(result.getQuantity()) >= 0;
        // 必须在 updatePosition 之前判断：加仓入账会改动持仓
        boolean extra = increase && prePositionClosed(result, plan.prePositionId());
        boolean newPosition = increase && openPosition(strategy) == null;
        positionManagementService.updatePosition(result);
        clearRetry(state);

        // 手续费记到本单成交进入（加仓）或平掉（减仓 / 全平）的持仓
        Position booked = increase ? openPosition(strategy) : null;
        Long feePositionId = increase ? (booked == null ? null : booked.getId()) : plan.prePositionId();
        if (feePositionId != null) {
            result.setFeePositionId(feePositionId);
            orderMapper.update(null, new LambdaUpdateWrapper<Order>()
                    .eq(Order::getId, result.getId())
                    .set(Order::getFeePositionId, feePositionId));
        }

        if (increase) {
            Position position = openPosition(strategy);
            if (position == null) {
                throw new IllegalStateException("TARGET 加仓后没有找到持仓，strategy=" + strategy.getId());
            }
            if (newPosition && strategy.getCreateBy() != null) {
                // 后台线程没有登录用户，持仓归属策略创建者，否则页面按数据隔离看不到
                positionMapper.update(null, new LambdaUpdateWrapper<Position>()
                        .eq(Position::getId, position.getId())
                        .set(Position::getCreateBy, strategy.getCreateBy()));
            }
            updateStop(strategy, position);
        }

        String status = fully ? STATUS_SUCCESS : STATUS_PARTIAL;
        String message = null;
        if (extra) {
            log.warn("[Target] 策略 [{}] 加仓前持仓已被平掉，多出的 {} 需要全平", strategy.getName(), filled);
            state.setExecutedLevel(0);
            state.setStopLocked(true);
            state.setLastBarTime(plan.barTime());
            state.setCloseExtra(true);
            message = "加仓前持仓已被平掉，多出仓位立即全平";
        } else if (increase || fully) {
            state.setExecutedLevel(plan.toLevel());
            state.setStopLocked(plan.locked());
            state.setLastBarTime(plan.barTime());
            if (!fully) message = "加仓部分成交，差额 " + result.getQuantity().subtract(filled).toPlainString() + " 不补";
        } else {
            message = "平仓部分成交，继续平剩余";
        }
        if (!increase && openPosition(strategy) == null) {
            state.setCloseExtra(false);
        }
        save(state, false);
        record(strategy.getId(), plan, increase ? filled : filled.negate(), result.getFilledPrice(),
                result.getId(), state.getExecutedLevel(), status, message);
        return new Settlement(true, extra, true, fully, false, 0, plan.prePositionId());
    }

    /** 不需要下单时推进 last_bar_time / 锁定状态 */
    @Transactional(rollbackFor = Exception.class)
    public void advance(Long strategyId, int executedLevel, boolean locked, long barTime) {
        Loaded loaded = load(strategyId);
        TargetState state = loaded.state();
        state.setExecutedLevel(executedLevel);
        state.setStopLocked(locked);
        state.setLastBarTime(barTime);
        clearRetry(state);
        save(state, loaded.isNew());
    }

    /** 加仓低于最小额：不下单、不动档数、推进 last_bar_time、写 SKIPPED */
    @Transactional(rollbackFor = Exception.class)
    public void skip(Long strategyId, Plan plan, String message) {
        Loaded loaded = load(strategyId);
        TargetState state = loaded.state();
        state.setExecutedLevel(plan.fromLevel());
        state.setStopLocked(plan.locked());
        state.setLastBarTime(plan.barTime());
        clearRetry(state);
        save(state, loaded.isNew());
        record(strategyId, plan, BigDecimal.ZERO, null, null, plan.fromLevel(), STATUS_SKIPPED, message);
    }

    /** 写订单之前就确定发不出去（账户设置失败等）：按拒单计数。返回 true 表示本根放弃 */
    @Transactional(rollbackFor = Exception.class)
    public boolean rejectBeforeOrder(Long strategyId, Plan plan, String message) {
        Loaded loaded = load(strategyId);
        TargetState state = loaded.state();
        resetRetryIfChanged(state, plan.barTime(), plan.toLevel());
        boolean gaveUp = reject(state, plan, null, true, message);
        save(state, loaded.isNew());
        return gaveUp;
    }

    /** pending 指向的订单已经不是 SUBMITTED（或不存在）时清掉；仍指向它才清 */
    @Transactional(rollbackFor = Exception.class)
    public void clearStalePending(Long strategyId, Long orderId) {
        TargetState state = targetStateMapper.selectById(strategyId);
        if (state == null || !Objects.equals(orderId, state.getPendingOrderId())) return;
        Order order = orderMapper.selectById(orderId);
        if (order != null && order.getStatus() == OrderStatus.SUBMITTED) return;
        clearPending(state);
        save(state, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public void clearCloseExtra(Long strategyId) {
        TargetState state = targetStateMapper.selectById(strategyId);
        if (state == null) return;
        state.setCloseExtra(false);
        clearRetry(state);
        save(state, false);
    }

    // ─── 内部 ─────────────────────────────────────────────

    private record Loaded(TargetState state, boolean isNew) {
    }

    private Loaded load(Long strategyId) {
        TargetState state = targetStateMapper.selectById(strategyId);
        boolean isNew = state == null;
        if (isNew) {
            state = new TargetState();
            state.setStrategyId(strategyId);
        }
        if (state.getExecutedLevel() == null) state.setExecutedLevel(0);
        if (state.getStopLocked() == null) state.setStopLocked(false);
        if (state.getAttempts() == null) state.setAttempts(0);
        if (state.getCloseExtra() == null) state.setCloseExtra(false);
        return new Loaded(state, isNew);
    }

    /** 零成交：不推进档数；加仓第 3 次放弃本根，否则记下次重试时间 */
    private boolean reject(TargetState state, Plan plan, Long orderId, boolean increase, String reason) {
        int attempts = state.getAttempts() + 1;
        state.setAttempts(attempts);
        state.setRetryBarTime(plan.barTime());
        state.setRetryLevel(plan.toLevel());
        if (increase && attempts >= MAX_INCREASE_ATTEMPTS) {
            state.setNextRetryTime(null);
            state.setLastBarTime(plan.barTime());
            state.setStopLocked(plan.locked());
            record(state.getStrategyId(), plan, BigDecimal.ZERO, null, orderId, state.getExecutedLevel(),
                    STATUS_FAILED, "加仓连续被拒 " + attempts + " 次，本根放弃: " + reason);
            return true;
        }
        long[] delays = increase ? INCREASE_RETRY_SECONDS : REDUCE_RETRY_SECONDS;
        state.setNextRetryTime(LocalDateTime.now(ZoneOffset.UTC)
                .plusSeconds(delays[Math.min(attempts, delays.length) - 1]));
        return false;
    }

    private static void resetRetryIfChanged(TargetState state, long barTime, int level) {
        if (!Objects.equals(state.getRetryBarTime(), barTime) || !Objects.equals(state.getRetryLevel(), level)) {
            clearRetry(state);
            state.setRetryBarTime(barTime);
            state.setRetryLevel(level);
        }
    }

    private static void clearRetry(TargetState state) {
        state.setAttempts(0);
        state.setNextRetryTime(null);
        state.setRetryBarTime(null);
        state.setRetryLevel(null);
    }

    private static void clearPending(TargetState state) {
        state.setPendingOrderId(null);
        state.setPendingBarTime(null);
        state.setPendingFromLevel(null);
        state.setPendingRawLevel(null);
        state.setPendingToLevel(null);
        state.setPendingLocked(null);
        state.setPendingEquity(null);
        state.setPendingPrePositionId(null);
    }

    /**
     * 加仓前的持仓是否已被平掉。依据都在数据库里，任何一步重启后都成立：
     * <ul>
     *   <li>事务一记下的加仓前持仓已不是 OPEN；或</li>
     *   <li>加仓订单之后出现过全平单（止损 / 人工平仓），已成交或结果未知。结果未知时本地持仓仍是 OPEN，
     *       但多出的这部分同样必须平掉。</li>
     * </ul>
     * 从 0 开仓（加仓前没有持仓）不算。
     */
    private boolean prePositionClosed(Order add, Long prePositionId) {
        if (prePositionId == null) return false;
        Position before = positionManagementService.getById(prePositionId);
        if (before == null || before.getStatus() != PositionStatus.OPEN) return true;
        Long closes = orderMapper.selectCount(new LambdaQueryWrapper<Order>()
                .eq(Order::getStrategyId, add.getStrategyId())
                .eq(Order::getAccountId, add.getAccountId())
                .eq(Order::getSymbol, add.getSymbol())
                .eq(Order::getSide, OrderSide.SELL)
                .eq(Order::isReduceOnly, true)
                .eq(Order::isPartialClose, false)
                .in(Order::getStatus, OrderStatus.SUBMITTED, OrderStatus.FILLED)
                .gt(Order::getId, add.getId()));
        return closes != null && closes > 0;
    }

    private void updateStop(Strategy strategy, Position position) {
        BigDecimal pct = strategy.getStopLossPct();
        if (pct == null || pct.signum() <= 0) return;
        BigDecimal ratio = pct.divide(TargetRebalanceTransaction.HUNDRED, 10, RoundingMode.HALF_UP);
        BigDecimal stop = position.getEntryPrice()
                .multiply(BigDecimal.ONE.subtract(ratio))
                .setScale(8, RoundingMode.HALF_UP);
        position.setStopLoss(stop);
        positionManagementService.updateStopLossOnly(position);
        log.info("[Target] 策略 [{}] 持仓 {} 止损价更新为 {}（均价 {}，止损 {}%）",
                strategy.getName(), position.getId(), stop, position.getEntryPrice(), pct);
    }

    private Position openPosition(Strategy strategy) {
        return positionManagementService.findOpenPosition(strategy.getId(), strategy.getAccountId(),
                strategy.getExchange(), strategy.getSymbol(), PositionSide.LONG);
    }

    private void save(TargetState state, boolean isNew) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        state.setUpdateTime(now);
        if (isNew) {
            state.setCreateTime(now);
            targetStateMapper.insert(state);
        } else {
            targetStateMapper.updateById(state);
        }
    }

    /**
     * (strategy_id, bar_time) 唯一：同一根 K 线的多次成交累计成一条（净数量、加权均价、最后订单号）。
     * 已有成交的记录不会被后来的 FAILED / SKIPPED 盖成“没有成交”。
     */
    private void record(Long strategyId, Plan plan, BigDecimal signedQty, BigDecimal price,
                        Long orderId, int toLevel, String status, String message) {
        TargetRebalance row = targetRebalanceMapper.selectOne(new LambdaQueryWrapper<TargetRebalance>()
                .eq(TargetRebalance::getStrategyId, strategyId)
                .eq(TargetRebalance::getBarTime, plan.barTime()));
        if (row == null) {
            row = new TargetRebalance();
            row.setStrategyId(strategyId);
            row.setBarTime(plan.barTime());
            row.setReason(REASON_REBALANCE);
            row.setFromLevel(plan.fromLevel());
            row.setTargetLevel(plan.toLevel());
            row.setToLevel(toLevel);
            row.setQuantity(signedQty.setScale(QTY_SCALE, RoundingMode.HALF_UP));
            row.setPrice(price);
            row.setEquity(plan.equity() == null ? null : plan.equity().setScale(QTY_SCALE, RoundingMode.HALF_UP));
            row.setOrderId(orderId);
            row.setStatus(status);
            row.setMessage(truncate(message));
            row.setCreateTime(LocalDateTime.now(ZoneOffset.UTC));
            targetRebalanceMapper.insert(row);
            return;
        }
        boolean hadFill = row.getQuantity() != null && row.getPrice() != null;
        boolean hasFill = signedQty.signum() != 0;
        row.setToLevel(toLevel);
        if (hasFill) {
            row.setPrice(weightedPrice(row, signedQty.abs(), price));
            row.setQuantity((row.getQuantity() == null ? BigDecimal.ZERO : row.getQuantity()).add(signedQty));
            row.setOrderId(orderId);
            row.setStatus(status);
        } else {
            row.setStatus(hadFill ? STATUS_PARTIAL : status);
            if (orderId != null) row.setOrderId(orderId);
        }
        row.setMessage(truncate(message));
        // 按 id 更新时 null 字段会被跳过，说明需要能清空
        targetRebalanceMapper.update(row, new LambdaUpdateWrapper<TargetRebalance>()
                .eq(TargetRebalance::getId, row.getId())
                .set(row.getMessage() == null, TargetRebalance::getMessage, null));
    }

    private static BigDecimal weightedPrice(TargetRebalance row, BigDecimal newQty, BigDecimal newPrice) {
        BigDecimal oldQty = row.getQuantity() == null ? BigDecimal.ZERO : row.getQuantity().abs();
        BigDecimal oldPrice = row.getPrice();
        if (oldPrice == null || oldQty.signum() <= 0) return newPrice;
        if (newPrice == null) return oldPrice;
        return oldPrice.multiply(oldQty).add(newPrice.multiply(newQty))
                .divide(oldQty.add(newQty), 10, RoundingMode.HALF_UP);
    }

    private static String truncate(String message) {
        return message == null || message.length() <= 500 ? message : message.substring(0, 500);
    }
}
