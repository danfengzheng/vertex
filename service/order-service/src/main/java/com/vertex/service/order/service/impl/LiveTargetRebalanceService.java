package com.vertex.service.order.service.impl;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.vertex.api.trading.TargetBarLevel;
import com.vertex.api.usersetting.IUserSettingService;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.TargetState;
import com.vertex.model.entity.trading.ExchangeAccount;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.MarginType;
import com.vertex.model.entity.trading.MarketType;
import com.vertex.model.entity.trading.Order;
import com.vertex.model.entity.trading.OrderSide;
import com.vertex.model.entity.trading.OrderStatus;
import com.vertex.model.entity.trading.OrderType;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionMode;
import com.vertex.model.entity.trading.TrdExchangeSymbol;
import com.vertex.service.order.cache.ExchangeSymbolCache;
import com.vertex.service.order.client.BinanceFuturesClient;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.mapper.TargetStateMapper;
import com.vertex.service.order.notify.CompositeTradeNotifier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * TARGET（4h 通道档位）策略的实盘调仓编排。交易所调用都在数据库事务之外。
 * <p>
 * 锁：调用方持有策略锁时才会下新单；持仓锁由本类按阶段获取，次序固定为策略锁 → 持仓锁。
 * <ul>
 *   <li>加仓：请求在途和查单期间<b>不持有</b>持仓锁，止损可以立即平掉本地已知数量；
 *       只在写订单和入账时持有。</li>
 *   <li>减仓/全平：从写订单到入账一直持有持仓锁，止损不会重复平仓。</li>
 *   <li>{@link #reconcile} 也会被止损线程（只持有持仓锁）调用，因此它不能要求策略锁，
 *       并发安全靠订单抢占保证。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LiveTargetRebalanceService {

    private static final BigDecimal DEFAULT_MIN_NOTIONAL = new BigDecimal("20");
    /** 订单创建不足这个时间时，查不到不算不存在（进程重启后请求可能仍在路上） */
    static final long NOT_FOUND_AFTER_CREATE_MS = 10_000L;
    /** 两次“查不到”之间的间隔 */
    private static final long SECOND_LOOKUP_DELAY_MS = 1_000L;
    private static final int QTY_SCALE = 10;

    private final TargetStateMapper targetStateMapper;
    private final OrderMapper orderMapper;
    private final StrategyRefMapper strategyRefMapper;
    private final PositionManagementService positionManagementService;
    private final LiveTargetRebalanceTransaction transaction;
    private final BinanceFuturesClient binanceFuturesClient;
    private final FuturesCloseService futuresCloseService;
    private final ExchangeAccountServiceImpl accountService;
    private final PaperTradingService paperTradingService;
    private final CompositeTradeNotifier notifier;
    private final OrderSettlementService settlement;
    private final ExchangeSymbolCache exchangeSymbolCache;
    private final LiveTargetAlerts alerts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private IUserSettingService userSettingService;

    /** 处理一批 4h 档数。调用方必须持有该策略的策略锁 */
    public void rebalance(Strategy strategy, List<TargetBarLevel> levels, Function<Long, ReentrantLock> locks) {
        TargetState stored = targetStateMapper.selectById(strategy.getId());
        // 有未确认订单：只核实，不下新单
        if (stored != null && stored.getPendingOrderId() != null) {
            reconcilePending(strategy, stored.getPendingOrderId(), locks);
            return;
        }
        // 止损或人工平仓的单子结果还没出来，同样不下新单
        if (hasUnconfirmedClose(strategy)) {
            alerts.alert(strategy, "UNCONFIRMED", "有结果未确认的平仓单，暂不调仓");
            return;
        }
        if (stored != null && Boolean.TRUE.equals(stored.getCloseExtra())) {
            closeExtra(strategy.getId(), locks);
            return;
        }

        Position position = openPosition(strategy);
        TargetLevelResolver.Resolution r = TargetLevelResolver.resolve(stored, levels, position != null);
        if (r == null) {
            return;
        }
        if (r.target() == r.fromLevel()) {
            transaction.advance(strategy.getId(), r.fromLevel(), r.locked(), r.barTime());
            alerts.clear(strategy.getId());
            return;
        }
        if (backingOff(stored, r.barTime(), r.target())) {
            return;
        }

        BigDecimal currentQty = position == null ? BigDecimal.ZERO : position.getQuantity();
        if (r.target() == 0) {
            // 全平始终尝试，不依赖价格和权益查询
            if (position == null) {
                transaction.advance(strategy.getId(), 0, r.locked(), r.barTime());
                return;
            }
            close(strategy, position, currentQty, false,
                    new LiveTargetRebalanceTransaction.Plan(r.barTime(), r.fromLevel(), r.latestRaw(), 0,
                            r.locked(), null, position.getId()),
                    currentPriceOrNull(strategy), locks);
            return;
        }

        BigDecimal price = currentPriceOrNull(strategy);
        if (price == null) {
            throw new TargetRetryException("取不到 " + strategy.getExchange() + " " + strategy.getSymbol() + " 的当前价格");
        }
        BigDecimal equity = accountService.getMarginBalance(strategy.getAccountId(), quoteAsset(strategy.getSymbol()));
        if (equity == null || equity.signum() <= 0) {
            throw new TargetRetryException("查不到账户总权益（marginBalance）");
        }
        BigDecimal delta = targetQuantity(equity, r.target(), strategy, price).subtract(currentQty);
        LiveTargetRebalanceTransaction.Plan plan = new LiveTargetRebalanceTransaction.Plan(
                r.barTime(), r.fromLevel(), r.latestRaw(), r.target(), r.locked(), equity,
                position == null ? null : position.getId());

        if (delta.signum() > 0) {
            increase(strategy, position, delta, price, plan, locks);
            return;
        }
        BigDecimal closeQty = binanceFuturesClient.alignQuantity(strategy.getSymbol(), delta.abs(), MarketType.USDM)
                .min(currentQty);
        if (closeQty.signum() <= 0 || closeQty.multiply(price).compareTo(minNotional(strategy)) < 0) {
            // 减仓低于最小额：视为已到位
            transaction.advance(strategy.getId(), r.target(), r.locked(), r.barTime());
            alerts.clear(strategy.getId());
            return;
        }
        close(strategy, position, closeQty, true, plan, price, locks);
    }

    // ─── 加仓 ─────────────────────────────────────────────

    private void increase(Strategy strategy, Position position, BigDecimal delta, BigDecimal price,
                          LiveTargetRebalanceTransaction.Plan plan, Function<Long, ReentrantLock> locks) {
        BigDecimal quantity = binanceFuturesClient.alignQuantity(strategy.getSymbol(), delta, MarketType.USDM);
        if (quantity.signum() <= 0 || quantity.multiply(price).compareTo(minNotional(strategy)) < 0) {
            transaction.skip(strategy.getId(), plan, "加仓数量低于最小成交额");
            alerts.alert(strategy, "MIN_NOTIONAL", "加仓数量低于最小成交额，已跳过");
            return;
        }

        // 能在写订单前判断的都放在前面
        ExchangeAccount account = accountService.getAccountEntity(strategy.getAccountId());
        if (account == null || account.getMarketType() != MarketType.USDM) {
            throw new TargetRetryException("实盘 TARGET 只支持 USDM 合约账户");
        }
        String[] creds = accountService.getDecryptedCredentials(strategy.getAccountId());
        PositionMode mode = accountService.getPositionMode(strategy.getAccountId());
        if (mode == PositionMode.UNKNOWN) {
            throw new TargetRetryException("查询账户持仓模式失败");
        }
        if (mode != PositionMode.HEDGE) {
            alerts.alert(strategy, "NOT_HEDGE", "账户不是双向持仓，拒绝实盘加仓，请到币安切换");
            rejectBeforeOrder(strategy, plan, "账户不是双向持仓");
            return;
        }
        try {
            setLeverageAndMargin(strategy, creds);
        } catch (BizException e) {
            if (!FuturesCloseService.isDefinitiveRejection(e.getMessage())) {
                throw new TargetRetryException("设置杠杆/保证金模式失败: " + e.getMessage());
            }
            alerts.alert(strategy, "SETUP_FAILED", "设置杠杆/保证金模式被拒: " + e.getMessage());
            rejectBeforeOrder(strategy, plan, e.getMessage());
            return;
        }

        Order order = newOrder(strategy, OrderSide.BUY, quantity, price);
        ReentrantLock lock = position == null ? null : locks.apply(position.getId());
        if (lock != null && !lock.tryLock()) {
            return;
        }
        try {
            // 止损单结果未知时持仓看起来没变，也不能在它后面加仓
            if (!unchanged(strategy, position) || hasUnconfirmedClose(strategy)) return;
            transaction.prepare(order, plan);
        } finally {
            if (lock != null) lock.unlock();
        }
        send(strategy, order, creds, locks);
    }

    /** 发出加仓单。结果不明时只按订单号查单，绝不重发 */
    private void send(Strategy strategy, Order order, String[] creds, Function<Long, ReentrantLock> locks) {
        long startedAt = System.nanoTime();
        JSONObject result = null;
        try {
            result = binanceFuturesClient.placeOrder(creds[0], creds[1], order.getSymbol(),
                    order.getSide().name(), "MARKET", order.getQuantity(), null, false, order.getMarketType(),
                    order.getClientOrderId());
        } catch (BizException e) {
            if (e instanceof BinanceFuturesClient.OrderNotSentException
                    || FuturesCloseService.isDefinitiveRejection(e.getMessage())) {
                reject(order, e.getMessage());
                finish(strategy, order, locks);
                return;
            }
            log.warn("[Target] 订单 {} 结果未知: {}", order.getClientOrderId(), e.getMessage());
        }
        // 入账放在上面的 try 之外：入账阶段的异常绝不能被当成“交易所拒单”
        if (result != null) {
            if (futuresCloseService.applyIfTerminal(order, result)) {
                finish(strategy, order, locks);
            } else {
                // NEW / PARTIALLY_FILLED 不是终态
                keepPending(strategy, order);
            }
            return;
        }
        FuturesCloseService.Lookup lookup;
        try {
            lookup = futuresCloseService.confirm(order, creds[0], creds[1],
                    (System.nanoTime() - startedAt) / 1_000_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            lookup = FuturesCloseService.Lookup.UNRESOLVED;
        }
        if (lookup == FuturesCloseService.Lookup.NOT_FOUND) {
            reject(order, "交易所不存在该订单，未成交");
            finish(strategy, order, locks);
        } else if (lookup == FuturesCloseService.Lookup.FINAL) {
            finish(strategy, order, locks);
        } else {
            keepPending(strategy, order);
        }
    }

    // ─── 减仓 / 全平 ───────────────────────────────────────

    private void close(Strategy strategy, Position position, BigDecimal quantity, boolean partial,
                       LiveTargetRebalanceTransaction.Plan plan, BigDecimal price,
                       Function<Long, ReentrantLock> locks) {
        String[] creds = accountService.getDecryptedCredentials(strategy.getAccountId());
        ReentrantLock lock = locks.apply(position.getId());
        if (!lock.tryLock()) {
            log.info("[Target] 策略 [{}] 的持仓 {} 正在被止损或人工平仓，本次不调仓", strategy.getName(), position.getId());
            return;
        }
        try {
            if (!unchanged(strategy, position) || hasUnconfirmedClose(strategy)) return;
            Order order = newOrder(strategy, OrderSide.SELL, quantity, price);
            order.setReduceOnly(true);
            order.setPartialClose(partial);
            TargetState state = targetStateMapper.selectById(strategy.getId());
            boolean retrying = state != null && state.getAttempts() != null && state.getAttempts() > 0
                    && Objects.equals(state.getRetryBarTime(), plan.barTime())
                    && Objects.equals(state.getRetryLevel(), plan.toLevel());
            transaction.prepare(order, plan);
            // 重试阶段的告警由本类按间隔去重，避免每次重试都刷屏
            futuresCloseService.execute(order, creds[0], creds[1], retrying);
            if (order.getStatus() == OrderStatus.SUBMITTED) {
                keepPending(strategy, order);
            } else {
                finish(strategy, order, locks);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 全平加仓成交时多出来的仓位（原持仓已被止损或人工平掉）。调用方必须持有策略锁。
     * 不受 enabled / auto_trade / 执行开关影响。
     */
    public void closeExtra(Long strategyId, Function<Long, ReentrantLock> locks) {
        Strategy strategy = strategyRefMapper.selectById(strategyId);
        TargetState state = targetStateMapper.selectById(strategyId);
        if (strategy == null || state == null || !Boolean.TRUE.equals(state.getCloseExtra())
                || state.getPendingOrderId() != null || hasUnconfirmedClose(strategy)) {
            return;
        }
        Position position = openPosition(strategy);
        if (position == null) {
            transaction.clearCloseExtra(strategyId);
            return;
        }
        if (backingOff(state, state.getLastBarTime(), 0)) {
            return;
        }
        alerts.alert(strategy, "EXTRA_POSITION", "加仓成交时原持仓已被平掉，正在全平多出的仓位");
        close(strategy, position, position.getQuantity(), false,
                new LiveTargetRebalanceTransaction.Plan(state.getLastBarTime(), 0, 0, 0, true, null, position.getId()),
                currentPriceOrNull(strategy), locks);
    }

    public List<Long> strategiesWithExtraPosition() {
        return targetStateMapper.selectList(new LambdaQueryWrapper<TargetState>()
                        .eq(TargetState::getCloseExtra, true))
                .stream().map(TargetState::getStrategyId).toList();
    }

    // ─── 核实 ─────────────────────────────────────────────

    private void reconcilePending(Strategy strategy, Long orderId, Function<Long, ReentrantLock> locks) {
        Order order = orderMapper.selectById(orderId);
        if (order == null || order.getStatus() != OrderStatus.SUBMITTED) {
            transaction.clearStalePending(strategy.getId(), orderId);
            return;
        }
        reconcile(order, locks);
    }

    /**
     * 核实一张结果未知的 TARGET 订单并入账。定时任务、手动同步、调仓前检查、止损线程共用。
     *
     * @return true 表示该订单已有最终结果
     */
    public boolean reconcile(Order order, Function<Long, ReentrantLock> locks) {
        Order fresh = orderMapper.selectById(order.getId());
        if (fresh == null || fresh.getStatus() != OrderStatus.SUBMITTED) {
            return true;
        }
        Strategy strategy = strategyRefMapper.selectById(fresh.getStrategyId());
        TargetState state = targetStateMapper.selectById(fresh.getStrategyId());
        if (strategy == null || state == null || !fresh.getId().equals(state.getPendingOrderId())) {
            log.warn("[Target] 订单 {} 没有对应的未确认调仓，不处理", fresh.getClientOrderId());
            return false;
        }
        boolean resolved = false;
        try {
            String[] creds = accountService.getDecryptedCredentials(fresh.getAccountId());
            JSONObject remote = find(creds, fresh);
            if (remote == null && ageMs(fresh) >= NOT_FOUND_AFTER_CREATE_MS) {
                futuresCloseService.sleep(SECOND_LOOKUP_DELAY_MS);
                remote = find(creds, fresh);
                if (remote == null) {
                    reject(fresh, "交易所不存在该订单，未成交");
                    resolved = true;
                }
            }
            if (remote != null) {
                resolved = futuresCloseService.applyIfTerminal(fresh, remote);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.warn("[Target] 核实订单 {} 失败: {}", fresh.getClientOrderId(), e.getMessage());
        }
        if (!resolved) {
            alerts.alert(strategy, "UNCONFIRMED", "订单 " + fresh.getClientOrderId() + " 结果未确认，暂停调仓并继续核实");
            return false;
        }
        try {
            finish(strategy, fresh, locks);
        } catch (Exception e) {
            // 事务已回滚，订单仍是 SUBMITTED，下次凭订单号重新入账
            log.error("[Target] 订单 {} 入账失败，稍后重试: {}", fresh.getClientOrderId(), e.getMessage(), e);
            alerts.alert(strategy, "BOOKING_FAILED", "订单 " + fresh.getClientOrderId() + " 入账失败，稍后重试");
            return false;
        }
        return true;
    }

    private JSONObject find(String[] creds, Order order) {
        return binanceFuturesClient.findOrderByClientId(creds[0], creds[1], order.getSymbol(),
                order.getClientOrderId(), order.getMarketType());
    }

    private static long ageMs(Order order) {
        return order.getCreateTime() == null ? 0L
                : System.currentTimeMillis() - order.getCreateTime().toInstant(ZoneOffset.UTC).toEpochMilli();
    }

    // ─── 收尾 ─────────────────────────────────────────────

    /** 订单已有最终结果：持持仓锁入账，事务提交后查手续费、发通知和告警 */
    private void finish(Strategy strategy, Order order, Function<Long, ReentrantLock> locks) {
        // 从数据库重读的订单没有这两个不落库的字段，新建持仓要用
        order.setLeverage(strategy.getLeverage());
        order.setMarginType(strategy.getMarginType());
        Position position = openPosition(strategy);
        ReentrantLock lock = position == null ? null : locks.apply(position.getId());
        if (lock != null) lock.lock();
        LiveTargetRebalanceTransaction.Settlement result;
        try {
            result = transaction.settle(strategy, order);
        } finally {
            if (lock != null) lock.unlock();
        }
        if (!result.applied()) {
            return;
        }
        boolean increase = !order.isReduceOnly();
        if (result.filled()) {
            bookFee(order, result.prePositionId());
            try {
                notifier.notifyOrderFilled(order);
            } catch (Exception e) {
                log.warn("[Target] 订单 {} 成交通知失败: {}", order.getId(), e.getMessage());
            }
            if (result.fullyFilled()) {
                alerts.clear(strategy.getId());
            } else {
                alerts.alert(strategy, "PARTIAL", (increase ? "加仓" : "平仓") + "只成交 "
                        + order.getFilledQuantity().toPlainString() + " / " + order.getQuantity().toPlainString()
                        + (increase ? "，差额不补" : "，稍后继续平剩余"));
            }
        } else {
            alerts.alert(strategy, result.gaveUp() ? "GAVE_UP" : "REJECTED",
                    (increase ? "加仓" : "平仓") + "被拒（第 " + result.attempts() + " 次）"
                            + (result.gaveUp() ? "，本根 K 线放弃" : "，稍后重试") + ": " + order.getErrorMsg());
        }
        if (result.closeExtra()) {
            closeExtra(strategy.getId(), locks);
        }
    }

    /** 手续费在事务之后查询；失败不影响已入账的结果 */
    private void bookFee(Order order, Long positionId) {
        try {
            if (!order.isReduceOnly()) {
                settlement.recordLiveOpenFee(order);
                return;
            }
            settlement.applyLiveFill(order);
            orderMapper.updateById(order);
            if (positionId != null) {
                positionManagementService.deductFee(positionId, order.getFee());
            }
        } catch (Exception e) {
            log.warn("[Target] 订单 {} 手续费入账失败: {}", order.getId(), e.getMessage());
        }
    }

    private void keepPending(Strategy strategy, Order order) {
        if (order.getExchangeOrderId() != null) {
            orderMapper.update(null, new LambdaUpdateWrapper<Order>()
                    .eq(Order::getId, order.getId())
                    .eq(Order::getStatus, OrderStatus.SUBMITTED)
                    .set(Order::getExchangeOrderId, order.getExchangeOrderId()));
        }
        alerts.alert(strategy, "UNCONFIRMED", "订单 " + order.getClientOrderId() + " 结果未确认，暂停调仓并继续核实");
    }

    private static void reject(Order order, String reason) {
        order.setStatus(OrderStatus.REJECTED);
        order.setErrorMsg(reason != null && reason.length() > 500 ? reason.substring(0, 500) : reason);
    }

    private void rejectBeforeOrder(Strategy strategy, LiveTargetRebalanceTransaction.Plan plan, String reason) {
        if (transaction.rejectBeforeOrder(strategy.getId(), plan, reason)) {
            alerts.alert(strategy, "GAVE_UP", "加仓连续失败，本根 K 线放弃: " + reason);
        }
    }

    void alert(Strategy strategy, String reason, String message) {
        alerts.alert(strategy, reason, message);
    }

    // ─── 读取与计算 ─────────────────────────────────────────

    /** 保证金 = 总权益 × 仓位比例，受个人单笔最大资金限制，再代入与模拟盘相同的公式 */
    private BigDecimal targetQuantity(BigDecimal equity, int target, Strategy strategy, BigDecimal price) {
        BigDecimal ratio = strategy.getPositionRatio() != null ? strategy.getPositionRatio() : BigDecimal.ONE;
        BigDecimal margin = equity.multiply(ratio);
        BigDecimal max = userMaxTradeCapital(strategy);
        if (max != null && max.signum() > 0 && margin.compareTo(max) > 0) {
            margin = max;
        }
        return TargetRebalanceTransaction.quantityFromMargin(margin, target, strategy, price);
    }

    private BigDecimal userMaxTradeCapital(Strategy strategy) {
        if (userSettingService == null || strategy.getCreateBy() == null) return null;
        try {
            return userSettingService.getMaxTradeCapital(strategy.getCreateBy());
        } catch (Exception e) {
            log.warn("[Target] 读取个人单笔最大资金失败: {}", e.getMessage());
            return null;
        }
    }

    private static boolean backingOff(TargetState state, Long barTime, int level) {
        return state != null && state.getNextRetryTime() != null
                && Objects.equals(state.getRetryBarTime(), barTime)
                && Objects.equals(state.getRetryLevel(), level)
                && state.getNextRetryTime().isAfter(LocalDateTime.now(ZoneOffset.UTC));
    }

    private boolean hasUnconfirmedClose(Strategy strategy) {
        Long count = orderMapper.selectCount(new LambdaQueryWrapper<Order>()
                .eq(Order::getStrategyId, strategy.getId())
                .eq(Order::getTradeMode, ExecutionMode.LIVE)
                .eq(Order::isReduceOnly, true)
                .eq(Order::getStatus, OrderStatus.SUBMITTED)
                .isNotNull(Order::getClientOrderId));
        return count != null && count > 0;
    }

    /** 拿到持仓锁后确认持仓和决定数量时一致（期间可能被止损平掉） */
    private boolean unchanged(Strategy strategy, Position seen) {
        Position now = openPosition(strategy);
        if (seen == null || now == null) return seen == null && now == null;
        return seen.getId().equals(now.getId()) && seen.getQuantity().compareTo(now.getQuantity()) == 0;
    }

    private Position openPosition(Strategy strategy) {
        return positionManagementService.findOpenPosition(
                strategy.getId(), strategy.getAccountId(), strategy.getExchange(), strategy.getSymbol());
    }

    private Order newOrder(Strategy strategy, OrderSide side, BigDecimal quantity, BigDecimal price) {
        Order order = new Order();
        order.setStrategyId(strategy.getId());
        order.setAccountId(strategy.getAccountId());
        order.setCreateBy(strategy.getCreateBy());
        order.setExchange(strategy.getExchange());
        order.setSymbol(strategy.getSymbol());
        order.setSide(side);
        order.setOrderType(OrderType.MARKET);
        order.setQuantity(quantity.setScale(QTY_SCALE, RoundingMode.DOWN));
        order.setPrice(price);
        order.setTradeMode(ExecutionMode.LIVE);
        order.setMarketType(MarketType.USDM);
        order.setLeverage(strategy.getLeverage());
        order.setMarginType(strategy.getMarginType());
        return order;
    }

    private BigDecimal currentPriceOrNull(Strategy strategy) {
        BigDecimal price = paperTradingService.getCurrentPrice(strategy.getExchange(), strategy.getSymbol());
        return price == null || price.signum() <= 0 ? null : price;
    }

    private BigDecimal minNotional(Strategy strategy) {
        try {
            TrdExchangeSymbol symbol = exchangeSymbolCache.getExchangeSymbol(strategy.getExchange(), "USDM",
                    strategy.getSymbol().replace("-", "").replace("/", "").toUpperCase());
            if (symbol != null && symbol.getMinNotional() != null && symbol.getMinNotional().signum() > 0) {
                return symbol.getMinNotional();
            }
        } catch (Exception e) {
            log.warn("[Target] 读取最小成交额失败，按 {} 处理: {}", DEFAULT_MIN_NOTIONAL, e.getMessage());
        }
        return DEFAULT_MIN_NOTIONAL;
    }

    private static String quoteAsset(String symbol) {
        return symbol != null && symbol.toUpperCase().endsWith("USDC") ? "USDC" : "USDT";
    }

    private void setLeverageAndMargin(Strategy strategy, String[] creds) {
        int leverage = strategy.getLeverage() != null ? strategy.getLeverage() : 1;
        MarginType marginType = strategy.getMarginType() != null ? strategy.getMarginType() : MarginType.ISOLATED;
        binanceFuturesClient.setLeverage(creds[0], creds[1], strategy.getSymbol(), leverage, MarketType.USDM);
        binanceFuturesClient.setMarginType(creds[0], creds[1], strategy.getSymbol(), marginType, MarketType.USDM);
    }
}
