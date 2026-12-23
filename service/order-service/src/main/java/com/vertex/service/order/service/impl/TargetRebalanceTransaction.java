package com.vertex.service.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.vertex.api.trading.TargetBarLevel;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.TargetRebalance;
import com.vertex.model.entity.strategy.TargetState;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.ExchangeAccount;
import com.vertex.model.entity.trading.MarketType;
import com.vertex.model.entity.trading.Order;
import com.vertex.model.entity.trading.OrderSide;
import com.vertex.model.entity.trading.OrderStatus;
import com.vertex.model.entity.trading.OrderType;
import com.vertex.model.entity.trading.Position;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.mapper.TargetRebalanceMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.mapper.TargetStateMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;

/**
 * TARGET（4h 通道档位）调仓的事务边界。
 * <p>
 * {@link #apply} 整体在一个数据库事务里：订单、持仓、状态（{@code stg_target_state}）、
 * 调仓记录（{@code stg_target_rebalance}）要么全部提交，要么全部回滚。
 * 进程在事务提交前退出，数据库里什么都不会留下，下次按同一根 K 线重新调仓；
 * 提交后退出，四项数据已经一致。锁与重试由 {@link TargetPositionService} 负责，
 * 本类不做加锁、不发通知（通知在事务提交之后由调用方发送）。
 * </p>
 * <p>
 * 规则与 {@code TargetBacktestService} 的慢腿一致：
 * </p>
 * <ol>
 *   <li>已执行档数 &gt; 0 但没有持仓：说明被止损或人工平掉，档数记 0 并锁定。</li>
 *   <li>锁定期间目标为 0；某根 K 线档数为 0 时解锁，解锁的那次不开仓。</li>
 *   <li>中间各根 K 线只推进锁定/解锁状态，只按最后一根的档数调仓。</li>
 *   <li>目标与已执行档数相同：只更新 last_bar_time，不下单。</li>
 *   <li>总权益 = 初始资金 + 累计已实现盈亏 + 当前持仓未实现盈亏；
 *       数量 = 权益 × position_ratio × 杠杆 × 0.98 × (1 - 手续费率) × 档数 / 4 / 价格。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TargetRebalanceTransaction {

    static final BigDecimal AMOUNT_FACTOR = new BigDecimal("0.98");
    static final MathContext MC = MathContext.DECIMAL128;
    static final BigDecimal FOUR = new BigDecimal("4");
    static final BigDecimal HUNDRED = new BigDecimal("100");
    /** 模拟盘未配置初始资金时的沿用值，与 TradeExecutionService.getAvailableCapitalPaper 相同 */
    static final BigDecimal DEFAULT_INITIAL_CAPITAL = new BigDecimal("10000");
    /** 开仓/加仓单的最小成交额（计价币种），低于它视为数量过小 */
    static final BigDecimal MIN_ORDER_NOTIONAL = new BigDecimal("5");
    /** 持仓数量与目标数量的相对差异低于此比例（且绝对金额很小）时视为已到位，不再下单 */
    static final BigDecimal NOISE_RATIO = new BigDecimal("0.01");
    /** 订单与持仓数量列的小数位（decimal(30,10)） */
    private static final int QTY_SCALE = 10;
    private static final int PRICE_SCALE = 8;

    static final String REASON_REBALANCE = "REBALANCE";
    static final String STATUS_SUCCESS = "SUCCESS";

    private final StrategyRefMapper strategyRefMapper;
    private final PositionMapper positionMapper;
    private final OrderMapper orderMapper;
    private final TargetStateMapper targetStateMapper;
    private final TargetRebalanceMapper targetRebalanceMapper;
    private final PositionManagementService positionManagementService;
    private final PaperTradingService paperTradingService;
    private final ExchangeAccountServiceImpl accountService;

    /** 一次处理的结果；traded=false 表示没有下单（没有待处理的 K 线，或档位没变） */
    record Outcome(Order order, int fromLevel, int toLevel, boolean traded) {
        static final Outcome NOTHING = new Outcome(null, 0, 0, false);
    }

    /**
     * 处理一批未处理的 4h K 线（按时间升序，可包含已处理过的，会被自动忽略）。
     *
     * @param strategy 重新读取后的策略（调用方已确认启用、auto_trade=1、TARGET、PAPER）
     * @param levels   K 线时间及档数
     * @return 本次结果；需要重试时抛出异常并回滚
     */
    @Transactional(rollbackFor = Exception.class)
    public Outcome apply(Strategy strategy, List<TargetBarLevel> levels) {
        Long strategyId = strategy.getId();
        TargetState stored = targetStateMapper.selectById(strategyId);
        boolean isNewState = stored == null;
        TargetState state = stored != null ? stored : new TargetState();
        state.setStrategyId(strategyId);
        if (state.getExecutedLevel() == null) state.setExecutedLevel(0);
        if (state.getStopLocked() == null) state.setStopLocked(false);

        long lastBarTime = state.getLastBarTime() == null ? Long.MIN_VALUE : state.getLastBarTime();
        List<TargetBarLevel> pending = levels.stream()
                .filter(level -> level.barTime() > lastBarTime)
                .sorted(Comparator.comparingLong(TargetBarLevel::barTime))
                .toList();
        if (pending.isEmpty()) {
            return Outcome.NOTHING;
        }

        // 事务内重新读取持仓，看到的是与本次写入一致的数据
        Position position = openPosition(strategy);

        int executed = state.getExecutedLevel();
        boolean locked = state.getStopLocked();

        // 已执行档数 > 0 但没有持仓：被止损或人工平掉。不依赖平仓回调，进程中途退出也不会漏判。
        if (executed > 0 && position == null) {
            log.info("[Target] 策略 [{}] 已执行档数 {} 但没有持仓，判定为被止损或人工平掉：档数归零并锁定",
                    strategy.getName(), executed);
            executed = 0;
            locked = true;
        }

        // 中间各根只用来推进解锁；最后一根决定是否调仓
        int latestRaw = 0;
        for (int i = 0; i < pending.size(); i++) {
            int raw = pending.get(i).targetLevel();
            if (i == pending.size() - 1) {
                latestRaw = raw;
            } else if (locked && raw == 0) {
                locked = false;
                log.info("[Target] 策略 [{}] 错过的 K 线 {} 档数为 0，解除止损锁定（该次不开仓）",
                        strategy.getName(), pending.get(i).barTime());
            }
        }
        int target;
        if (locked) {
            target = 0;
            if (latestRaw == 0) {
                locked = false;
                log.info("[Target] 策略 [{}] K 线 {} 档数为 0，解除止损锁定（该次不开仓）",
                        strategy.getName(), pending.get(pending.size() - 1).barTime());
            }
        } else {
            target = latestRaw;
        }

        long barTime = pending.get(pending.size() - 1).barTime();
        int fromLevel = executed;
        if (target == executed) {
            saveState(state, isNewState, executed, locked, barTime);
            log.info("[Target] 策略 [{}] K 线 {} 档数 {} 与已执行档数相同，只更新 last_bar_time（锁定={}）",
                    strategy.getName(), barTime, target, locked);
            return new Outcome(null, fromLevel, target, false);
        }

        BigDecimal price = paperTradingService.getCurrentPrice(strategy.getExchange(), strategy.getSymbol());
        if (price == null || price.signum() <= 0) {
            throw new TargetRetryException("取不到 " + strategy.getExchange() + " " + strategy.getSymbol() + " 的当前价格");
        }

        BigDecimal equity = equity(strategy, position, price);
        BigDecimal targetQty = targetQuantity(equity, target, strategy, price);
        if (target > 0 && targetQty.signum() <= 0) {
            throw new TargetRetryException("总权益 " + equity.toPlainString() + " 不足以按 " + target + " 档开仓");
        }
        BigDecimal currentQty = position == null || position.getQuantity() == null
                ? BigDecimal.ZERO : position.getQuantity();
        // 以实际持仓数量计算差额：即使上一次调仓在持仓写入后中断，本次也不会重复加仓
        BigDecimal delta = targetQty.subtract(currentQty);

        Order order = null;
        String message = null;
        if (delta.signum() == 0) {
            message = "目标数量与持仓数量相同，未成交";
        } else if (isNoise(delta, currentQty, targetQty, price)) {
            message = "持仓数量与目标数量差异过小，视为已到位，未下单";
        } else {
            if (delta.signum() > 0 && tooSmall(delta, price)) {
                throw new TargetRetryException("加仓数量 " + delta.toPlainString() + " 过小（成交额不足 "
                        + MIN_ORDER_NOTIONAL.toPlainString() + "）");
            }
            order = trade(strategy, position, delta, price);
        }

        saveState(state, isNewState, target, locked, barTime);
        if (order != null) {
            recordRebalance(strategyId, barTime, fromLevel, latestRaw, target, order, equity, message);
        }
        log.info("[Target] 策略 [{}] K 线 {}：{} → {}（该根档数 {}，锁定={}），权益={}，价格={}，{}",
                strategy.getName(), barTime, fromLevel, target, latestRaw, locked,
                equity.toPlainString(), price.toPlainString(),
                order != null ? order.getSide() + " " + order.getQuantity().toPlainString() : "未下单");
        return new Outcome(order, fromLevel, target, order != null);
    }

    // ─── 成交 ─────────────────────────────────────────────────────

    /**
     * 加仓走现有的开仓/加均价，减仓走部分平仓，目标 0 走全平，都通过 updatePosition(order) 完成。
     * 写入顺序：订单（已提交）→ 模拟成交 → 订单（已成交）→ 持仓 → 加仓手续费与止损价。
     */
    private Order trade(Strategy strategy, Position position, BigDecimal delta, BigDecimal price) {
        boolean increase = delta.signum() > 0;
        MarketType marketType = marketType(strategy);

        Order order = new Order();
        order.setStrategyId(strategy.getId());
        order.setAccountId(strategy.getAccountId());
        // 订单页按创建者做数据隔离，后台线程没有登录用户，这里继承策略的创建者
        order.setCreateBy(strategy.getCreateBy());
        order.setExchange(strategy.getExchange());
        order.setSymbol(strategy.getSymbol());
        order.setSide(increase ? OrderSide.BUY : OrderSide.SELL);
        order.setOrderType(OrderType.MARKET);
        // 向下截断到数量列的小数位，减仓时不会因为进位而多平
        order.setQuantity(delta.abs().setScale(QTY_SCALE, RoundingMode.DOWN));
        order.setPrice(price);
        order.setTradeMode(ExecutionMode.PAPER);
        order.setMarketType(marketType);
        order.setReduceOnly(!increase);
        order.setLeverage(strategy.getLeverage());
        order.setMarginType(strategy.getMarginType());
        order.setStatus(OrderStatus.SUBMITTED);
        orderMapper.insert(order);

        // 模拟盘 MARKET 单按 order.price 成交；合约手续费 = 成交额 × 策略费率，不从数量里扣
        paperTradingService.simulateFill(order, strategy.getFeeRate());
        if (order.getStatus() != OrderStatus.SIMULATED) {
            throw new TargetRetryException("模拟成交失败: " + order.getErrorMsg());
        }
        orderMapper.updateById(order);

        positionManagementService.updatePosition(order);

        if (increase) {
            Position fresh = openPosition(strategy);
            if (fresh == null) {
                throw new IllegalStateException("TARGET 加仓后没有找到持仓，strategy=" + strategy.getId());
            }
            if (position != null) {
                // 首次开仓的手续费由 buildNewPosition 记入已实现盈亏；加仓的手续费在这里记入，
                // 与回测每次加仓都收手续费一致
                positionManagementService.deductFee(fresh.getId(), order.getFee());
            } else if (strategy.getCreateBy() != null) {
                positionMapper.update(null, new LambdaUpdateWrapper<Position>()
                        .eq(Position::getId, fresh.getId())
                        .set(Position::getCreateBy, strategy.getCreateBy()));
            }
            updateStop(strategy, fresh);
        }
        return order;
    }

    /** 加仓后止损 = 新均价 × (1 - 止损比例)；止损比例为空或 0 时不设止损。减仓不调用本方法，止损不变 */
    private void updateStop(Strategy strategy, Position position) {
        BigDecimal pct = strategy.getStopLossPct();
        if (pct == null || pct.signum() <= 0) {
            return;
        }
        BigDecimal ratio = pct.divide(HUNDRED, 10, RoundingMode.HALF_UP);
        BigDecimal stop = position.getEntryPrice()
                .multiply(BigDecimal.ONE.subtract(ratio))
                .setScale(PRICE_SCALE, RoundingMode.HALF_UP);
        position.setStopLoss(stop);
        positionManagementService.updateStopLossOnly(position);
        log.info("[Target] 策略 [{}] 持仓 {} 止损价更新为 {}（均价 {}，止损 {}%）",
                strategy.getName(), position.getId(), stop, position.getEntryPrice(), pct);
    }

    // ─── 读取与计算 ───────────────────────────────────────────────

    private Position openPosition(Strategy strategy) {
        return positionManagementService.findOpenPosition(
                strategy.getId(), strategy.getAccountId(), strategy.getExchange(), strategy.getSymbol());
    }

    private MarketType marketType(Strategy strategy) {
        if (strategy.getAccountId() == null) {
            throw new TargetRetryException("策略 " + strategy.getId() + " 没有关联合约账户");
        }
        ExchangeAccount account = accountService.getAccountEntity(strategy.getAccountId());
        if (account == null || account.getMarketType() == null) {
            throw new TargetRetryException("取不到策略 " + strategy.getId() + " 的账户类型");
        }
        return account.getMarketType();
    }

    /**
     * 总权益 = 初始资金 + 已平仓持仓的累计已实现盈亏 + 当前持仓的已实现盈亏（开仓/加仓手续费、减仓盈亏）
     * + 当前持仓按最新价的未实现盈亏。
     */
    BigDecimal equity(Strategy strategy, Position position, BigDecimal price) {
        BigDecimal initialCapital = strategy.getInitialCapital() != null
                ? strategy.getInitialCapital() : DEFAULT_INITIAL_CAPITAL;
        BigDecimal realized = positionManagementService.getTotalRealizedPnl(
                strategy.getId(), strategy.getAccountId());
        BigDecimal equity = initialCapital.add(realized != null ? realized : BigDecimal.ZERO);
        if (position == null) {
            return equity;
        }
        if (position.getRealizedPnl() != null) {
            equity = equity.add(position.getRealizedPnl());
        }
        BigDecimal quantity = position.getQuantity();
        if (quantity != null && quantity.signum() > 0 && position.getEntryPrice() != null) {
            equity = equity.add(price.subtract(position.getEntryPrice()).multiply(quantity));
        }
        return equity;
    }

    /** 与 TargetBacktestService.SlowLeg.targetQuantity 相同的数量公式 */
    static BigDecimal targetQuantity(BigDecimal equity, int target, Strategy strategy, BigDecimal price) {
        if (target <= 0 || equity.signum() <= 0 || price == null || price.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal positionRatio = strategy.getPositionRatio() != null
                ? strategy.getPositionRatio() : BigDecimal.ONE;
        int leverage = strategy.getLeverage() != null ? strategy.getLeverage() : 1;
        BigDecimal feeRate = strategy.getFeeRate() != null ? strategy.getFeeRate() : BigDecimal.ZERO;
        return equity.multiply(positionRatio)
                .multiply(BigDecimal.valueOf(leverage))
                .multiply(AMOUNT_FACTOR)
                .multiply(BigDecimal.ONE.subtract(feeRate))
                .multiply(BigDecimal.valueOf(target))
                .divide(FOUR, MC)
                .divide(price, MC);
    }

    /** 差异金额低于最小下单额，且相对于持仓和目标都很小：属于上次写入中断或精度造成的残差 */
    static boolean isNoise(BigDecimal delta, BigDecimal currentQty, BigDecimal targetQty, BigDecimal price) {
        if (currentQty.signum() <= 0 || targetQty.signum() <= 0) {
            return false;
        }
        if (delta.abs().multiply(price).compareTo(MIN_ORDER_NOTIONAL) >= 0) {
            return false;
        }
        BigDecimal base = currentQty.max(targetQty);
        return delta.abs().compareTo(base.multiply(NOISE_RATIO)) <= 0;
    }

    static boolean tooSmall(BigDecimal quantity, BigDecimal price) {
        return quantity.signum() <= 0 || quantity.multiply(price).compareTo(MIN_ORDER_NOTIONAL) < 0;
    }

    // ─── 写入 ─────────────────────────────────────────────────────

    private void saveState(TargetState state, boolean isNew, int executedLevel, boolean locked, long barTime) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        state.setExecutedLevel(executedLevel);
        state.setStopLocked(locked);
        state.setLastBarTime(barTime);
        state.setUpdateTime(now);
        if (isNew) {
            state.setCreateTime(now);
            targetStateMapper.insert(state);
        } else {
            targetStateMapper.updateById(state);
        }
    }

    private void recordRebalance(Long strategyId, long barTime, int fromLevel, int targetLevel, int toLevel,
                                 Order order, BigDecimal equity, String message) {
        // (strategy_id, bar_time) 唯一。正常不会已有记录（状态里的 last_bar_time 在它之后才会推进），
        // 这里只是避免历史残留记录让唯一键冲突导致整个事务回滚、一直重试
        Long existing = targetRebalanceMapper.selectCount(new LambdaQueryWrapper<TargetRebalance>()
                .eq(TargetRebalance::getStrategyId, strategyId)
                .eq(TargetRebalance::getBarTime, barTime));
        if (existing != null && existing > 0) {
            log.warn("[Target] 策略 {} 的 K 线 {} 已有调仓记录，本次不重复写入", strategyId, barTime);
            return;
        }
        TargetRebalance record = new TargetRebalance();
        record.setStrategyId(strategyId);
        record.setBarTime(barTime);
        record.setReason(REASON_REBALANCE);
        record.setFromLevel(fromLevel);
        record.setTargetLevel(targetLevel);
        record.setToLevel(toLevel);
        record.setQuantity(order.getSide() == OrderSide.BUY
                ? order.getQuantity() : order.getQuantity().negate());
        record.setPrice(order.getFilledPrice());
        record.setEquity(equity.setScale(QTY_SCALE, RoundingMode.HALF_UP));
        record.setOrderId(order.getId());
        record.setStatus(STATUS_SUCCESS);
        record.setMessage(message);
        record.setCreateTime(LocalDateTime.now(ZoneOffset.UTC));
        targetRebalanceMapper.insert(record);
    }
}
