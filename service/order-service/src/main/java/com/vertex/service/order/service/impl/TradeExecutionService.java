package com.vertex.service.order.service.impl;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.vertex.api.trading.TargetBarLevel;
import com.vertex.api.usersetting.IUserSettingService;
import com.vertex.common.core.GlobalError;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Signal;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.CapitalBase;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.client.BinanceFuturesClient;
import com.vertex.service.order.client.BinanceTradeClient;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.notify.CompositeTradeNotifier;
import com.vertex.service.quote.store.KLineStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 核心交易执行器
 * <p>
 * 收到信号后根据策略配置决定执行方式：
 * - tradeMode=AUTO → 直接执行
 * - tradeMode=MANUAL → 创建 PENDING 订单 → WebSocket 通知 → 等待用户确认
 * - executionMode=PAPER → 模拟交易
 * - executionMode=LIVE → 调用 Binance API
 * <p>
 * 合约交易（USDM / COINM）额外支持：
 * - 单向持仓模式：BUY 信号先平空再开多；SELL 信号先平多再开空
 * - 开仓前自动设置杠杆和保证金模式（幂等安全）
 * - 平仓使用 reduceOnly=true 防止意外反向开仓
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TradeExecutionService {

    /** 交易设置表的覆盖值；未部署时全部用 yaml */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.api.config.ITradingConfig tradingConfig = com.vertex.api.config.ITradingConfig.YAML_ONLY;

    private final OrderMapper orderMapper;
    private final StrategyRefMapper strategyRefMapper;
    private final ExchangeAccountServiceImpl accountService;
    private final PaperTradingService paperTradingService;
    private final PositionManagementService positionManagementService;
    private final TradeFeeService tradeFeeService;
    private final OrderSettlementService settlement;
    private final FuturesCloseService futuresCloseService;
    private final BinanceTradeClient binanceTradeClient;
    private final BinanceFuturesClient binanceFuturesClient;
    private final CompositeTradeNotifier compositeTradeNotifier;
    private final TradingProperties tradingProperties;
    private final KLineStore klineStore;
    /** 用户个人设置（最大使用资金截断），可选注入；user-service 未运行时降级为不限制 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private IUserSettingService userSettingService;
    /**
     * TARGET（4h 通道档位）策略的模拟盘调仓服务。用可选字段注入而不是构造参数，
     * 是为了保持本类的构造方法不变。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TargetPositionService targetPositionService;
    /** TARGET 实盘调仓（可选，交易模块未启用时为 null） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LiveTargetRebalanceService liveTargetRebalanceService;

    /** 合约实盘止盈挂单（可选）：平仓前撤单 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TpMakerService tpMaker;

    /**
     * 同一策略的委托必须串行执行，防止并发导致重复开仓。
     */
    private final ConcurrentHashMap<Long, ReentrantLock> strategyLocks = new ConcurrentHashMap<>();

    /**
     * 同一持仓的平仓必须串行执行，消除 StopLossTakeProfitTask（10s 轮询线程）与
     * processExitConditions / executeSignal（K 线事件线程）并发触发时的双重平仓竞态。
     * <p>
     * 采用 tryLock 而非 lock：若另一线程正在关闭同一持仓，当前线程直接跳过，无需排队等待。
     * 锁对象不清理：若释放时移除，正在等待旧锁的线程会与拿到新锁的线程同时进入。每个持仓仅占几十字节。
     * </p>
     */
    private final ConcurrentHashMap<Long, ReentrantLock> positionCloseLocks = new ConcurrentHashMap<>();

    /**
     * 结果未知的平仓单 → 最早可再次查单的时间（nanoTime）。
     * 请求可能仍在途，过早查到"不存在"不能说明没有成交。
     */
    private final ConcurrentHashMap<Long, Long> closeRecheckAfter = new ConcurrentHashMap<>();
    /** 已发过“开仓结果待确认”通知的订单 */
    private final java.util.Set<Long> unconfirmedAlerted = ConcurrentHashMap.newKeySet();
    /** 已发过“无止损”通知的持仓 */
    private final java.util.Set<Long> noStopAlerted = ConcurrentHashMap.newKeySet();
    /** 已发过“入账失败”通知的订单 */
    private final java.util.Set<Long> bookingFailedAlerted = ConcurrentHashMap.newKeySet();
    /** 现货持仓上次没有成交的自动卖单的下单时间（clock 毫秒）；有卖单成交或持仓平掉后清除 */
    private final ConcurrentHashMap<Long, Long> lastAutoSellAt = new ConcurrentHashMap<>();
    /** 已发过“卖出失败”通知的现货持仓；有卖单成交或持仓平掉后清除 */
    private final java.util.Set<Long> spotSellAlerted = ConcurrentHashMap.newKeySet();
    private static final long MIN_AUTO_SELL_GAP_MS = 10_000L;
    /** 限频用的单调时钟（毫秒），测试中替换 */
    private java.util.function.LongSupplier clock = () -> System.nanoTime() / 1_000_000;
    /** 开仓单发出不足这么久时，查不到不算不存在 */
    private static final long OPEN_NOT_FOUND_AFTER_MS = 10_000L;
    /** 增量价偏离订单均价超过这个比例视为不合理 */
    private static final BigDecimal MAX_PRICE_DRIFT = new BigDecimal("0.1");
    private static final long TARGET_LOCK_WAIT_SECONDS = 10;
    /** 须大于 recvWindow（默认 5s）：超过后交易所会拒绝迟到的请求 */
    private static final long CLOSE_RECHECK_DELAY_NANOS = 10_000_000_000L;

    private ReentrantLock getLockForStrategy(Long strategyId) {
        return strategyLocks.computeIfAbsent(strategyId, id -> new ReentrantLock(true));
    }

    /** 按持仓 ID 取平仓锁。止损、止盈、人工平仓和 TARGET 调仓共用同一把锁。 */
    ReentrantLock positionCloseLock(Long positionId) {
        return positionCloseLocks.computeIfAbsent(positionId, id -> new ReentrantLock(true));
    }

    /**
     * 页面改 TARGET 止损用：按与调仓相同的次序拿策略锁、再拿持仓锁后执行 action。
     * 等不到锁（正在调仓或平仓）时抛异常，什么都不做。
     */
    <T> T withTargetLocks(Long strategyId, Supplier<T> action) {
        List<ReentrantLock> held = new ArrayList<>();
        try {
            acquire(getLockForStrategy(strategyId), held);
            for (Position position : positionManagementService.findOpenPositionsByStrategy(strategyId)) {
                acquire(positionCloseLock(position.getId()), held);
            }
            return action.get();
        } finally {
            for (int i = held.size() - 1; i >= 0; i--) held.get(i).unlock();
        }
    }

    private static void acquire(ReentrantLock lock, List<ReentrantLock> held) {
        try {
            if (lock.tryLock(TARGET_LOCK_WAIT_SECONDS, TimeUnit.SECONDS)) {
                held.add(lock);
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        throw new BizException(GlobalError.PARAM_ERROR.getCode(), "策略正在调仓或平仓，未保存，请稍后重试");
    }

    // ─── TARGET（4h 通道档位）调仓入口 ─────────────────────────────

    /**
     * TARGET 策略调仓：在每策略锁内把未处理的 4h K 线及档数交给 {@link TargetPositionService}。
     * 由 {@link com.vertex.service.order.service.TradeExecutionListenerImpl#onTargetLevels} 调用，
     * 同一策略的调仓与信号下单共用 {@code strategyLocks}，串行执行。
     */
    public void executeTargetLevels(Strategy strategy, List<TargetBarLevel> levels) {
        if (strategy == null || strategy.getId() == null || levels == null || levels.isEmpty()) {
            return;
        }
        if (targetPositionService == null) {
            log.error("[Target] 策略 [{}] 的调仓服务未装配，无法调仓", strategy.getName());
            return;
        }
        ReentrantLock lock = getLockForStrategy(strategy.getId());
        lock.lock();
        try {
            targetPositionService.process(strategy, levels, this::positionCloseLock);
        } catch (Exception e) {
            log.error("[Target] 策略 [{}] 调仓异常，稍后重试", strategy.getName(), e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 核实一张 TARGET 订单（结果未知）。供 FuturesOrderFillTask / 手动同步调用。
     * 只拿策略锁；持仓锁在入账时才取，查单期间不挡止损。不受 enabled / auto_trade / 执行开关影响。
     */
    public void reconcileTargetOrder(Order order) {
        if (liveTargetRebalanceService == null || order == null || order.getStrategyId() == null) {
            return;
        }
        ReentrantLock lock = getLockForStrategy(order.getStrategyId());
        lock.lock();
        try {
            liveTargetRebalanceService.reconcile(order, this::positionCloseLock);
        } finally {
            lock.unlock();
        }
    }

    /** 加仓成交时原持仓已被平掉而多出来的仓位：定时重试全平，直到平完（策略停用也要做） */
    public void retryTargetExtraCloses() {
        if (liveTargetRebalanceService == null) {
            return;
        }
        List<Long> strategyIds;
        try {
            strategyIds = liveTargetRebalanceService.strategiesWithExtraPosition();
        } catch (Exception e) {
            // 不能影响同一轮里旧订单的轮询
            log.error("[Target] 查询待全平的多出仓位失败", e);
            return;
        }
        for (Long strategyId : strategyIds) {
            ReentrantLock lock = getLockForStrategy(strategyId);
            lock.lock();
            try {
                liveTargetRebalanceService.closeExtra(strategyId, this::positionCloseLock);
            } catch (Exception e) {
                log.error("[Target] 策略 {} 多出仓位全平失败，稍后重试", strategyId, e);
            } finally {
                lock.unlock();
            }
        }
    }

    // ─── 信号执行入口 ─────────────────────────────────────────

    public void executeSignal(Strategy strategy, Signal signal) {
        if (signal.getSignalType() == SignalType.NEUTRAL) {
            return;
        }
        if (StrategyType.isTarget(strategy.getStrategyType())) {
            // TARGET 策略只按 4h 档数调仓（executeTargetLevels），不按信号下单
            log.warn("[Target] 策略 [{}] 是 TARGET 策略，忽略信号 {}", strategy.getName(), signal.getSignalType());
            return;
        }
        ReentrantLock lock = getLockForStrategy(strategy.getId());
        lock.lock();
        try {
            executeSignalInternal(strategy, signal);
        } finally {
            lock.unlock();
        }
    }

    private void executeSignalInternal(Strategy strategy, Signal signal) {
        MarketType marketType = getAccountMarketType(strategy.getAccountId());
        if (marketType != null && marketType.isFutures()) {
            executeSignalFutures(strategy, signal, marketType);
        } else {
            executeSignalSpot(strategy, signal);
        }
    }

    // ─── 现货信号处理 ─────────────────────────────────────────

    private void executeSignalSpot(Strategy strategy, Signal signal) {
        // 先核实结果未知的现货买单：已成交的会入账，随后的卖出信号才能处理到它
        boolean unconfirmedBuy = hasUnconfirmedSpotBuy(strategy.getId());
        Position openPosition = positionManagementService.findOpenPosition(
                strategy.getId(), strategy.getAccountId(),
                strategy.getExchange(), strategy.getSymbol());

        if (openPosition != null && signal.getSignalType() == SignalType.BUY) {
            log.debug("Strategy [{}] already has open position for {} {}, ignoring BUY signal",
                    strategy.getName(), strategy.getExchange(), strategy.getSymbol());
            return;
        }
        if (openPosition == null && signal.getSignalType() == SignalType.SELL) {
            log.debug("Strategy [{}] has no open position for {} {}, ignoring SELL signal",
                    strategy.getName(), strategy.getExchange(), strategy.getSymbol());
            return;
        }

        // 日亏损熔断：无持仓时的 BUY（开仓）被暂停拦截；持仓 SELL（平仓）不受限
        if (openPosition == null && signal.getSignalType() == SignalType.BUY
                && isStrategyTradingPaused(strategy)) {
            log.info("[StopLossPause] Strategy [{}] trading paused until {} UTC, skip BUY open",
                    strategy.getName(), strategy.getTradingPausedUntil());
            return;
        }

        OrderSide side = signal.getSignalType() == SignalType.BUY ? OrderSide.BUY : OrderSide.SELL;
        if (side == OrderSide.BUY && unconfirmedBuy) {
            log.warn("[Spot] Strategy [{}] has an unconfirmed buy order, skip BUY", strategy.getName());
            return;
        }
        BigDecimal quantity;
        // 平仓以持仓自身的模式为准：策略可能在持仓期间切换过 PAPER/LIVE
        ExecutionMode closeMode = openPosition != null && openPosition.getTradeMode() != null
                ? openPosition.getTradeMode() : strategy.getExecutionMode();
        if (side == OrderSide.SELL && openPosition != null) {
            if (closeMode == ExecutionMode.LIVE) {
                // LIVE SPOT 平仓：获取与 executeClose()（Task 止损路径）相同的 per-position 锁，
                // 完全消除两个路径之间的 TOCTOU 竞态。
                // strategyLocks（本方法持有）→ positionCloseLocks（内部再获取），
                // Task 路径只持有 positionCloseLocks，不涉及 strategyLocks，故无死锁风险。
                ReentrantLock posLock = positionCloseLocks.computeIfAbsent(
                        openPosition.getId(), id -> new ReentrantLock(true));
                if (!posLock.tryLock()) {
                    log.info("[Spot] Position {} is already being closed by stop-loss task, skipping SELL signal",
                            openPosition.getId());
                    return;
                }
                try {
                    // 锁内二次确认：Task 可能已完成关单，或还有结果未知的卖单
                    if (!prepareLiveSpotClose(openPosition)) return;
                    BigDecimal closeQty = openPosition.getQuantity();
                    if (closeQty == null || closeQty.compareTo(BigDecimal.ZERO) <= 0) {
                        log.warn("Strategy [{}] has invalid close quantity for LIVE SPOT SELL", strategy.getName());
                        return;
                    }
                    // MANUAL 模式只建待确认订单，不算自动卖单
                    if (strategy.getTradeMode() != TradeMode.MANUAL && !claimAutoSell(openPosition.getId())) return;
                    // 在锁内提交订单，与 Task 的 executeCloseInternal() 完全串行
                    submitOpenOrder(strategy, signal, side, closeQty, false, null, closeMode);
                } finally {
                    posLock.unlock();
                }
                return;
            }
            // PAPER 模式：handleSell() 内部通过 findOpenPosition(status=OPEN) 自动幂等（已关则返回 null）
            quantity = openPosition.getQuantity();
        } else {
            quantity = calculateBuyQuantity(strategy, signal);
        }

        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            log.warn("Strategy [{}] has invalid trade quantity", strategy.getName());
            return;
        }
        submitOpenOrder(strategy, signal, side, quantity, false, null, closeMode);
    }

    // ─── 合约信号处理（单向持仓模式）────────────────────────

    /**
     * 合约信号处理（One-Way Mode）：
     * BUY  → 先平 SHORT（若有），再开 LONG（若无）
     * SELL → 先平 LONG（若有），再开 SHORT（若无）
     */
    private void executeSignalFutures(Strategy strategy, Signal signal, MarketType marketType) {
        // 先核实结果未知的开仓单：已成交的会入账，随后的反手平仓才能处理到它
        boolean live = strategy.getExecutionMode() == ExecutionMode.LIVE;
        if (live) hasUnconfirmedOpen(strategy.getId());
        if (signal.getSignalType() == SignalType.BUY) {
            // Step 1: Close SHORT if exists
            if (!closeBeforeReverse(strategy, PositionSide.SHORT, marketType)) return;
            if (live) {
                // 反方向还挂着的限价单撤掉，期间成交的部分平掉
                cancelResting(strategy.getId(), OrderSide.SELL);
                if (!closeBeforeReverse(strategy, PositionSide.SHORT, marketType)) return;
            }
            // Step 2: Open LONG if not already open
            Position longPos = positionManagementService.findOpenPosition(
                    strategy.getId(), strategy.getAccountId(),
                    strategy.getExchange(), strategy.getSymbol(), PositionSide.LONG);
            if (longPos != null) {
                log.debug("[Futures] Strategy [{}] already has LONG for {} {}, ignoring BUY",
                        strategy.getName(), strategy.getExchange(), strategy.getSymbol());
                return;
            }
            // 日亏损熔断：平仓（Step 1）正常执行，开新仓（Step 2）被暂停拦截
            if (isStrategyTradingPaused(strategy)) {
                log.info("[StopLossPause] Strategy [{}] trading paused until {} UTC, skip LONG open",
                        strategy.getName(), strategy.getTradingPausedUntil());
                return;
            }
            if (openBlocked(strategy, OrderSide.BUY)) return;
            BigDecimal quantity = calculateBuyQuantity(strategy, signal);
            if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
                log.warn("[Futures] Strategy [{}] invalid quantity for LONG open", strategy.getName());
                return;
            }
            submitOpenOrder(strategy, signal, OrderSide.BUY, quantity, false, marketType, strategy.getExecutionMode());

        } else { // SELL signal → open SHORT
            // Step 1: Close LONG if exists
            if (!closeBeforeReverse(strategy, PositionSide.LONG, marketType)) return;
            if (live) {
                // 反方向还挂着的限价单撤掉，期间成交的部分平掉
                cancelResting(strategy.getId(), OrderSide.BUY);
                if (!closeBeforeReverse(strategy, PositionSide.LONG, marketType)) return;
            }
            // Step 2: Open SHORT if not already open
            Position shortPos = positionManagementService.findOpenPosition(
                    strategy.getId(), strategy.getAccountId(),
                    strategy.getExchange(), strategy.getSymbol(), PositionSide.SHORT);
            if (shortPos != null) {
                log.debug("[Futures] Strategy [{}] already has SHORT for {} {}, ignoring SELL",
                        strategy.getName(), strategy.getExchange(), strategy.getSymbol());
                return;
            }
            // 日亏损熔断：平仓（Step 1）正常执行，开新仓（Step 2）被暂停拦截
            if (isStrategyTradingPaused(strategy)) {
                log.info("[StopLossPause] Strategy [{}] trading paused until {} UTC, skip SHORT open",
                        strategy.getName(), strategy.getTradingPausedUntil());
                return;
            }
            if (openBlocked(strategy, OrderSide.SELL)) return;
            BigDecimal quantity = calculateBuyQuantity(strategy, signal);
            if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
                log.warn("[Futures] Strategy [{}] invalid quantity for SHORT open", strategy.getName());
                return;
            }
            submitOpenOrder(strategy, signal, OrderSide.SELL, quantity, false, marketType, strategy.getExecutionMode());
        }
    }

    /**
     * 反手前平掉反方向持仓。
     *
     * @return false 表示旧仓未确认平掉，调用方必须放弃本次反向开仓，
     *         否则单向模式下新单会与旧仓在交易所互相抵消，本地却同时记录多空两仓
     */
    private boolean closeBeforeReverse(Strategy strategy, PositionSide side, MarketType accountMarketType) {
        Position old = positionManagementService.findOpenPosition(
                strategy.getId(), strategy.getAccountId(),
                strategy.getExchange(), strategy.getSymbol(), side);
        if (old == null) return true;
        log.info("[Futures] Closing {} before reversing: strategy={} symbol={}",
                side, strategy.getName(), strategy.getSymbol());
        // 以持仓自身的模式和市场类型平仓：策略配置可能在持仓期间被修改过
        submitCloseOrder(old,
                old.getTradeMode() != null ? old.getTradeMode() : strategy.getExecutionMode(),
                old.getMarketType() != null ? old.getMarketType() : accountMarketType);
        if (positionManagementService.isStillOpen(old.getId())) {
            log.warn("[Futures] {} position {} not confirmed closed, abort reverse open: strategy={} symbol={}",
                    side, old.getId(), strategy.getName(), strategy.getSymbol());
            return false;
        }
        return true;
    }

    // ─── 平仓入口 ─────────────────────────────────────────────

    /**
     * 统一平仓入口（手动平仓 / 止损止盈自动平仓）
     * PAPER：按当前市价直接更新本地持仓
     * LIVE SPOT：MARKET SELL 单
     * LIVE FUTURES LONG：SELL reduceOnly 单
     * LIVE FUTURES SHORT：BUY reduceOnly 单
     *
     * <p><b>并发安全设计：双重防护</b></p>
     * <ol>
     *   <li><b>应用层 per-position 锁</b>（本方法）：tryLock 方式，同一持仓同时只允许一个线程进入；
     *       另一线程持锁时直接跳过，消除 {@code isStillOpen} 与实际平仓之间的 TOCTOU 窗口。</li>
     *   <li><b>数据库层 CAS</b>（{@link PositionManagementService#closePosition}）：
     *       {@code WHERE status=OPEN} 条件更新，即使两个线程均绕过应用层锁（如多节点部署），
     *       也只有一个线程能成功写入，另一个因 rows=0 而放弃后续结算。</li>
     * </ol>
     */
    public void executeClose(Position position) {
        close(position, false);
    }

    /** 页面手动平仓：现货实盘卖单不限频，没有成交时抛出原因 */
    public void executeManualClose(Position position) {
        close(position, true);
    }

    private void close(Position position, boolean manual) {
        ReentrantLock lock = positionCloseLocks.computeIfAbsent(position.getId(), id -> new ReentrantLock(true));
        if (!lock.tryLock() && !lockAfterTpBooking(lock, position.getId())) {
            log.info("[Close] Position {} is already being closed by another thread, skipping duplicate close",
                    position.getId());
            return;
        }
        try {
            executeCloseInternal(position, manual);
        } finally {
            lock.unlock();
        }
    }

    /** 挂单成交正在入账时持锁只有毫秒级，短暂等待，避免止损推迟一个周期 */
    private boolean lockAfterTpBooking(ReentrantLock lock, Long positionId) {
        if (tpMaker == null || !tpMaker.isBooking(positionId)) return false;
        try {
            return lock.tryLock(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 止盈挂单成交入账之后：平完则撤掉剩余的开仓挂单，并发成交通知 */
    void afterTakeProfitFill(Order order, boolean closed) {
        if (closed && order.getStrategyId() != null) {
            cancelResting(order.getStrategyId(), order.getSide() == OrderSide.BUY ? OrderSide.SELL : OrderSide.BUY);
        }
        compositeTradeNotifier.notifyOrderFilled(order);
    }

    /**
     * 平仓实际执行逻辑（在 per-position 锁保护下调用）。
     */
    private void executeCloseInternal(Position position, boolean manual) {
        // 在锁保护下再次确认持仓仍为 OPEN（双重检验：应用层串行 + DB 层 CAS 兜底）
        if (!positionManagementService.isStillOpen(position.getId())) {
            log.info("[Close] Position {} is no longer OPEN, skipping duplicate close", position.getId());
            return;
        }
        // TARGET 策略的持仓可能刚被 4h 档位调仓改变，而调用方（止损线程、人工平仓）拿到的可能是调仓前读到的对象。
        // 持仓锁内按数据库的最新数据平仓，避免用旧的数量、均价、已实现盈亏覆盖数据库。
        // SIGNAL 策略和没有关联策略的持仓不做这一步，行为不变。
        if (position.getStrategyId() != null) {
            Strategy owner = strategyRefMapper.selectById(position.getStrategyId());
            if (owner != null && StrategyType.isTarget(owner.getStrategyType())) {
                BigDecimal oldStop = position.getStopLoss();
                BigDecimal triggerPrice = position.getStopTriggerPrice();
                refreshTargetPositionInLock(position);
                // 第 2 期遗留：止损线程用加锁前读到的止损价判断。锁内刷新后若止损价已改变，
                // 且触发价没有碰到新止损价，就不平仓。SIGNAL / 人工平仓（无 stopTriggerPrice）不受影响。
                // 锁内止损价为 null 表示页面上已关闭止损，同样不平仓。
                if (triggerPrice != null && oldStop != null
                        && (position.getStopLoss() == null || oldStop.compareTo(position.getStopLoss()) != 0)) {
                    boolean isShort = position.getSide() == PositionSide.SHORT;
                    boolean stillTriggered = position.getStopLoss() != null && (isShort
                            ? triggerPrice.compareTo(position.getStopLoss()) >= 0
                            : triggerPrice.compareTo(position.getStopLoss()) <= 0);
                    if (!stillTriggered) {
                        log.info("[Close] TARGET position {} stopLoss changed in lock ({} -> {}), trigger {} no longer hits, skip close",
                                position.getId(), oldStop, position.getStopLoss(), triggerPrice);
                        return;
                    }
                }
            }
        }
        MarketType marketType = position.getMarketType();
        boolean isFutures = marketType != null && marketType.isFutures();

        if (position.getTradeMode() == ExecutionMode.PAPER) {
            BigDecimal currentPrice = paperTradingService.getCurrentPrice(
                    position.getExchange(), position.getSymbol());
            if (currentPrice == null) {
                log.warn("[Close] No price data for {} {}, cannot close position {}",
                        position.getExchange(), position.getSymbol(), position.getId());
                return;
            }
            positionManagementService.closePosition(position, currentPrice,
                    tradeFeeService.estimate(position.getStrategyId(), currentPrice, position.getQuantity()));
            return;
        }

        if (isFutures && !prepareLiveFuturesClose(position)) return;
        if (!isFutures && !prepareLiveSpotClose(position)) {
            if (manual && positionManagementService.isStillOpen(position.getId())) {
                throw new BizException(GlobalError.PARAM_ERROR.getCode(), "还有结果未确认的卖单，暂不能平仓");
            }
            return;
        }
        if (!isFutures && !manual && !claimAutoSell(position.getId())) return;

        // 确定平仓方向：平 LONG → SELL；平 SHORT → BUY
        OrderSide closeSide = (isFutures && position.getSide() == PositionSide.SHORT)
                ? OrderSide.BUY : OrderSide.SELL;

        // 现货平仓：对仓位数量做防御性步长对齐，避免因历史数据精度偏差导致 Binance
        // 截断后留下无法再次平仓的微小残余仓位；合约由 Binance 自行对齐，无需处理。
        BigDecimal closeQty = position.getQuantity();
        if (!isFutures) {
            try {
                BigDecimal stepSize = binanceTradeClient.getStepSize(position.getSymbol());
                if (stepSize != null && stepSize.compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal steps = closeQty.divide(stepSize, 0, RoundingMode.DOWN);
                    closeQty = steps.multiply(stepSize).stripTrailingZeros();
                }
            } catch (Exception e) {
                log.warn("[Close] Failed to align close qty for {}: {}, using original qty={}",
                        position.getSymbol(), e.getMessage(), closeQty);
            }
        }

        Order order = new Order();
        order.setStrategyId(position.getStrategyId());
        order.setAccountId(position.getAccountId());
        order.setExchange(position.getExchange());
        order.setSymbol(position.getSymbol());
        order.setSide(closeSide);
        order.setOrderType(OrderType.MARKET);
        order.setQuantity(closeQty);
        order.setTradeMode(ExecutionMode.LIVE);
        order.setMarketType(marketType);
        order.setReduceOnly(isFutures);
        order.setStatus(OrderStatus.SUBMITTED);
        insertOrder(order);

        log.info("[Close] Submitting live {} order for position {}: {} {} qty={} reduceOnly={}",
                closeSide, position.getId(), position.getExchange(), position.getSymbol(),
                closeQty, order.isReduceOnly());

        doExecute(order, null);
        if (tpMaker != null) tpMaker.syncIfFilledByTp(position, order);
        if (isFutures) afterFullClose(position, order);
        else if (manual) throwIfNotSold(order);
    }

    /**
     * TARGET 持仓：在持仓锁内把数据库里的最新数据同步到传入的对象，再用它走原来的平仓流程
     * （{@link PositionManagementService#closePosition} 的 CAS 不变）。
     * 先同步再平仓，平仓后调用方手里的对象就是最新状态：后面的止损暂停判断会读取它的已实现盈亏。
     */
    private void refreshTargetPositionInLock(Position position) {
        Position latest = positionManagementService.getById(position.getId());
        if (latest == null || latest.getStatus() != PositionStatus.OPEN) {
            return;
        }
        position.setQuantity(latest.getQuantity());
        position.setEntryPrice(latest.getEntryPrice());
        position.setSpotRefPrice(latest.getSpotRefPrice());
        position.setRealizedPnl(latest.getRealizedPnl());
        position.setCurrentPrice(latest.getCurrentPrice());
        position.setUnrealizedPnl(latest.getUnrealizedPnl());
        position.setStopLoss(latest.getStopLoss());
        position.setStopLossStage(latest.getStopLossStage());
        position.setSuperTrendStopLoss(latest.getSuperTrendStopLoss());
        position.setTakeProfit(latest.getTakeProfit());
        position.setTakeProfitStage(latest.getTakeProfitStage());
        position.setInitialQuantity(latest.getInitialQuantity());
        position.setHighestPrice(latest.getHighestPrice());
        position.setLowestPrice(latest.getLowestPrice());
        position.setOpenBarCount(latest.getOpenBarCount());
        log.info("[Close] TARGET position {} refreshed in lock before closing: quantity={} entryPrice={} realizedPnl={}",
                position.getId(), position.getQuantity(), position.getEntryPrice(), position.getRealizedPnl());
    }

    /**
     * 分阶段止盈：对持仓做部分减仓（中段或 Σ&lt;100% 的末段）。
     * <p>
     * 与 {@link #executeClose(Position)} 共用 per-position 锁（{@code positionCloseLocks}），
     * 确保「部分平 / 全平 / 止损平」三路径串行。
     * </p>
     * <ul>
     *   <li>partialQty 已由调用方按 stepSize 向下对齐（现货）；若 ≥ position.quantity，退化为 executeClose。</li>
     *   <li>inflight 防重：本持仓存在未结算的 reduceOnly/SELL 订单时本轮跳过，等下一次扫描。</li>
     *   <li>fill 回调由 {@link PositionManagementService#updatePosition} 的减仓分支推进
     *       {@code takeProfitStage}，并按 {@code moveStopToBreakevenAfterStage} 触发保本上移。</li>
     * </ul>
     *
     * @param position    要部分平仓的持仓
     * @param partialQty  本次减仓数量（base asset）
     * @param targetStage 本次推进到的目标 stage（1/2/3）
     */
    public void executePartialClose(Position position, BigDecimal partialQty, int targetStage) {
        if (partialQty == null || partialQty.compareTo(BigDecimal.ZERO) <= 0) {
            log.warn("[PartialClose] Invalid qty {} for position {}, skipping", partialQty, position.getId());
            return;
        }
        ReentrantLock lock = positionCloseLocks.computeIfAbsent(position.getId(), id -> new ReentrantLock(true));
        if (!lock.tryLock()) {
            log.info("[PartialClose] Position {} is busy (full close in progress), skip stage {}",
                    position.getId(), targetStage);
            return;
        }
        try {
            executePartialCloseInternal(position, partialQty, targetStage);
        } finally {
            lock.unlock();
        }
    }

    private void executePartialCloseInternal(Position position, BigDecimal partialQty, int targetStage) {
        // 锁内复查：持仓仍 OPEN，stage 没被其他线程推进过
        if (!positionManagementService.isStillOpen(position.getId())) {
            log.info("[PartialClose] Position {} no longer OPEN, skipping stage {}",
                    position.getId(), targetStage);
            return;
        }
        Integer dbStage = positionManagementService.getTakeProfitStage(position.getId());
        int currentStage = dbStage == null ? 0 : dbStage;
        if (currentStage >= targetStage) {
            log.info("[PartialClose] Position {} stage already {} (target {}), skip duplicate",
                    position.getId(), currentStage, targetStage);
            return;
        }

        if (position.getTradeMode() == ExecutionMode.LIVE && position.getMarketType() != null
                && position.getMarketType().isFutures()) {
            if (!prepareLiveFuturesClose(position)) return;
            // 对账可能刚补记了本档的成交
            Integer stage = positionManagementService.getTakeProfitStage(position.getId());
            if (stage != null && stage >= targetStage) return;
        } else if (position.getTradeMode() == ExecutionMode.LIVE) {
            if (!prepareLiveSpotClose(position)) return;
            Integer stage = positionManagementService.getTakeProfitStage(position.getId());
            if (stage != null && stage >= targetStage) return;
        }

        // inflight 防重：本持仓存在未结算的减仓订单 → 本轮跳过
        if (positionManagementService.hasInflightReduceOrder(position)) {
            log.info("[PartialClose] Position {} has inflight reduce order, skip stage {} this round",
                    position.getId(), targetStage);
            return;
        }

        MarketType marketType = position.getMarketType();
        boolean isFutures = marketType != null && marketType.isFutures();
        BigDecimal remainQty = position.getQuantity();

        // 数量退化：partial >= 剩余 → 直接全平（最后一档扫尾 / 配置异常兜底）
        if (partialQty.compareTo(remainQty) >= 0) {
            log.info("[PartialClose] partialQty {} >= remain {} for position {}, degrade to full close",
                    partialQty, remainQty, position.getId());
            executeCloseInternal(position, false);
            return;
        }

        // 现货对齐 stepSize（向下截断），合约由 Binance 端对齐
        BigDecimal closeQty = partialQty;
        if (!isFutures) {
            try {
                BigDecimal stepSize = binanceTradeClient.getStepSize(position.getSymbol());
                if (stepSize != null && stepSize.compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal steps = closeQty.divide(stepSize, 0, RoundingMode.DOWN);
                    closeQty = steps.multiply(stepSize).stripTrailingZeros();
                }
            } catch (Exception e) {
                log.warn("[PartialClose] Failed to align qty for {}: {}, using original {}",
                        position.getSymbol(), e.getMessage(), closeQty);
            }
        }
        if (closeQty == null || closeQty.compareTo(BigDecimal.ZERO) <= 0) {
            log.warn("[PartialClose] Aligned qty is zero for position {}, skip stage {}",
                    position.getId(), targetStage);
            return;
        }
        if (closeQty.compareTo(remainQty) >= 0) {
            // 对齐后仍 >= 剩余，走全平路径
            log.info("[PartialClose] Aligned qty {} >= remain {}, fallback to full close for position {}",
                    closeQty, remainQty, position.getId());
            executeCloseInternal(position, false);
            return;
        }

        if (position.getTradeMode() == ExecutionMode.PAPER) {
            BigDecimal currentPrice = paperTradingService.getCurrentPrice(
                    position.getExchange(), position.getSymbol());
            if (currentPrice == null) {
                log.warn("[PartialClose] No price for {} {}, skip stage {}",
                        position.getExchange(), position.getSymbol(), targetStage);
                return;
            }
            positionManagementService.reducePosition(position, closeQty, currentPrice,
                    tradeFeeService.estimate(position.getStrategyId(), currentPrice, closeQty), targetStage);
            applyBreakevenIfConfigured(position, targetStage);
            return;
        }

        // LIVE：提交 reduceOnly / SELL 减仓单
        if (!isFutures && !claimAutoSell(position.getId())) return;
        OrderSide closeSide = (isFutures && position.getSide() == PositionSide.SHORT)
                ? OrderSide.BUY : OrderSide.SELL;
        Order order = new Order();
        order.setStrategyId(position.getStrategyId());
        order.setAccountId(position.getAccountId());
        order.setExchange(position.getExchange());
        order.setSymbol(position.getSymbol());
        order.setSide(closeSide);
        order.setOrderType(OrderType.MARKET);
        order.setQuantity(closeQty);
        order.setTradeMode(ExecutionMode.LIVE);
        order.setMarketType(marketType);
        order.setReduceOnly(isFutures);
        order.setPartialClose(true);
        order.setStatus(OrderStatus.SUBMITTED);
        // 借用 takeProfitStage 字段透传目标 stage 给 fill 回调（在 updatePosition 减仓分支识别）
        order.setTakeProfitStage(targetStage);
        insertOrder(order);

        log.info("[PartialClose] Submitting live {} reduce {} for position {} stage {}: qty={}",
                closeSide, isFutures ? "(reduceOnly)" : "", position.getId(), targetStage, closeQty);

        doExecute(order, null);

        // doExecute → updatePosition 减仓分支已经推进 stage；此处尝试触发保本钩子
        applyBreakevenIfConfigured(position, targetStage);
    }

    /**
     * 分阶段止盈：触发指定档后，若策略配置了 moveStopToBreakevenAfterStage = newStage，
     * 将止损上移到入场价并把 stopLossStage 标为 BREAKEVEN。
     * 与移动 ATR 止损在配置层已互斥（StrategyServiceImpl 校验）。
     * <p>
     * 调用前提：targetStage 实际推进成功（DB 中 takeProfitStage >= newStage）。
     * 若 LIVE 减仓单失败（REJECTED / 未 fill），fill 回调未推进 stage，本方法不应修改止损。
     * </p>
     */
    private void applyBreakevenIfConfigured(Position position, int newStage) {
        if (position.getStrategyId() == null) return;
        Strategy strategy = strategyRefMapper.selectById(position.getStrategyId());
        if (strategy == null || strategy.getMoveStopToBreakevenAfterStage() == null
                || strategy.getMoveStopToBreakevenAfterStage() <= 0) {
            return;
        }
        if (strategy.getMoveStopToBreakevenAfterStage() != newStage) return;
        // 重新从 DB 读取最新持仓（部分平仓后 quantity / entryPrice 可能已变）
        Position fresh = positionManagementService.getById(position.getId());
        if (fresh == null || fresh.getStatus() != PositionStatus.OPEN) return;
        // 关键校验：stage 必须已经推进到 newStage（防止 LIVE 减仓单失败时误触发保本上移）
        if (fresh.getTakeProfitStage() == null || fresh.getTakeProfitStage() < newStage) {
            log.info("[Staged TP] Breakeven skipped: position={} stage not advanced (db={}, expected>={})",
                    fresh.getId(), fresh.getTakeProfitStage(), newStage);
            return;
        }
        // 幂等：若止损已经在保本价（或更高，譬如已进入 TRAILING），不再下移
        BigDecimal entry = fresh.triggerBasePrice();
        if (entry == null) return;
        if (fresh.getStopLossStage() == StopLossStage.BREAKEVEN
                || fresh.getStopLossStage() == StopLossStage.TRAILING) {
            log.debug("[Staged TP] Breakeven idempotent skip: position={} already at stage={}",
                    fresh.getId(), fresh.getStopLossStage());
            return;
        }
        fresh.setStopLoss(entry.setScale(8, RoundingMode.HALF_UP));
        fresh.setStopLossStage(StopLossStage.BREAKEVEN);
        positionManagementService.updateStopLossTakeProfit(fresh);
        log.info("[Staged TP] Breakeven applied: position={} stage={} stopLoss=basePrice={}",
                fresh.getId(), newStage, entry);
    }

    /**
     * 确认 PENDING 订单（MANUAL 模式）
     *
     * @param strategy 传 null 时按订单的策略 ID 查出；开仓后的止损止盈、杠杆和保证金模式都取自它
     */
    public void confirmOrder(Long orderId, Strategy strategy) {
        Order order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new BizException(GlobalError.TRADE_ORDER_NOT_FOUND);
        }
        if (order.getStatus() != OrderStatus.PENDING) {
            throw new BizException(GlobalError.TRADE_ORDER_CANNOT_CANCEL);
        }
        if (order.getStrategyId() == null) {
            submitConfirmed(order, strategy);
            return;
        }
        ReentrantLock lock = getLockForStrategy(order.getStrategyId());
        lock.lock();
        try {
            if (order.getTradeMode() == ExecutionMode.LIVE && !order.isReduceOnly()
                    && order.getMarketType() != null && order.getMarketType().isFutures()
                    && (hasUnconfirmedOpen(order.getStrategyId()) || hasExtraPending(order.getStrategyId()))) {
                throw new BizException(GlobalError.TRADE_API_ERROR, "该策略还有结果未确认的开仓单，暂不能下单");
            }
            boolean liveSpot = isLiveSpot(order);
            if (liveSpot && order.getSide() == OrderSide.BUY && hasUnconfirmedSpotBuy(order.getStrategyId())) {
                throw new BizException(GlobalError.TRADE_API_ERROR, "该策略还有结果未确认的开仓单，暂不能下单");
            }
            Strategy source = strategy != null ? strategy : strategyRefMapper.selectById(order.getStrategyId());
            if (source == null && isOpening(order)) {
                throw new BizException(GlobalError.STRATEGY_NOT_FOUND.getCode(),
                        "订单所属策略已删除，无法设置止损止盈，不能开仓");
            }
            if (isOpening(order) && positionManagementService.findOpenPosition(order.getStrategyId(),
                    order.getAccountId(), order.getExchange(), order.getSymbol()) != null) {
                throw new BizException(GlobalError.PARAM_ERROR.getCode(), "已有持仓，请先平仓或拒绝该订单");
            }
            if (liveSpot && order.getSide() == OrderSide.SELL) {
                confirmSpotSell(order, source);
                return;
            }
            submitConfirmed(order, source);
        } finally {
            lock.unlock();
        }
    }

    /** 合约看 reduceOnly；现货只有买入是开仓 */
    private static boolean isOpening(Order order) {
        boolean futures = order.getMarketType() != null && order.getMarketType().isFutures();
        return futures ? !order.isReduceOnly() : order.getSide() == OrderSide.BUY;
    }

    private void submitConfirmed(Order order, Strategy strategy) {
        order.setStatus(OrderStatus.SUBMITTED);
        if (isLiveFutures(order)) {
            order.setClientOrderId(clientOrderId(order));
            if (!order.isReduceOnly()) paperTradingService.recordSpotRefPrice(order);
        } else if (isLiveSpot(order)) {
            trackSpot(order);
        }
        claimPending(order);
        doExecute(order, strategy);
    }

    /** 只有库里仍是 PENDING 才能改状态：重复点击确认，或确认与拒绝同时到达时，只有一个生效 */
    private void claimPending(Order order) {
        int rows = orderMapper.update(order, new LambdaUpdateWrapper<Order>()
                .eq(Order::getId, order.getId())
                .eq(Order::getStatus, OrderStatus.PENDING));
        if (rows != 1) {
            throw new BizException(GlobalError.TRADE_ORDER_CANNOT_CANCEL.getCode(), "订单已处理，请刷新后查看");
        }
    }

    /**
     * 拒绝 PENDING 订单
     */
    public void rejectOrder(Long orderId) {
        Order order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new BizException(GlobalError.TRADE_ORDER_NOT_FOUND);
        }
        if (order.getStatus() != OrderStatus.PENDING) {
            throw new BizException(GlobalError.TRADE_ORDER_CANNOT_CANCEL);
        }
        order.setStatus(OrderStatus.REJECTED);
        claimPending(order);
    }

    // ─── 内部执行 ─────────────────────────────────────────────

    private void doExecute(Order order, Strategy strategy) {
        if (isLiveSpot(order)) {
            executeSpotOrder(order, strategy);
            return;
        }
        boolean liveFutures = isLiveFutures(order);
        if (liveFutures) {
            order.setClientOrderId(clientOrderId(order));
        }
        boolean liveClose = liveFutures && order.isReduceOnly();
        boolean liveOpen = liveFutures && !order.isReduceOnly();
        // true 之后订单可能已在交易所，任何本地异常都不能把它记为 REJECTED
        boolean sent = false;
        boolean notify = true;
        try {
            // 订单号必须先于下单落库，进程中途退出后才能凭它核实结果
            if (liveFutures) orderMapper.updateById(order);

            if (order.getTradeMode() == ExecutionMode.PAPER) {
                // 平仓单不传 strategy，需自行查出费率，否则平仓手续费会漏算
                Strategy feeStrategy = strategy != null || order.getStrategyId() == null
                        ? strategy : strategyRefMapper.selectById(order.getStrategyId());
                BigDecimal feeRate = feeStrategy != null ? feeStrategy.getFeeRate() : null;
                paperTradingService.simulateFill(order, feeRate);
            } else {
                if (applySlippageProtection(order)) {
                    // 合约开仓前设置杠杆和保证金模式（幂等，仅对非平仓订单）
                    MarketType mt = order.getMarketType();
                    if (mt != null && mt.isFutures() && !order.isReduceOnly() && strategy != null) {
                        setupFuturesAccount(order, strategy);
                    }
                    if (liveOpen) {
                        // 限价单可能部分成交，订单类型须在下单前落库，重启后才认得出
                        if (order.getOrderType() == OrderType.LIMIT) orderMapper.updateById(order);
                        String[] credentials = accountService.getDecryptedCredentials(order.getAccountId());
                        sent = true;
                        notify = placeLiveOpen(order, credentials[0], credentials[1]);
                    } else {
                        executeLive(order);
                        sent = liveClose;
                    }
                }
            }

            if (liveClose) {
                finishLiveClose(order);
                return;
            }
            if (liveOpen) {
                if (order.getOrderType() == OrderType.LIMIT && order.getStatus() == OrderStatus.SUBMITTED) {
                    claimResult(order);
                    // 限价单还挂着：已成交的部分立即入账并设止损
                    Order fresh = orderMapper.selectById(order.getId());
                    if (fresh != null) reconcileOpenLocked(fresh);
                    // 有成交时首笔入账已发过通知；一笔没成交才在这里发
                    Order after = orderMapper.selectById(order.getId());
                    if (notify && (after == null || after.getBookedQuantity() == null
                            || after.getBookedQuantity().signum() == 0)) {
                        compositeTradeNotifier.notifyOrderFilled(order);
                    }
                } else {
                    finishLiveOpen(order, strategy, notify);
                }
                return;
            }
            orderMapper.updateById(order);

            if (order.getStatus() == OrderStatus.FILLED || order.getStatus() == OrderStatus.SIMULATED) {
                // 步长对齐（仅现货；合约由 BinanceFuturesClient 在下单前已对齐）
                MarketType mt = order.getMarketType();
                if (mt == null || !mt.isFutures()) {
                    BigDecimal stepSize = binanceTradeClient.getStepSize(order.getSymbol());
                    BigDecimal steps = order.getFilledQuantity().divide(stepSize, 0, RoundingMode.DOWN);
                    BigDecimal positionQuantity = steps.multiply(stepSize).stripTrailingZeros();
                    order.setFilledQuantity(positionQuantity);
                }

                // 模拟盘合约开仓：把策略的杠杆和保证金模式带到持仓（实盘在 finishLiveOpen 里设置）
                if (mt != null && mt.isFutures() && !order.isReduceOnly() && strategy != null) {
                    order.setLeverage(strategy.getLeverage());
                    order.setMarginType(strategy.getMarginType());
                }

                positionManagementService.updatePosition(order);

                // 设置止盈止损（开仓订单 + 策略有配置；含现货BUY和合约SHORT开仓）
                if (strategy != null && !order.isReduceOnly()) {
                    setStopLossTakeProfit(order, strategy);
                }
            }

            compositeTradeNotifier.notifyOrderFilled(order);

        } catch (Exception e) {
            if (sent) {
                // 订单已发给交易所，此处是本地写库失败。标记为 REJECTED 会重复平仓或漏记开仓，
                // 保持 SUBMITTED 由对账任务重新入账
                log.error("[Trade] Order {} was sent but saving the result failed: {}",
                        order.getClientOrderId(), e.getMessage(), e);
                return;
            }
            order.setStatus(OrderStatus.REJECTED);
            order.setErrorMsg(e.getMessage());
            orderMapper.updateById(order);
            log.error("Trade execution failed for order {}: {}", order.getId(), e.getMessage(), e);
        }
    }

    private static boolean isLiveFutures(Order order) {
        return order.getTradeMode() == ExecutionMode.LIVE
                && order.getMarketType() != null && order.getMarketType().isFutures();
    }

    private static String clientOrderId(Order order) {
        return (order.isReduceOnly() ? "vxc" : "vxo") + order.getId();
    }

    /**
     * 实盘订单在插入时就带上自定义订单号：进程在任何时刻退出，库里的 SUBMITTED 订单都能凭它核实。
     */
    private void insertOrder(Order order) {
        if (isLiveFutures(order)) {
            order.setId(IdWorker.getId());
            order.setClientOrderId(clientOrderId(order));
            if (!order.isReduceOnly()) paperTradingService.recordSpotRefPrice(order);
        } else if (isLiveSpot(order)) {
            order.setId(IdWorker.getId());
            trackSpot(order);
        }
        orderMapper.insert(order);
    }

    // ─── 合约实盘开仓 ─────────────────────────────────────

    /**
     * 发出开仓单。只有交易所明确拒单或确定没发出才记 REJECTED；
     * 结果不明时按订单号查单（标准与平仓、TARGET 相同），绝不重发。
     */
    private boolean placeLiveOpen(Order order, String apiKey, String apiSecret) {
        long startedAt = System.nanoTime();
        String error;
        try {
            executeLiveFutures(order, apiKey, apiSecret, order.getMarketType());
            return true;
        } catch (BinanceFuturesClient.OrderNotSentException e) {
            reject(order, e.getMessage());
            return false;
        } catch (Exception e) {
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
        if (FuturesCloseService.isDefinitiveRejection(error)) {
            reject(order, error);
            return false;
        }
        log.warn("[Open] Order {} result unknown: {}", order.getClientOrderId(), error);
        FuturesCloseService.Lookup lookup;
        try {
            lookup = futuresCloseService.confirm(order, apiKey, apiSecret,
                    (System.nanoTime() - startedAt) / 1_000_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            lookup = FuturesCloseService.Lookup.UNRESOLVED;
        }
        if (lookup == FuturesCloseService.Lookup.NOT_FOUND) {
            reject(order, "交易所不存在该订单，未成交: " + error);
        } else if (lookup == FuturesCloseService.Lookup.UNRESOLVED) {
            order.setStatus(OrderStatus.SUBMITTED);
            order.setErrorMsg("开仓结果待确认");
            alertUnconfirmedOpen(order);
        }
        // 与原来一致：下单抛异常的情况不发订单通知；查单确认到成交才发
        return lookup == FuturesCloseService.Lookup.FINAL && order.getStatus() == OrderStatus.FILLED;
    }

    private static void reject(Order order, String message) {
        order.setStatus(OrderStatus.REJECTED);
        order.setErrorMsg(message);
    }

    private void alertUnconfirmedOpen(Order order) {
        if (unconfirmedAlerted.add(order.getId())) {
            compositeTradeNotifier.notifyCloseFailureAsync(order, "OPEN_UNCONFIRMED",
                    "开仓单结果暂时无法确认，系统会继续查单，期间该策略不再开仓。请在币安核对 "
                            + order.getSymbol() + "，订单号 " + order.getClientOrderId());
        }
    }

    /** 开仓结果落库：有成交则订单、持仓、止损同一事务，手续费在事务之后 */
    private void finishLiveOpen(Order order, Strategy strategy, boolean notify) {
        if (order.getStatus() == OrderStatus.SUBMITTED) {
            claimResult(order); // 仍是 SUBMITTED，只保存交易所订单号和说明
            if (notify) compositeTradeNotifier.notifyOrderFilled(order);
            return;
        }
        if (strategy != null) {
            order.setLeverage(strategy.getLeverage());
            order.setMarginType(strategy.getMarginType());
        }
        boolean filled = order.getStatus() == OrderStatus.FILLED;
        boolean settled;
        try {
            settled = settlement.settle(order, () -> {
                positionManagementService.updatePosition(order);
                if (strategy != null) {
                    setStopLossTakeProfit(order, strategy);
                }
                Position position = positionOf(order);
                return position == null ? null : position.getId();
            });
        } catch (RuntimeException e) {
            if (filled) alertBookingFailed(order, "本地暂无持仓和止损");
            throw e;
        }
        if (!settled) return;
        unconfirmedAlerted.remove(order.getId());
        bookPendingFee(order);
        if (tpMaker != null) tpMaker.nudge();
        if (notify) compositeTradeNotifier.notifyOrderFilled(order);
    }

    /** 交易所已成交但本地入账事务失败：每张订单告警一次，订单保持 SUBMITTED 继续重试 */
    private void alertBookingFailed(Order order, String state) {
        if (bookingFailedAlerted.add(order.getId())) {
            String kind = isLiveSpot(order) && order.getSide() == OrderSide.SELL ? "卖出单" : "开仓单";
            compositeTradeNotifier.notifyCloseFailureAsync(order, "BOOKING_FAILED",
                    kind + "已在交易所成交，但本地入账失败，" + state + "。系统会继续重试，请在币安核对 "
                            + order.getSymbol() + "，订单号 " + order.getClientOrderId());
        }
    }

    /** 订单对应方向的 OPEN 持仓 */
    private Position positionOf(Order order) {
        boolean longSide = (order.getSide() == OrderSide.BUY) != order.isReduceOnly();
        return positionManagementService.findOpenPosition(order.getStrategyId(), order.getAccountId(),
                order.getExchange(), order.getSymbol(), longSide ? PositionSide.LONG : PositionSide.SHORT);
    }

    /** 查手续费（事务外）并记账；失败时保留 fee_pending，由轮询任务重试 */
    public void bookPendingFee(Order order) {
        if (!Boolean.TRUE.equals(order.getFeePending())) return;
        if (isTrackedSpot(order)) {
            bookSpotFee(order, null);
            return;
        }
        try {
            settlement.applyFee(order, tradeFeeService.resolveLiveFuturesFill(order));
        } catch (Exception e) {
            order.setFeePending(true);
            log.error("[Fee] Failed to book fee for order {}: {}", order.getId(), e.getMessage(), e);
        }
    }

    /**
     * 核实一张结果未知或仍挂着的开仓单。供定时任务和手动同步调用；
     * 拿策略锁，与信号线程互斥。不受 enabled / auto_trade 影响。
     */
    public void reconcileOpenOrder(Order order) {
        ReentrantLock lock = getLockForStrategy(order.getStrategyId());
        lock.lock();
        try {
            Order fresh = orderMapper.selectById(order.getId());
            if (fresh != null && fresh.getStatus() == OrderStatus.SUBMITTED) {
                reconcileOpenLocked(fresh);
            }
        } finally {
            lock.unlock();
        }
    }

    private void reconcileOpenLocked(Order order) {
        JSONObject remote;
        try {
            String[] credentials = accountService.getDecryptedCredentials(order.getAccountId());
            remote = findOpen(order, credentials);
            if (remote == null) {
                // 刚发出的订单查不到不能说明不存在
                LocalDateTime since = order.getUpdateTime() != null ? order.getUpdateTime() : order.getCreateTime();
                if (since != null && Duration.between(since, LocalDateTime.now(ZoneOffset.UTC)).toMillis()
                        < OPEN_NOT_FOUND_AFTER_MS) {
                    return;
                }
                futuresCloseService.sleep(1000);
                remote = findOpen(order, credentials);
                if (remote == null) {
                    reject(order, "交易所不存在该订单，未成交");
                    finishLiveOpen(order, null, false);
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (Exception e) {
            log.warn("[Open] Lookup of order {} failed: {}", order.getClientOrderId(), e.getMessage());
            alertUnconfirmedOpen(order);
            return;
        }

        if (order.getOrderType() == OrderType.LIMIT) {
            progressLimit(order, remote);
            return;
        }
        if (!futuresCloseService.applyIfTerminal(order, remote)) {
            claimResult(order);
            return;
        }
        order.setErrorMsg(null);
        Strategy strategy = order.getStrategyId() == null
                ? null : strategyRefMapper.selectById(order.getStrategyId());
        finishLiveOpen(order, strategy, order.getStatus() == OrderStatus.FILLED);
    }

    private JSONObject findOpen(Order order, String[] credentials) {
        return binanceFuturesClient.findOrderByClientId(credentials[0], credentials[1], order.getSymbol(),
                order.getClientOrderId(), order.getMarketType());
    }

    // ─── 限价开仓单（滑点保护）的增量成交 ─────────────────

    /**
     * 按查单结果处理一张限价开仓单：有新成交就入账增量，到终态才结束订单。
     * 不依赖策略锁，撤单和查单都在事务外。order 必须是刚从库里读出的。
     */
    private void progressLimit(Order order, JSONObject remote) {
        BigDecimal booked = order.getBookedQuantity() == null ? BigDecimal.ZERO : order.getBookedQuantity();
        if (!FuturesCloseService.TERMINAL.contains(remote.getString("status")) && positionClosed(order)) {
            // 持仓已经平掉，剩余部分不能再成交
            remote = cancelAndQuery(order);
            if (remote == null) return;
        }
        boolean terminal = FuturesCloseService.TERMINAL.contains(remote.getString("status"));
        if (remote.getString("orderId") != null) order.setExchangeOrderId(remote.getString("orderId"));
        BigDecimal executed = remote.getBigDecimal("executedQty");
        if (executed == null) executed = BigDecimal.ZERO;

        if (executed.compareTo(booked) < 0) {
            alertOnce(order, "OPEN_UNCONFIRMED", "交易所累计成交 " + executed.toPlainString()
                    + " 小于已入账 " + booked.toPlainString() + "，请在币安核对 " + order.getClientOrderId());
            return;
        }
        if (executed.compareTo(booked) == 0) {
            if (terminal) {
                settlement.updateResting(order, booked,
                        booked.signum() > 0 ? OrderStatus.FILLED : OrderStatus.CANCELLED);
            } else if (order.getExchangeOrderId() != null) {
                settlement.updateResting(order, booked, OrderStatus.SUBMITTED);
            }
            return;
        }

        BigDecimal delta = executed.subtract(booked);
        BigDecimal bookedQuote = order.getBookedQuote() == null ? BigDecimal.ZERO : order.getBookedQuote();
        BigDecimal price = incrementPrice(remote, delta, bookedQuote);
        if (price == null) return;

        Order increment = copyFill(order, delta, price);
        Strategy strategy = strategyRefMapper.selectById(order.getStrategyId());
        if (strategy != null) {
            increment.setLeverage(strategy.getLeverage());
            increment.setMarginType(strategy.getMarginType());
        }
        order.setStatus(terminal ? OrderStatus.FILLED : OrderStatus.SUBMITTED);
        order.setBookedQuantity(executed);
        order.setBookedQuote(bookedQuote.add(price.multiply(delta)));
        order.setFilledQuantity(executed);
        order.setFilledPrice(order.getBookedQuote().divide(executed, 10, RoundingMode.HALF_UP));
        order.setErrorMsg(null);

        // 与平仓串行；拿不到就留给下一次轮询
        Position current = positionOf(order);
        ReentrantLock lock = current == null ? null : positionCloseLock(current.getId());
        if (lock != null && !lock.tryLock()) return;
        boolean done;
        try {
            done = settlement.bookIncrement(order, booked, () -> applyIncrement(order, increment, strategy));
        } catch (RuntimeException e) {
            alertBookingFailed(order, booked.signum() == 0 ? "本地暂无持仓和止损"
                    : "本地只记了 " + booked.toPlainString() + "，其余没有计入持仓和止损");
            throw e;
        } finally {
            if (lock != null) lock.unlock();
        }
        if (!done) return;
        unconfirmedAlerted.remove(order.getId());
        order.setFeePending(true);
        bookPendingFee(order);
        if (booked.signum() == 0) compositeTradeNotifier.notifyOrderFilled(order);
        if (Boolean.TRUE.equals(order.getCloseExtra())) closeExtraPosition(order);
    }

    /** 事务内：把一笔增量并入持仓，返回持仓 ID */
    private Long applyIncrement(Order order, Order increment, Strategy strategy) {
        boolean extra = positionClosed(order);
        Position existing = positionOf(increment);
        boolean progressed = existing != null
                && ((existing.getTakeProfitStage() != null && existing.getTakeProfitStage() > 0)
                || existing.getStopLossStage() == StopLossStage.BREAKEVEN
                || existing.getStopLossStage() == StopLossStage.TRAILING);
        if (progressed) {
            positionManagementService.addKeepingStages(existing, increment.getFilledQuantity(),
                    increment.getFilledPrice(), increment.getSpotRefPrice());
        } else {
            positionManagementService.updatePosition(increment);
            if (strategy != null) setStopLossTakeProfit(increment, strategy);
        }
        Position position = positionOf(increment);
        if (position == null) throw new IllegalStateException("增量成交后没有找到持仓, order=" + order.getId());
        if (extra) {
            order.setCloseExtra(true);
            positionManagementService.clearTakeProfit(position.getId());
        }
        return position.getId();
    }

    /**
     * 本单对应的持仓是否已经平掉。依据都在库里，重启后仍成立：成交进入过的持仓已不是 OPEN，
     * 或本单之后有该方向的全平单（已成交或结果未知）。还没有任何成交时不算。
     */
    private boolean positionClosed(Order open) {
        if (open.getOpenPositionId() == null) return false;
        Position position = positionManagementService.getById(open.getOpenPositionId());
        if (position == null || position.getStatus() != PositionStatus.OPEN) return true;
        Long closes = orderMapper.selectCount(new LambdaQueryWrapper<Order>()
                .eq(Order::getStrategyId, open.getStrategyId())
                .eq(Order::getAccountId, open.getAccountId())
                .eq(Order::getSymbol, open.getSymbol())
                .eq(Order::getSide, open.getSide() == OrderSide.BUY ? OrderSide.SELL : OrderSide.BUY)
                .eq(Order::isReduceOnly, true)
                .eq(Order::isPartialClose, false)
                .in(Order::getStatus, OrderStatus.SUBMITTED, OrderStatus.FILLED)
                .gt(Order::getId, open.getId()));
        return closes != null && closes > 0;
    }

    /** 增量价取成交额差额；缺失、不为正或明显偏离均价时用均价 */
    private static BigDecimal incrementPrice(JSONObject remote, BigDecimal delta, BigDecimal bookedQuote) {
        BigDecimal average = remote.getBigDecimal("avgPrice");
        BigDecimal quote = remote.getBigDecimal("cumQuote");
        boolean hasAverage = average != null && average.signum() > 0;
        if (quote != null && quote.compareTo(bookedQuote) > 0) {
            BigDecimal price = quote.subtract(bookedQuote).divide(delta, 10, RoundingMode.HALF_UP);
            if (!hasAverage || price.subtract(average).abs().compareTo(average.multiply(MAX_PRICE_DRIFT)) <= 0) {
                return price;
            }
        }
        return hasAverage ? average : null;
    }

    private static Order copyFill(Order order, BigDecimal quantity, BigDecimal price) {
        Order fill = new Order();
        fill.setId(order.getId());
        fill.setStrategyId(order.getStrategyId());
        fill.setAccountId(order.getAccountId());
        fill.setExchange(order.getExchange());
        fill.setSymbol(order.getSymbol());
        fill.setSide(order.getSide());
        fill.setTradeMode(order.getTradeMode());
        fill.setMarketType(order.getMarketType());
        fill.setStatus(OrderStatus.FILLED);
        fill.setFilledQuantity(quantity);
        fill.setFilledPrice(price);
        fill.setSpotRefPrice(order.getSpotRefPrice());
        fill.setFee(BigDecimal.ZERO);
        return fill;
    }

    /** 撤掉本单剩余部分再查单；撤单结果以查单为准。查不到结果返回 null */
    private JSONObject cancelAndQuery(Order order) {
        String[] credentials = accountService.getDecryptedCredentials(order.getAccountId());
        try {
            binanceFuturesClient.cancelOrderByClientId(credentials[0], credentials[1], order.getSymbol(),
                    order.getClientOrderId(), order.getMarketType());
        } catch (Exception e) {
            log.warn("[Open] Cancel of order {} failed: {}", order.getClientOrderId(), e.getMessage());
        }
        try {
            return findOpen(order, credentials);
        } catch (Exception e) {
            log.warn("[Open] Lookup of order {} after cancel failed: {}", order.getClientOrderId(), e.getMessage());
            return null;
        }
    }

    /** 撤掉并结清某一方向还挂着的限价开仓单。没有挂单时不发任何请求 */
    private void cancelResting(Long strategyId, OrderSide side) {
        for (Order order : unconfirmedOpens(strategyId)) {
            if (order.getOrderType() != OrderType.LIMIT || order.getSide() != side) continue;
            try {
                JSONObject remote = cancelAndQuery(order);
                Order fresh = orderMapper.selectById(order.getId());
                if (remote != null && fresh != null && fresh.getStatus() == OrderStatus.SUBMITTED) {
                    progressLimit(fresh, remote);
                }
            } catch (Exception e) {
                log.error("[Open] Settling resting order {} failed: {}", order.getClientOrderId(), e.getMessage(), e);
            }
        }
    }

    /** 全平之后：撤掉同方向剩余挂单，之后补入账的成交按“多出的仓位”全平 */
    private void afterFullClose(Position position, Order close) {
        if (close.getStatus() == OrderStatus.REJECTED || position.getStrategyId() == null) return;
        cancelResting(position.getStrategyId(),
                position.getSide() == PositionSide.SHORT ? OrderSide.SELL : OrderSide.BUY);
    }

    /** 持仓平掉后又成交的部分：立即全平，不成功由轮询重试 */
    private void closeExtraPosition(Order order) {
        Position position = positionOf(order);
        if (position != null) {
            alertOnce(order, "EXTRA_OPEN", "持仓平掉后挂单又成交，正在全平多出的 " + position.getQuantity().toPlainString());
            executeClose(position);
        }
        if (positionOf(order) == null) {
            orderMapper.update(null, new LambdaUpdateWrapper<Order>()
                    .eq(Order::getId, order.getId())
                    .set(Order::getCloseExtra, false));
        }
    }

    /** 供轮询任务调用 */
    public void retryExtraOpenCloses() {
        List<Order> orders = orderMapper.selectList(new LambdaQueryWrapper<Order>()
                .eq(Order::getCloseExtra, true)
                .eq(Order::getDeleted, 0));
        for (Order order : orders) {
            try {
                closeExtraPosition(order);
            } catch (Exception e) {
                log.error("[Open] Closing extra position of order {} failed: {}", order.getId(), e.getMessage(), e);
            }
        }
    }

    private void alertOnce(Order order, String stage, String message) {
        if (unconfirmedAlerted.add(order.getId())) {
            compositeTradeNotifier.notifyCloseFailureAsync(order, stage, message);
        }
    }

    private boolean hasExtraPending(Long strategyId) {
        Long extra = orderMapper.selectCount(new LambdaQueryWrapper<Order>()
                .eq(Order::getStrategyId, strategyId)
                .eq(Order::getCloseExtra, true)
                .eq(Order::getDeleted, 0));
        return extra != null && extra > 0;
    }

    /** 反向开仓前：挂单未到终态、成交未入账或多出仓位未平完时不开 */
    private boolean openBlocked(Strategy strategy, OrderSide side) {
        if (strategy.getExecutionMode() != ExecutionMode.LIVE) return false;
        List<Order> pending = unconfirmedOpens(strategy.getId());
        if (pending.isEmpty() && !hasExtraPending(strategy.getId())) return false;
        log.warn("[Futures] Strategy [{}] has an unconfirmed open order, skip {} open", strategy.getName(), side);
        pending.stream().filter(o -> o.getSide() != side).findFirst().ifPresent(o ->
                compositeTradeNotifier.notifyCloseFailureAsync(o, "OPEN_BLOCKED",
                        "反向信号到来时原开仓单还没结清，本次不开 " + side + "，订单号 " + o.getClientOrderId()));
        return true;
    }

    /**
     * 策略是否还有未确认的合约实盘开仓单；有则先核实一次。须持有策略锁。
     */
    private boolean hasUnconfirmedOpen(Long strategyId) {
        List<Order> pending = unconfirmedOpens(strategyId);
        if (pending.isEmpty()) return false;
        pending.forEach(this::reconcileOpenLocked);
        List<Order> left = unconfirmedOpens(strategyId);
        return !left.isEmpty();
    }

    private List<Order> unconfirmedOpens(Long strategyId) {
        return orderMapper.selectList(new LambdaQueryWrapper<Order>()
                .eq(Order::getStrategyId, strategyId)
                .eq(Order::getStatus, OrderStatus.SUBMITTED)
                .eq(Order::getTradeMode, ExecutionMode.LIVE)
                .eq(Order::isReduceOnly, false)
                .likeRight(Order::getClientOrderId, "vxo")
                .eq(Order::getDeleted, 0));
    }

    // ─── 现货实盘 ─────────────────────────────────────────
    // 订单号先落库再发送；结果不明只查单不重发；终态、持仓、止损同一事务；手续费在事务之后记。

    /** 现货实盘单的自定义订单号前缀，买卖都用 */
    private static final String SPOT_ORDER_PREFIX = "vxs";
    /** 成交明细取不到时，按现货最高普通费率从买入数量里扣，保证记下的数量卖得出去 */
    private static final BigDecimal SPOT_FALLBACK_FEE_RATE = new BigDecimal("0.001");

    private static boolean isLiveSpot(Order order) {
        return order.getTradeMode() == ExecutionMode.LIVE
                && (order.getMarketType() == null || order.getMarketType() == MarketType.SPOT);
    }

    private static boolean isTrackedSpot(Order order) {
        return order.getClientOrderId() != null && order.getClientOrderId().startsWith(SPOT_ORDER_PREFIX);
    }

    private static void trackSpot(Order order) {
        order.setMarketType(MarketType.SPOT);
        order.setClientOrderId(SPOT_ORDER_PREFIX + order.getId());
    }

    private void executeSpotOrder(Order order, Strategy strategy) {
        String[] credentials;
        try {
            if (!applySlippageProtection(order)) {
                orderMapper.updateById(order);
                compositeTradeNotifier.notifyOrderFilled(order);
                return;
            }
            credentials = accountService.getDecryptedCredentials(order.getAccountId());
            // 限价转换后的类型和价格在下单前落库
            orderMapper.updateById(order);
        } catch (Exception e) {
            log.error("Trade execution failed for order {}: {}", order.getId(), e.getMessage(), e);
            reject(order, e.getMessage());
            orderMapper.updateById(order);
            alertSpotSellFailed(order);
            return;
        }

        JSONObject result;
        try {
            result = binanceTradeClient.placeTrackedOrder(credentials[0], credentials[1], order.getSymbol(),
                    order.getSide().name(), order.getOrderType().name(), order.getQuantity(), order.getPrice(),
                    order.getClientOrderId());
        } catch (BinanceFuturesClient.OrderNotSentException e) {
            reject(order, e.getMessage());
            if (claimResult(order)) alertSpotSellFailed(order);
            return;
        } catch (Exception e) {
            String error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (FuturesCloseService.isDefinitiveRejection(error)) {
                reject(order, error);
                if (claimResult(order)) alertSpotSellFailed(order);
                return;
            }
            log.warn("[Spot] Order {} result unknown: {}", order.getClientOrderId(), error);
            result = null;
            try {
                result = findSpot(order, credentials);
            } catch (Exception lookup) {
                log.warn("[Spot] Lookup of order {} failed: {}", order.getClientOrderId(), lookup.getMessage());
            }
            if (result == null || !FuturesCloseService.TERMINAL.contains(result.getString("status"))) {
                order.setErrorMsg("下单结果待确认");
                claimResult(order);
                alertUnconfirmedSpot(order);
                return;
            }
        }
        finishSpot(order, result, strategy);
    }

    private JSONObject findSpot(Order order, String[] credentials) {
        return binanceTradeClient.findOrderByClientId(credentials[0], credentials[1], order.getSymbol(),
                order.getClientOrderId());
    }

    /** 按交易所返回的订单处理；order 在库里仍是 SUBMITTED */
    private void finishSpot(Order order, JSONObject remote, Strategy strategy) {
        if (remote.getString("orderId") != null) order.setExchangeOrderId(remote.getString("orderId"));
        String status = remote.getString("status");
        if (!FuturesCloseService.TERMINAL.contains(status)) {
            claimResult(order);
            return;
        }
        BigDecimal executed = remote.getBigDecimal("executedQty");
        if (executed == null || executed.signum() <= 0) {
            order.setStatus("REJECTED".equals(status) ? OrderStatus.REJECTED : OrderStatus.CANCELLED);
            order.setErrorMsg("Exchange status: " + status);
            if (claimResult(order)) {
                unconfirmedAlerted.remove(order.getId());
                alertSpotSellFailed(order);
                compositeTradeNotifier.notifyOrderFilled(order);
            }
            return;
        }
        try {
            bookSpot(order, remote, executed, strategy);
        } catch (RuntimeException e) {
            log.error("[Spot] Booking of order {} failed, will reconcile again: {}",
                    order.getClientOrderId(), e.getMessage(), e);
            order.setStatus(OrderStatus.SUBMITTED);
            alertBookingFailed(order, order.getSide() == OrderSide.BUY
                    ? "本地暂无持仓和止损" : "本地持仓没有减少");
        }
    }

    private void bookSpot(Order order, JSONObject remote, BigDecimal executed, Strategy strategy) {
        // 网络请求全部在入账事务之前
        JSONArray trades = remote.getJSONArray("fills");
        if (!SpotFills.covers(trades, executed)) trades = fetchSpotTrades(order, executed);
        BigDecimal step = spotStepSize(order.getSymbol());
        BigDecimal quote = remote.getBigDecimal("cummulativeQuoteQty");
        BigDecimal price = quote != null && quote.signum() > 0
                ? quote.divide(executed, 10, RoundingMode.HALF_UP) : order.getPrice();
        if (price == null || price.signum() <= 0) {
            price = binanceTradeClient.getTickerPrice(order.getSymbol());
        }

        BigDecimal quantity = executed;
        // 标的币手续费折算值：已体现在数量里，记在订单上但不再从盈亏里扣
        BigDecimal baseFeeValue = BigDecimal.ZERO;
        if (order.getSide() == OrderSide.BUY) {
            if (trades != null) {
                BigDecimal baseFee = SpotFills.baseCommission(trades, SpotFills.pair(order.getSymbol()).base());
                quantity = executed.subtract(baseFee);
                baseFeeValue = baseFee.multiply(price).setScale(10, RoundingMode.HALF_UP);
            } else {
                quantity = executed.multiply(BigDecimal.ONE.subtract(SPOT_FALLBACK_FEE_RATE));
            }
            quantity = floorToStep(quantity, step);
        } else if (!order.isPartialClose() && step != null
                && executed.compareTo(floorToStep(order.getQuantity(), step)) >= 0) {
            // 全平单完全成交：不足一个步长的零头卖不出去，一并平掉
            Position position = spotPosition(order);
            if (position != null && position.getQuantity().subtract(executed).compareTo(step) < 0) {
                quantity = position.getQuantity();
            }
        }

        order.setStatus(quantity.signum() > 0 ? OrderStatus.FILLED : OrderStatus.CANCELLED);
        order.setFilledQuantity(quantity);
        order.setFilledPrice(price);
        order.setFee(baseFeeValue);
        order.setBookedQuantity(executed);
        order.setErrorMsg(null);

        boolean settled = settlement.settle(order, () -> {
            Position before = spotPosition(order);
            positionManagementService.updatePosition(order);
            if (order.getSide() == OrderSide.BUY) {
                if (strategy != null) setStopLossTakeProfit(order, strategy);
                Position position = spotPosition(order);
                return position == null ? null : position.getId();
            }
            if (before == null) return null;
            if (order.getTakeProfitStage() != null) applyBreakevenIfConfigured(before, order.getTakeProfitStage());
            return before.getId();
        });
        if (!settled) return;
        unconfirmedAlerted.remove(order.getId());
        Long soldFrom = order.getSide() == OrderSide.SELL ? order.getFeePositionId() : null;
        if (soldFrom != null) {
            spotSellAlerted.remove(soldFrom);
            lastAutoSellAt.remove(soldFrom);
        }
        if (order.getStatus() == OrderStatus.FILLED) bookSpotFee(order, trades);
        compositeTradeNotifier.notifyOrderFilled(order);
    }

    private Position spotPosition(Order order) {
        return positionManagementService.findOpenPosition(order.getStrategyId(), order.getAccountId(),
                order.getExchange(), order.getSymbol());
    }

    private BigDecimal spotStepSize(String symbol) {
        try {
            BigDecimal step = binanceTradeClient.getStepSize(symbol.replace("-", "").toUpperCase());
            return step != null && step.signum() > 0 ? step : null;
        } catch (Exception e) {
            log.warn("[Spot] Cannot get stepSize for {}: {}", symbol, e.getMessage());
            return null;
        }
    }

    private static BigDecimal floorToStep(BigDecimal quantity, BigDecimal step) {
        return step == null ? quantity
                : quantity.divide(step, 0, RoundingMode.DOWN).multiply(step).stripTrailingZeros();
    }

    /** 成交明细；取不到或不完整返回 null */
    private JSONArray fetchSpotTrades(Order order, BigDecimal executed) {
        if (order.getExchangeOrderId() == null) return null;
        try {
            String[] credentials = accountService.getDecryptedCredentials(order.getAccountId());
            JSONArray trades = binanceTradeClient.getMyTrades(credentials[0], credentials[1],
                    order.getSymbol(), order.getExchangeOrderId());
            return SpotFills.covers(trades, executed) ? trades : null;
        } catch (Exception e) {
            log.warn("[Spot] Failed to fetch trades for order {}: {}", order.getClientOrderId(), e.getMessage());
            return null;
        }
    }

    /** 把非标的币手续费记进盈亏；明细或 BNB 价格取不到时保留 fee_pending，由轮询重试 */
    private void bookSpotFee(Order order, JSONArray known) {
        try {
            BigDecimal executed = order.getBookedQuantity();
            JSONArray trades = SpotFills.covers(known, executed) ? known : fetchSpotTrades(order, executed);
            if (trades == null) {
                order.setFeePending(true);
                return;
            }
            BigDecimal other = SpotFills.quoteCommission(trades, SpotFills.pair(order.getSymbol()),
                    binanceTradeClient::getTickerPrice,
                    value -> tradeFeeService.estimate(order.getStrategyId(), value, BigDecimal.ONE));
            BigDecimal recorded = order.getFee() == null ? BigDecimal.ZERO : order.getFee();
            settlement.applyFee(order, new TradeFeeService.LiveFill(recorded.add(other), null));
        } catch (Exception e) {
            order.setFeePending(true);
            log.error("[Fee] Failed to book fee for order {}: {}", order.getId(), e.getMessage(), e);
        }
    }

    private void alertUnconfirmedSpot(Order order) {
        if (order.getSide() == OrderSide.BUY) {
            alertUnconfirmedOpen(order);
            return;
        }
        alertOnce(order, "CLOSE_UNCONFIRMED", "卖出单结果暂时无法确认，系统会继续查单，期间不再发新的卖单。请在币安核对 "
                + order.getSymbol() + "，订单号 " + order.getClientOrderId());
    }

    /**
     * 核实一张结果未知的现货单。供定时任务和手动同步调用：买单拿策略锁，卖单拿持仓锁。
     */
    public void reconcileSpotOrder(Order order) {
        ReentrantLock lock;
        if (order.getSide() == OrderSide.BUY) {
            lock = getLockForStrategy(order.getStrategyId());
            lock.lock();
        } else {
            Position position = spotPosition(order);
            lock = position == null ? null : positionCloseLock(position.getId());
            // 正在下单或平仓中，下一轮再查
            if (lock != null && !lock.tryLock()) return;
        }
        try {
            Order fresh = orderMapper.selectById(order.getId());
            if (fresh != null && fresh.getStatus() == OrderStatus.SUBMITTED) {
                reconcileSpotLocked(fresh);
            }
        } finally {
            if (lock != null) lock.unlock();
        }
    }

    private void reconcileSpotLocked(Order order) {
        JSONObject remote;
        try {
            String[] credentials = accountService.getDecryptedCredentials(order.getAccountId());
            remote = findSpot(order, credentials);
            if (remote == null) {
                // 刚发出的订单查不到不能说明不存在
                LocalDateTime since = order.getUpdateTime() != null ? order.getUpdateTime() : order.getCreateTime();
                if (since != null && Duration.between(since, LocalDateTime.now(ZoneOffset.UTC)).toMillis()
                        < OPEN_NOT_FOUND_AFTER_MS) {
                    return;
                }
                futuresCloseService.sleep(1000);
                remote = findSpot(order, credentials);
                if (remote == null) {
                    reject(order, "交易所不存在该订单，未成交");
                    if (claimResult(order)) {
                        unconfirmedAlerted.remove(order.getId());
                        alertSpotSellFailed(order);
                    }
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (Exception e) {
            log.warn("[Spot] Lookup of order {} failed: {}", order.getClientOrderId(), e.getMessage());
            alertUnconfirmedSpot(order);
            return;
        }
        Strategy strategy = order.getSide() == OrderSide.BUY && order.getStrategyId() != null
                ? strategyRefMapper.selectById(order.getStrategyId()) : null;
        finishSpot(order, remote, strategy);
    }

    private LambdaQueryWrapper<Order> unconfirmedSpot(Long strategyId, OrderSide side) {
        return new LambdaQueryWrapper<Order>()
                .eq(Order::getStrategyId, strategyId)
                .eq(Order::getSide, side)
                .eq(Order::getStatus, OrderStatus.SUBMITTED)
                .eq(Order::getTradeMode, ExecutionMode.LIVE)
                .likeRight(Order::getClientOrderId, SPOT_ORDER_PREFIX)
                .eq(Order::getDeleted, 0);
    }

    /** 策略是否还有未确认的现货买单；有则先核实一次。须持有策略锁 */
    private boolean hasUnconfirmedSpotBuy(Long strategyId) {
        List<Order> pending = orderMapper.selectList(unconfirmedSpot(strategyId, OrderSide.BUY));
        if (pending.isEmpty()) return false;
        pending.forEach(this::reconcileSpotLocked);
        return !orderMapper.selectList(unconfirmedSpot(strategyId, OrderSide.BUY)).isEmpty();
    }

    /**
     * 现货下卖单前的检查（须持有 per-position 锁）：先核实结果未知的旧卖单，再刷新持仓数量。
     *
     * @return false 表示不应下单：持仓已平，或仍有卖单结果未知
     */
    private boolean prepareLiveSpotClose(Position position) {
        LambdaQueryWrapper<Order> query = unconfirmedSpot(position.getStrategyId(), OrderSide.SELL)
                .eq(Order::getAccountId, position.getAccountId())
                .eq(Order::getSymbol, position.getSymbol());
        List<Order> pending = orderMapper.selectList(query);
        if (!pending.isEmpty()) {
            pending.forEach(this::reconcileSpotLocked);
            if (!orderMapper.selectList(query).isEmpty()) {
                log.warn("[Spot] Position {} has an unresolved sell order, not placing another", position.getId());
                return false;
            }
        }
        Position fresh = positionManagementService.getById(position.getId());
        if (fresh == null || fresh.getStatus() != PositionStatus.OPEN) {
            log.info("[Spot] Position {} already closed", position.getId());
            spotSellAlerted.remove(position.getId());
            lastAutoSellAt.remove(position.getId());
            return false;
        }
        position.setQuantity(fresh.getQuantity());
        return true;
    }

    /**
     * 自动卖单没有成交时，同一现货持仓至少隔 10 秒再试，避免交易所一直拒绝时每次扫描都下一单。
     * 成交后清除计时，分批止盈之后的止损不受影响。须持有 per-position 锁。
     *
     * @return true 表示现在可以下单（并记下时间）
     */
    private boolean claimAutoSell(Long positionId) {
        long now = clock.getAsLong();
        Long last = lastAutoSellAt.get(positionId);
        if (last != null && now - last < MIN_AUTO_SELL_GAP_MS) return false;
        lastAutoSellAt.put(positionId, now);
        return true;
    }

    /** 卖单确定没有成交：持仓仍开着，每个持仓提醒一次。提醒出错不影响调用方 */
    private void alertSpotSellFailed(Order order) {
        if (order.getSide() != OrderSide.SELL) return;
        Long positionId = null;
        try {
            Position position = spotPosition(order);
            if (position == null || !spotSellAlerted.add(position.getId())) return;
            positionId = position.getId();
            Strategy strategy = strategyRefMapper.selectById(order.getStrategyId());
            if (strategy != null) order.setCreateBy(strategy.getCreateBy());
            compositeTradeNotifier.notifyCloseFailureAsync(order, "SPOT_SELL_FAILED",
                    "卖出单没有成交，持仓仍未平仓，止损/平仓还没有完成。原因: " + order.getErrorMsg()
                            + "。请到币安核对 " + order.getSymbol() + " 的余额和挂单");
        } catch (Exception e) {
            log.warn("[Spot] 卖出失败提醒发送失败: {}", e.getMessage());
            if (positionId != null) spotSellAlerted.remove(positionId);
        }
    }

    private static void throwIfNotSold(Order order) {
        if (order.getStatus() == OrderStatus.REJECTED || order.getStatus() == OrderStatus.CANCELLED) {
            throw new BizException(GlobalError.TRADE_API_ERROR, "卖出未成交: " + order.getErrorMsg());
        }
    }

    private void confirmSpotSell(Order order, Strategy strategy) {
        Position position = spotPosition(order);
        if (position == null) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(), "没有对应的持仓，请拒绝该订单");
        }
        ReentrantLock lock = positionCloseLock(position.getId());
        lock.lock();
        try {
            if (!prepareLiveSpotClose(position)) {
                throw new BizException(GlobalError.PARAM_ERROR.getCode(), "持仓已平或还有结果未确认的卖单，暂不能下单");
            }
            // 挂起期间持仓可能已部分卖出
            order.setQuantity(order.getQuantity().min(position.getQuantity()));
            submitConfirmed(order, strategy);
            throwIfNotSold(order);
        } finally {
            lock.unlock();
        }
    }

    // ─── 合约实盘平仓结算 ─────────────────────────────────

    /** 平仓结果落库：订单终态与持仓、止盈阶段、保本上移同一事务 */
    private void finishLiveClose(Order order) {
        if (order.getStatus() == OrderStatus.SUBMITTED) {
            closeRecheckAfter.put(order.getId(), System.nanoTime() + CLOSE_RECHECK_DELAY_NANOS);
            claimResult(order);
            compositeTradeNotifier.notifyOrderFilled(order);
            return;
        }
        if (!Boolean.TRUE.equals(settleLiveFuturesClose(order))) return;
        bookPendingFee(order);
        compositeTradeNotifier.notifyOrderFilled(order);
    }

    /**
     * 合约实盘平仓：用成交明细写入真实手续费和均价。
     * 对账确认的平仓单原本以标记价作为成交价，这里会被真实均价替换。
     */
    public void applyLiveFill(Order order) {
        settlement.applyLiveFill(order);
    }

    /**
     * 合约实盘开仓：持仓和止损就绪后，查询开仓手续费并计入已实现盈亏（与模拟盘一致）。
     * 不抛异常：此时仓位已建立，手续费记账失败不能让订单被标记为失败。
     */
    public void recordLiveOpenFee(Order order) {
        settlement.recordLiveOpenFee(order);
    }

    /**
     * 开仓前设置合约账户参数（杠杆 + 保证金模式）。
     * 每次开仓都设置：用户可能在币安 App 里改过，不能凭本地记录跳过。任何一步失败都不下单。
     */
    private void setupFuturesAccount(Order order, Strategy strategy) {
        String[] credentials = accountService.getDecryptedCredentials(order.getAccountId());
        MarketType marketType = order.getMarketType();
        int leverage = strategy.getLeverage() != null ? strategy.getLeverage() : 1;
        MarginType marginType = strategy.getMarginType() != null
                ? strategy.getMarginType() : MarginType.ISOLATED;
        try {
            binanceFuturesClient.setLeverage(
                    credentials[0], credentials[1], order.getSymbol(), leverage, marketType);
            binanceFuturesClient.setMarginType(
                    credentials[0], credentials[1], order.getSymbol(), marginType, marketType);
        } catch (Exception e) {
            log.error("[Futures] Account setup failed for {}: {}", order.getSymbol(), e.getMessage(), e);
            throw new BizException(GlobalError.TRADE_API_ERROR);
        }
    }

    /**
     * 合约实盘执行（现货实盘走 {@link #executeSpotOrder}）。
     * <p>
     * 合约 reduceOnly 平仓单走 {@link FuturesCloseService#execute}：具备"先异步告警 →
     * 查询 Binance 实际仓位 → 按剩余量重试" 的能力，避免网络抖动 / 部分成交 / 静默失败
     * 导致仓位没关掉而没人知道。
     * </p>
     */
    private void executeLive(Order order) {
        String[] credentials = accountService.getDecryptedCredentials(order.getAccountId());
        String apiKey    = credentials[0];
        String apiSecret = credentials[1];

        MarketType marketType = order.getMarketType();
        if (order.isReduceOnly()) {
            futuresCloseService.execute(order, apiKey, apiSecret);
        } else {
            executeLiveFutures(order, apiKey, apiSecret, marketType);
        }
    }

    /**
     * 合约实盘执行（USDM / COINM）
     */
    private void executeLiveFutures(Order order, String apiKey, String apiSecret, MarketType marketType) {
        log.info("[Futures] Placing order: symbol={}, side={}, type={}, qty={}, price={}, reduceOnly={}, market={}",
                order.getSymbol(), order.getSide(), order.getOrderType(),
                order.getQuantity(), order.getPrice(), order.isReduceOnly(), marketType);
        JSONObject result = binanceFuturesClient.placeOrder(
                apiKey, apiSecret,
                order.getSymbol(),
                order.getSide().name(),
                order.getOrderType().name(),
                order.getQuantity(),
                order.getPrice(),
                order.isReduceOnly(),
                marketType,
                order.getClientOrderId()
        );

        order.setExchangeOrderId(result.getString("orderId"));
        String status = result.getString("status");

        if (futuresCloseService.applyIfTerminal(order, result)) {
            // 终态：有成交就按真实成交量入账（含部分成交后过期）
            log.info("[Futures Live] {} {} {}: qty={}, avgPrice={}", order.getSide(), order.getSymbol(),
                    order.getStatus(), order.getFilledQuantity(), order.getFilledPrice());
        } else {
            order.setStatus(OrderStatus.SUBMITTED);
        }
    }

    // ─── 订单构建辅助方法 ────────────────────────────────────

    /**
     * 合约实盘下平仓单前的检查（须持有 per-position 锁）：先核实结果未知的旧平仓单，再刷新持仓数量。
     *
     * @return false 表示不应下单：持仓已平，或仍有平仓单结果未知（再下单可能多平）
     */
    private boolean prepareLiveFuturesClose(Position position) {
        List<Order> pending = orderMapper.selectList(new LambdaQueryWrapper<Order>()
                .eq(Order::getStrategyId, position.getStrategyId())
                .eq(Order::getAccountId, position.getAccountId())
                .eq(Order::getSymbol, position.getSymbol())
                .eq(Order::getSide, position.getSide() == PositionSide.LONG ? OrderSide.SELL : OrderSide.BUY)
                .eq(Order::getTradeMode, ExecutionMode.LIVE)
                .eq(Order::isReduceOnly, true)
                .eq(Order::getStatus, OrderStatus.SUBMITTED)
                .isNotNull(Order::getClientOrderId)
                .eq(Order::getDeleted, 0));
        for (Order order : pending) {
            // TARGET 减仓单连同档数一起入账（不拿策略锁，只靠订单抢占保证一次）
            boolean resolved = isTargetOrder(order)
                    ? liveTargetRebalanceService != null
                            && liveTargetRebalanceService.reconcile(order, this::positionCloseLock)
                    : reconcileCloseOrder(order);
            if (!resolved) {
                log.warn("[Close] Position {} has unresolved close order {}, not placing another",
                        position.getId(), order.getClientOrderId());
                return false;
            }
        }
        // 先撤止盈挂单并结清已成交部分，再读数量下市价单
        if (tpMaker != null) tpMaker.release(position);
        Position fresh = positionManagementService.getById(position.getId());
        if (fresh == null || fresh.getStatus() != PositionStatus.OPEN) {
            log.info("[Close] Position {} already closed", position.getId());
            return false;
        }
        position.setQuantity(fresh.getQuantity());
        return true;
    }

    private static boolean isTargetOrder(Order order) {
        return order != null && order.getClientOrderId() != null
                && order.getClientOrderId().startsWith(LiveTargetRebalanceTransaction.ORDER_ID_PREFIX);
    }

    /**
     * 核实一张结果未知的合约平仓单，有结果则结算。供下单前检查和 FuturesOrderFillTask 调用。
     *
     * @return true 表示该订单已有最终结果
     */
    public boolean reconcileCloseOrder(Order order) {
        Long recheckAfter = closeRecheckAfter.get(order.getId());
        if (recheckAfter != null && System.nanoTime() - recheckAfter < 0) return false;

        Position position = positionManagementService.findOpenPosition(order.getStrategyId(),
                order.getAccountId(), order.getExchange(), order.getSymbol(),
                order.getSide() == OrderSide.SELL ? PositionSide.LONG : PositionSide.SHORT);
        if (position == null) return reconcileCloseOrderLocked(order, null);
        // 与下单共用 per-position 锁：既不会查到正在提交的订单，也不会在入账中途被另一笔平仓插入
        ReentrantLock lock = positionCloseLocks.computeIfAbsent(position.getId(), id -> new ReentrantLock(true));
        if (!lock.tryLock()) return false;
        try {
            return reconcileCloseOrderLocked(order, position);
        } finally {
            lock.unlock();
        }
    }

    private boolean reconcileCloseOrderLocked(Order order, Position position) {
        try {
            String[] credentials = accountService.getDecryptedCredentials(order.getAccountId());
            if (!futuresCloseService.reconcile(order, credentials[0], credentials[1])) return false;
        } catch (Exception e) {
            log.warn("[Close] Reconcile of order {} failed: {}", order.getClientOrderId(), e.getMessage());
            return false;
        }
        closeRecheckAfter.remove(order.getId());
        log.info("[Close] Order {} reconciled as {} filledQty={}",
                order.getClientOrderId(), order.getStatus(), order.getFilledQuantity());
        boolean filled = order.getStatus() == OrderStatus.FILLED;
        Boolean settled = settleLiveFuturesClose(order);
        if (settled == null) return false; // 入账失败已回滚，订单仍是 SUBMITTED
        if (settled && filled) {
            bookPendingFee(order);
            compositeTradeNotifier.notifyOrderFilled(order);
        }
        return true;
    }

    /**
     * 写入下单结果，仅当数据库中仍为 SUBMITTED 时成功。
     * 只有返回 true 的线程可以更新持仓，防止定时轮询与手动同步重复入账。
     */
    public boolean claimResult(Order order) {
        return settlement.claimResult(order);
    }

    /**
     * 平仓结果入账（终态订单）。失败时整个事务回滚，订单仍是 SUBMITTED，由对账任务重新入账。
     *
     * @return TRUE 本线程已入账；FALSE 已被其他线程结算；null 入账失败
     */
    private Boolean settleLiveFuturesClose(Order order) {
        try {
            return settlement.settle(order, () -> {
                Position position = positionOf(order);
                if (position == null) {
                    positionManagementService.updatePosition(order);
                    return null;
                }
                positionManagementService.updatePosition(order);
                if (order.getTakeProfitStage() != null) {
                    applyBreakevenIfConfigured(position, order.getTakeProfitStage());
                }
                return position.getId();
            });
        } catch (Exception e) {
            log.error("[Close] Booking of order {} failed, will reconcile again: {}",
                    order.getClientOrderId(), e.getMessage(), e);
            order.setStatus(OrderStatus.SUBMITTED);
            return null;
        }
    }

    /**
     * 提交平仓订单（合约专用，始终 AUTO 执行以避免延迟造成风险）
     */
    private void submitCloseOrder(Position position, ExecutionMode executionMode, MarketType marketType) {
        // 与止损平仓共用 per-position 锁：K 线收盘的同一次推送可能同时触发信号反手和实时止损。
        // 这里等待而非跳过，确保旧仓处理完再继续反向开仓；止损路径不持有 strategyLocks，无死锁。
        ReentrantLock lock = positionCloseLocks.computeIfAbsent(position.getId(), id -> new ReentrantLock(true));
        lock.lock();
        try {
            if (!positionManagementService.isStillOpen(position.getId())) {
                log.info("[Futures] Position {} already closed, skipping signal close", position.getId());
                return;
            }
            submitCloseOrderLocked(position, executionMode, marketType);
        } finally {
            lock.unlock();
        }
    }

    private void submitCloseOrderLocked(Position position, ExecutionMode executionMode, MarketType marketType) {
        if (executionMode == ExecutionMode.LIVE && !prepareLiveFuturesClose(position)) return;

        OrderSide closeSide = position.getSide() == PositionSide.LONG ? OrderSide.SELL : OrderSide.BUY;

        Order order = new Order();
        order.setStrategyId(position.getStrategyId());
        order.setAccountId(position.getAccountId());
        order.setExchange(position.getExchange());
        order.setSymbol(position.getSymbol());
        order.setSide(closeSide);
        order.setOrderType(OrderType.MARKET);
        order.setQuantity(position.getQuantity());
        order.setTradeMode(executionMode);
        order.setMarketType(marketType);
        order.setReduceOnly(true);
        order.setStatus(OrderStatus.SUBMITTED);
        insertOrder(order);

        log.info("[Futures] Close order: {} {} qty={} closeSide={}",
                position.getExchange(), position.getSymbol(), position.getQuantity(), closeSide);
        doExecute(order, null);
        if (executionMode == ExecutionMode.LIVE) afterFullClose(position, order);
    }

    /**
     * 提交开仓订单（现货 / 合约共用，支持 MANUAL 模式）
     */
    private void submitOpenOrder(Strategy strategy, Signal signal, OrderSide side,
                                  BigDecimal quantity, boolean reduceOnly, MarketType marketType,
                                  ExecutionMode executionMode) {
        Order order = new Order();
        order.setStrategyId(strategy.getId());
        order.setAccountId(strategy.getAccountId());
        order.setSignalId(signal != null ? signal.getId() : null);
        order.setExchange(strategy.getExchange());
        order.setSymbol(strategy.getSymbol());
        order.setSide(side);
        order.setOrderType(OrderType.MARKET);
        order.setQuantity(quantity);
        order.setPrice(signal != null ? signal.getPrice() : null);
        order.setTradeMode(executionMode);
        order.setMarketType(marketType);
        order.setReduceOnly(reduceOnly);

        TradeMode tradeMode = strategy.getTradeMode() != null ? strategy.getTradeMode() : TradeMode.AUTO;
        if (tradeMode == TradeMode.MANUAL) {
            order.setStatus(OrderStatus.PENDING);
            orderMapper.insert(order);
            compositeTradeNotifier.notifyOrderCreated(order, strategy);
            log.info("Pending order created for strategy [{}]: {} {} qty={}",
                    strategy.getName(), side, strategy.getSymbol(), quantity);
        } else {
            order.setStatus(OrderStatus.SUBMITTED);
            insertOrder(order);
            compositeTradeNotifier.notifyOrderCreated(order, strategy);
            doExecute(order, strategy);
        }
    }

    // ─── 数量计算 ─────────────────────────────────────────────

    private BigDecimal calculateBuyQuantity(Strategy strategy, Signal signal) {
        if (strategy.getPositionSizing() != PositionSizing.PERCENT) {
            return strategy.getTradeQuantity();
        }

        BigDecimal currentPrice = null;
        if (strategy.getExecutionMode() == ExecutionMode.LIVE
                && signal != null && signal.getPrice() != null
                && signal.getPrice().compareTo(BigDecimal.ZERO) > 0) {
            currentPrice = signal.getPrice();
        }
        if (currentPrice == null) {
            currentPrice = paperTradingService.getCurrentPrice(strategy.getExchange(), strategy.getSymbol());
        }
        if (currentPrice == null || currentPrice.compareTo(BigDecimal.ZERO) <= 0) {
            log.warn("[PositionSizing] No price data for {} {}, falling back to tradeQuantity",
                    strategy.getExchange(), strategy.getSymbol());
            return strategy.getTradeQuantity();
        }

        BigDecimal positionRatio = strategy.getPositionRatio() != null
                ? strategy.getPositionRatio() : BigDecimal.ONE;

        BigDecimal availableCapital;
        BigDecimal availableBalanceCap = null;
        if (strategy.getExecutionMode() == ExecutionMode.LIVE) {
            if (CapitalBase.isEquity(strategy.getCapitalBase())) {
                // 按总权益：保证金 = min(marginBalance × position_ratio, 可用余额)，查不到就不下单
                String quoteAsset = extractQuoteAsset(strategy.getSymbol());
                BigDecimal marginBalance = accountService.getMarginBalance(strategy.getAccountId(), quoteAsset);
                BigDecimal availableBalance = accountService.getAvailableBalance(strategy.getAccountId(), quoteAsset);
                if (marginBalance == null || marginBalance.signum() <= 0 || availableBalance == null) {
                    log.warn("[PositionSizing] EQUITY 查不到保证金余额或可用余额，跳过下单 strategy=[{}]",
                            strategy.getName());
                    return null;
                }
                availableCapital = marginBalance;
                availableBalanceCap = availableBalance;
            } else {
                availableCapital = getAvailableCapitalLive(strategy);
            }
        } else {
            availableCapital = getAvailableCapitalPaper(strategy);
        }

        if (availableCapital == null || availableCapital.compareTo(BigDecimal.ZERO) <= 0) {
            if (strategy.getExecutionMode() == ExecutionMode.LIVE) {
                log.warn("[PositionSizing] Failed to query live balance for strategy [{}], skipping order",
                        strategy.getName());
                return null;
            }
            log.warn("[PositionSizing] No available capital for strategy [{}], falling back to tradeQuantity",
                    strategy.getName());
            return strategy.getTradeQuantity();
        }

        BigDecimal tradeAmount = availableCapital.multiply(positionRatio);
        if (availableBalanceCap != null && tradeAmount.compareTo(availableBalanceCap) > 0) {
            tradeAmount = availableBalanceCap;
        }

        // ── 个人设置：单笔开仓最大使用资金（U/USDT）截断 ──────────
        // 按策略创建者读取 sys_user_setting.max_trade_capital：
        //   > 0 且 tradeAmount 超过此值 → 截断为此值
        //   null / <= 0 / 服务未注入 → 不生效，保持原 tradeAmount
        BigDecimal cappedAmount = applyUserMaxTradeCapital(strategy, tradeAmount);
        if (cappedAmount != null && cappedAmount.compareTo(tradeAmount) < 0) {
            log.info("[PositionSizing] tradeAmount {} exceeds user maxTradeCapital, capped to {}",
                    tradeAmount, cappedAmount);
            tradeAmount = cappedAmount;
        }

        BigDecimal feeRate = strategy.getFeeRate() != null ? strategy.getFeeRate() : BigDecimal.ZERO;
        BigDecimal netAmount = tradeAmount.multiply(BigDecimal.ONE.subtract(feeRate));

        if (strategy.getExecutionMode() == ExecutionMode.LIVE) {
            netAmount = netAmount.multiply(new BigDecimal("0.98"));
        }

        // 合约杠杆：名义价值 = 保证金 × 杠杆，实际持仓数量按名义价值计算
        int lev = (strategy.getLeverage() != null && strategy.getLeverage() > 1) ? strategy.getLeverage() : 1;
        if (lev > 1) {
            netAmount = netAmount.multiply(BigDecimal.valueOf(lev));
        }

        BigDecimal quantity = netAmount.divide(currentPrice, 8, RoundingMode.DOWN);

        log.info("[PositionSizing] PERCENT mode: capital={}, ratio={}, tradeAmount={}, leverage={}, price={}, qty={}",
                availableCapital, positionRatio, tradeAmount, lev, currentPrice, quantity);
        return quantity;
    }

    /**
     * 按策略创建者读取「单笔开仓最大使用资金」并对 tradeAmount 做截断（仅 PERCENT 仓位模式调用）。
     * <p>
     * - 服务未注入（user-service 未启动）→ 返回原 tradeAmount，不做改动<br>
     * - 用户未配置 / 配置 &lt;= 0 → 返回原 tradeAmount<br>
     * - 用户配置 &gt; 0 且 tradeAmount &gt; max → 返回 max<br>
     * - 其他 → 返回原 tradeAmount
     * </p>
     */
    private BigDecimal applyUserMaxTradeCapital(Strategy strategy, BigDecimal tradeAmount) {
        if (userSettingService == null) return tradeAmount;
        Long ownerId = strategy.getCreateBy();
        if (ownerId == null) return tradeAmount;
        try {
            BigDecimal max = userSettingService.getMaxTradeCapital(ownerId);
            if (max == null || max.compareTo(BigDecimal.ZERO) <= 0) return tradeAmount;
            return tradeAmount.compareTo(max) > 0 ? max : tradeAmount;
        } catch (Exception e) {
            // 个人设置读取失败不阻塞下单，记录日志后保持原值
            log.warn("[PositionSizing] Failed to read user maxTradeCapital for userId={}: {}",
                    ownerId, e.getMessage());
            return tradeAmount;
        }
    }

    private BigDecimal getAvailableCapitalLive(Strategy strategy) {
        if (strategy.getAccountId() == null) return null;
        String quoteAsset = extractQuoteAsset(strategy.getSymbol());
        return accountService.getAvailableBalance(strategy.getAccountId(), quoteAsset);
    }

    private BigDecimal getAvailableCapitalPaper(Strategy strategy) {
        BigDecimal initialCapital = strategy.getInitialCapital() != null
                ? strategy.getInitialCapital() : new BigDecimal("10000");
        BigDecimal totalRealizedPnl = positionManagementService.getTotalRealizedPnl(
                strategy.getId(), strategy.getAccountId());
        // getOccupiedCapital 返回名义价值（entryPrice × quantity），合约模式需除以杠杆还原为保证金占用
        BigDecimal occupiedCapital = positionManagementService.getOccupiedCapital(
                strategy.getId(), strategy.getAccountId());
        int lev = (strategy.getLeverage() != null && strategy.getLeverage() > 1) ? strategy.getLeverage() : 1;
        if (lev > 1) {
            occupiedCapital = occupiedCapital.divide(BigDecimal.valueOf(lev), 8, RoundingMode.HALF_UP);
        }
        BigDecimal available = initialCapital.add(totalRealizedPnl).subtract(occupiedCapital);
        log.debug("[PositionSizing] Paper capital: initial={}, pnl={}, occupied(margin)={}, leverage={}, available={}",
                initialCapital, totalRealizedPnl, occupiedCapital, lev, available);
        return available;
    }

    // ─── 滑点保护 ─────────────────────────────────────────────

    private boolean applySlippageProtection(Order order) {
        TradingProperties.Slippage config = tradingProperties.getSlippage();
        if (config == null || !config.isEnabled()) {
            return true;
        }

        // 平仓订单不做滑点转限价：reduceOnly 合约平仓，或无信号价格的平仓单
        // 始终保持 MARKET 单，确保立即成交，避免限价单未成交导致仓位无法平掉
        if (order.isReduceOnly()
                || (isLiveSpot(order) && order.getSide() == OrderSide.SELL)
                || order.getPrice() == null
                || order.getPrice().compareTo(BigDecimal.ZERO) <= 0) {
            log.debug("[Slippage] Close order detected, skipping LIMIT conversion for {} {}",
                    order.getSide(), order.getSymbol());
            return true;
        }

        BigDecimal currentPrice = paperTradingService.getCurrentPrice(
                order.getExchange(), order.getSymbol());
        if (currentPrice == null) {
            log.warn("[Slippage] No price data for {} {}, falling back to MARKET order",
                    order.getExchange(), order.getSymbol());
            return true;
        }

        // 同一次判断用同一份快照
        com.vertex.api.config.TradingOverrides settings = tradingConfig.current();
        BigDecimal maxSlippagePct = settings.maxSlippagePct(config.getMaxSlippagePct());
        BigDecimal signalPrice = order.getPrice();
        if (signalPrice != null && signalPrice.compareTo(BigDecimal.ZERO) > 0) {
            BigDecimal deviation = currentPrice.subtract(signalPrice).abs()
                    .divide(signalPrice, 6, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100));

            if (deviation.compareTo(maxSlippagePct) > 0) {
                log.warn("[Slippage] Price deviation {}% exceeds max {}%, rejecting order",
                        deviation, maxSlippagePct);
                order.setStatus(OrderStatus.REJECTED);
                order.setErrorMsg(String.format("价格偏差 %s%% 超过阈值 %s%% (信号价: %s, 当前价: %s)",
                        deviation.setScale(2, RoundingMode.HALF_UP),
                        maxSlippagePct, signalPrice, currentPrice));
                return false;
            }
        }

        BigDecimal limitPricePct = settings.limitPricePct(config.getLimitPricePct())
                .divide(BigDecimal.valueOf(100), 6, RoundingMode.HALF_UP);
        BigDecimal limitPrice;
        if (order.getSide() == OrderSide.BUY) {
            limitPrice = currentPrice.multiply(BigDecimal.ONE.add(limitPricePct));
        } else {
            limitPrice = currentPrice.multiply(BigDecimal.ONE.subtract(limitPricePct));
        }

        order.setOrderType(OrderType.LIMIT);
        order.setPrice(limitPrice.setScale(getPriceScale(currentPrice), RoundingMode.HALF_UP));

        log.info("[Slippage] Converted to LIMIT order: {} {} price={} (current={}, signal={})",
                order.getSide(), order.getSymbol(), order.getPrice(), currentPrice, signalPrice);
        return true;
    }

    private int getPriceScale(BigDecimal price) {
        if (price.compareTo(BigDecimal.valueOf(10)) < 0) return 4;
        return 2;
    }

    // ─── 止盈止损 ─────────────────────────────────────────────

    /**
     * 设置持仓的止损 / 止盈价格。
     * <p>
     * 止损优先级：移动ATR止损（四参数） > 固定ATR止损 > 固定百分比止损<br>
     * 止盈优先级：<b>分阶段止盈（size1>0 即启用）</b> &gt; ATR倍数止盈 > 固定百分比止盈
     * （分阶段启用时 ATR / 固定百分比止盈被忽略，互斥语义）。<br>
     * 同时支持 LONG 和 SHORT 持仓方向。
     * </p>
     */
    public void setStopLossTakeProfit(Order order, Strategy strategy) {
        boolean hasTrailingStop = strategy.getInitialStopMultiplier() != null
                && strategy.getInitialStopMultiplier().compareTo(BigDecimal.ZERO) > 0;
        boolean hasAtrStop   = strategy.getAtrStopMultiplier() != null
                && strategy.getAtrStopMultiplier().compareTo(BigDecimal.ZERO) > 0;
        boolean hasPctStop   = strategy.getStopLossPct() != null;
        boolean hasStagedTp  = strategy.getTakeProfitSize1() != null
                && strategy.getTakeProfitSize1().compareTo(BigDecimal.ZERO) > 0
                && strategy.getTakeProfitPct1() != null
                && strategy.getTakeProfitPct1().compareTo(BigDecimal.ZERO) > 0;
        boolean hasAtrTp     = !hasStagedTp
                && strategy.getAtrTakeProfitMultiplier() != null
                && strategy.getAtrTakeProfitMultiplier().compareTo(BigDecimal.ZERO) > 0;
        boolean hasPctTp     = !hasStagedTp && strategy.getTakeProfitPct() != null;

        if (!hasTrailingStop && !hasAtrStop && !hasPctStop
                && !hasAtrTp && !hasPctTp && !hasStagedTp) {
            return;
        }

        // 合约开仓后，精准按方向查询持仓，避免同一 symbol 下 LONG/SHORT 并存时取到错误方向
        MarketType mt = order.getMarketType();
        boolean isFuturesOrder = mt != null && mt.isFutures();
        Position position;
        if (isFuturesOrder) {
            PositionSide targetSide = order.getSide() == OrderSide.BUY ? PositionSide.LONG : PositionSide.SHORT;
            position = positionManagementService.findOpenPosition(
                    order.getStrategyId(), order.getAccountId(),
                    order.getExchange(), order.getSymbol(), targetSide);
        } else {
            position = positionManagementService.findOpenPosition(
                    order.getStrategyId(), order.getAccountId(), order.getExchange(), order.getSymbol());
        }
        if (position == null) return;

        BigDecimal basePrice = position.triggerBasePrice();
        boolean isShort = position.getSide() == PositionSide.SHORT;
        boolean atrStopUnavailable = false;
        boolean atrTpUnavailable = false;

        // ── 移动ATR止损：四参数联动，优先级最高 ──────────────
        KLineInterval effectiveAtrInterval = strategy.getAtrInterval() != null
                ? strategy.getAtrInterval() : strategy.getInterval();
        if (hasTrailingStop) {
            BigDecimal atrValue = computeAtr(
                    strategy.getExchange(), strategy.getSymbol(), effectiveAtrInterval, 14);
            if (atrValue != null && atrValue.compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal atrOffset = atrValue.multiply(strategy.getInitialStopMultiplier());
                BigDecimal stopLoss = isShort
                        ? basePrice.add(atrOffset)
                        : basePrice.subtract(atrOffset);
                position.setStopLoss(stopLoss.setScale(8, RoundingMode.HALF_UP));
                position.setStopLossStage(StopLossStage.INITIAL);
                // 初始化极值追踪字段
                position.setHighestPrice(basePrice);
                position.setLowestPrice(basePrice);
                log.info("[Trailing SL] strategy={} side={} basePrice={} atr={} initialStop={} stopLoss={}",
                        strategy.getName(), position.getSide(), basePrice,
                        atrValue, strategy.getInitialStopMultiplier(), position.getStopLoss());
            } else {
                log.warn("[Trailing SL] Cannot compute ATR for {} {}", strategy.getExchange(), strategy.getSymbol());
                atrStopUnavailable = true;
            }
            // 移动止损模式下止盈仍走正常逻辑
        } else if (hasAtrStop || hasAtrTp) {
            // ── 固定ATR止损/止盈 ──────────────────────────────
            BigDecimal atrValue = computeAtr(
                    strategy.getExchange(), strategy.getSymbol(), effectiveAtrInterval, 14);
            boolean atrUnavailable = atrValue == null || atrValue.compareTo(BigDecimal.ZERO) <= 0;
            atrStopUnavailable = hasAtrStop && atrUnavailable;
            atrTpUnavailable = hasAtrTp && atrUnavailable;

            if (hasAtrStop && atrValue != null && atrValue.compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal atrOffset = atrValue.multiply(strategy.getAtrStopMultiplier());
                BigDecimal stopLoss = isShort
                        ? basePrice.add(atrOffset)
                        : basePrice.subtract(atrOffset);
                position.setStopLoss(stopLoss.setScale(8, RoundingMode.HALF_UP));
                log.info("[ATR Stop] strategy={} side={} basePrice={} atr={} multiplier={} stopLoss={}",
                        strategy.getName(), position.getSide(), basePrice,
                        atrValue, strategy.getAtrStopMultiplier(), position.getStopLoss());
            }

            if (hasAtrTp && atrValue != null && atrValue.compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal atrOffset = atrValue.multiply(strategy.getAtrTakeProfitMultiplier());
                BigDecimal takeProfit = isShort
                        ? basePrice.subtract(atrOffset)
                        : basePrice.add(atrOffset);
                position.setTakeProfit(takeProfit.setScale(8, RoundingMode.HALF_UP));
                log.info("[ATR TP] strategy={} side={} basePrice={} atr={} multiplier={} takeProfit={}",
                        strategy.getName(), position.getSide(), basePrice,
                        atrValue, strategy.getAtrTakeProfitMultiplier(), position.getTakeProfit());
            }
        }

        // ── 固定百分比止损：没配 ATR 止损，或 ATR 算不出来时回退 ──
        // 回退只补空缺：已有止损价（限价单后续成交、页面重置）保持不变
        boolean fallbackStop = atrStopUnavailable && position.getStopLoss() == null
                && isPositive(strategy.getStopLossPct());
        if ((!hasTrailingStop && !hasAtrStop && hasPctStop) || fallbackStop) {
            BigDecimal pct = strategy.getStopLossPct()
                    .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
            BigDecimal stopLoss = isShort
                    ? basePrice.multiply(BigDecimal.ONE.add(pct))
                    : basePrice.multiply(BigDecimal.ONE.subtract(pct));
            position.setStopLoss(stopLoss.setScale(8, RoundingMode.HALF_UP));
            if (fallbackStop && hasTrailingStop) {
                // 与正常开仓同样的起点，K 线恢复后由移动止损接管
                position.setStopLossStage(StopLossStage.INITIAL);
                position.setHighestPrice(basePrice);
                position.setLowestPrice(basePrice);
            }
            log.info("[Fixed SL] strategy={} side={} basePrice={} pct={}% stopLoss={} atrFallback={}",
                    strategy.getName(), position.getSide(), basePrice,
                    strategy.getStopLossPct(), position.getStopLoss(), fallbackStop);
        }

        // ── 固定百分比止盈（仅在未启用分阶段时生效；ATR 止盈算不出来时回退）─────
        boolean fallbackTp = atrTpUnavailable && position.getTakeProfit() == null
                && isPositive(strategy.getTakeProfitPct());
        if ((!hasStagedTp && !hasAtrTp && hasPctTp) || fallbackTp) {
            BigDecimal pct = strategy.getTakeProfitPct()
                    .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
            BigDecimal takeProfit = isShort
                    ? basePrice.multiply(BigDecimal.ONE.subtract(pct))
                    : basePrice.multiply(BigDecimal.ONE.add(pct));
            position.setTakeProfit(takeProfit.setScale(8, RoundingMode.HALF_UP));
            log.info("[Fixed TP] strategy={} side={} basePrice={} pct={}% takeProfit={}",
                    strategy.getName(), position.getSide(), basePrice,
                    strategy.getTakeProfitPct(), position.getTakeProfit());
        }

        // ── 分阶段止盈：写入第 1 档为 takeProfit（task 检测下一档触发用），
        //    initialQuantity 作为各档平仓量基准，stage 初始化为 0。─────
        if (hasStagedTp) {
            BigDecimal pct1 = strategy.getTakeProfitPct1()
                    .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
            BigDecimal tp1 = isShort
                    ? basePrice.multiply(BigDecimal.ONE.subtract(pct1))
                    : basePrice.multiply(BigDecimal.ONE.add(pct1));
            position.setTakeProfit(tp1.setScale(8, RoundingMode.HALF_UP));
            position.setTakeProfitStage(0);
            if (position.getInitialQuantity() == null
                    || position.getInitialQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                position.setInitialQuantity(position.getQuantity());
            }
            log.info("[Staged TP] strategy={} side={} basePrice={} initialQty={} stage1=({}%,{}%) tp1={}",
                    strategy.getName(), position.getSide(), basePrice,
                    position.getInitialQuantity(),
                    strategy.getTakeProfitPct1(), strategy.getTakeProfitSize1(),
                    position.getTakeProfit());
        }

        // ── 峰值回撤止损：初始化极值追踪（与移动ATR止损独立并存）────────
        // 若 ATR 移动止损已初始化 highestPrice/lowestPrice 则不重复覆盖，否则在此初始化
        if (strategy.getTrailingDropPct() != null
                && strategy.getTrailingDropPct().compareTo(BigDecimal.ZERO) > 0) {
            if (position.getHighestPrice() == null) position.setHighestPrice(basePrice);
            if (position.getLowestPrice()  == null) position.setLowestPrice(basePrice);
        }

        positionManagementService.updateStopLossTakeProfit(position);

        boolean priceStopConfigured = hasTrailingStop || hasAtrStop || isPositive(strategy.getStopLossPct());
        if (priceStopConfigured && position.getStopLoss() == null) {
            alertNoStopLoss(order, strategy, position);
        }
    }

    private static boolean isPositive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    /** 配了价格止损但持仓最终没有止损：每个持仓告警一次。入账事务回滚时不发 */
    private void alertNoStopLoss(Order order, Strategy strategy, Position position) {
        Order about = new Order();
        about.setStrategyId(strategy.getId());
        about.setAccountId(position.getAccountId());
        about.setExchange(position.getExchange());
        about.setSymbol(position.getSymbol());
        about.setSide(order.getSide());
        about.setQuantity(position.getQuantity());
        about.setCreateBy(strategy.getCreateBy());
        String message = "策略 [" + strategy.getName() + "] " + position.getSymbol() + " "
                + position.getSide() + " 持仓没有止损（取不到 ATR，且没有可回退的百分比止损），需要人工处理";
        Runnable send = () -> {
            if (!noStopAlerted.add(position.getId())) return;
            try {
                compositeTradeNotifier.notifyCloseFailureAsync(about, "NO_STOP_LOSS", message);
            } catch (Exception e) {
                log.warn("[SL] 无止损告警发送失败: {}", e.getMessage());
            }
        };
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            send.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                send.run();
            }
        });
    }

    /**
     * K线收盘后更新该策略所有OPEN持仓的移动ATR止损阶段。
     * <p>
     * 由 TradeExecutionListenerImpl.onKLineClose() 调用，
     * 按 INITIAL → BREAKEVEN → TRAILING 状态机推进止损价。
     * </p>
     *
     * @param strategy 策略（含四参数）
     * @param atrValue 最新ATR值（由 StrategyEngineService 计算后传入，避免重复查询）
     * @param klines   主周期K线（升序），取末尾收盘价作为当前价格
     */
    public void updateTrailingStops(Strategy strategy, BigDecimal atrValue, List<KLine> klines) {
        if (atrValue == null || atrValue.compareTo(BigDecimal.ZERO) <= 0) return;
        if (klines == null || klines.isEmpty()) return;

        BigDecimal currentPrice = klines.get(klines.size() - 1).getClose();
        if (currentPrice == null) return;

        List<Position> openPositions = positionManagementService.findOpenPositionsByStrategy(strategy.getId());
        if (openPositions.isEmpty()) return;

        for (Position position : openPositions) {
            try {
                boolean isShort = position.getSide() == PositionSide.SHORT;
                StopLossStage stage = position.getStopLossStage();
                // stage == null 表示该持仓不是追踪止损模式（非本功能管辖），直接跳过
                if (stage == null) continue;

                switch (stage) {
                    case INITIAL -> evaluateBreakeven(position, strategy, currentPrice, atrValue, isShort);
                    case BREAKEVEN -> evaluateTrailingActivation(position, strategy, currentPrice, atrValue, isShort);
                    case TRAILING -> updateTrailingStopPrice(position, strategy, currentPrice, atrValue, isShort);
                }
            } catch (Exception e) {
                log.error("[Trailing SL] Error updating position {}: {}", position.getId(), e.getMessage(), e);
            }
        }
    }

    // ─── SuperTrend 动态止损 ──────────────────────────────────────────

    /**
     * K线收盘后更新该策略所有 OPEN 持仓的 SuperTrend 动态止损价。
     * <p>
     * 由 {@link com.vertex.service.order.service.TradeExecutionListenerImpl#onSuperTrendStopUpdate} 触发。
     * <ul>
     *   <li>趋势方向与持仓方向一致时：计算并写入 position.superTrendStopLoss</li>
     *   <li>趋势反转时：跳过，冻结当前止损值，等待其他止损机制或反向信号平仓</li>
     * </ul>
     * </p>
     *
     * @param strategy        策略（含 superTrendSlOffsetPct 配置）
     * @param superTrendValue SuperTrend 当前值（上升=lowerBand；下降=upperBand）
     * @param trendUp         true=上升趋势，false=下降趋势
     */
    /**
     * EMA_TRAIL 动态止损更新（每根 K 线收盘后由 StrategyEngineService 通过 listener 调）。
     * <p>
     * LONG  : newSL = minEma × (1 - buffer%)；trailing 时只朝上移
     * SHORT : newSL = maxEma × (1 + buffer%)；trailing 时只朝下移
     * emaTrailingEnabled=0 时允许倒退（波段止损）。
     * </p>
     */
    public void updateEmaTrailStopLoss(Strategy strategy, BigDecimal minEma, BigDecimal maxEma) {
        if (strategy.getEmaTrailPeriod() == null || strategy.getEmaTrailPeriod() <= 0) return;
        if (strategy.getEmaTrailBufferPct() == null
                || strategy.getEmaTrailBufferPct().compareTo(BigDecimal.ZERO) <= 0) return;

        List<Position> openPositions = positionManagementService.findOpenPositionsByStrategy(strategy.getId());
        if (openPositions.isEmpty()) return;

        // buffer 是百分比（0.5 = 0.5%），转小数
        BigDecimal bufferFrac = strategy.getEmaTrailBufferPct()
                .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
        boolean trailingOnly = strategy.getEmaTrailingEnabled() == null
                || strategy.getEmaTrailingEnabled() == 1;

        for (Position position : openPositions) {
            try {
                boolean isShort = position.getSide() == PositionSide.SHORT;
                BigDecimal newSL = isShort
                        ? maxEma.multiply(BigDecimal.ONE.add(bufferFrac)).setScale(8, RoundingMode.HALF_UP)
                        : minEma.multiply(BigDecimal.ONE.subtract(bufferFrac)).setScale(8, RoundingMode.HALF_UP);

                // ★ Bug 修复：SL 必须在正确一侧（SHORT: SL > current，LONG: SL < current），
                //   否则跳过更新，避免"SL 落到当前价错误一侧 → 立即触发平仓"
                //   触发场景：EMA 由于历史价格 lagging 在错误一侧（趋势反转刚开始时常见）
                BigDecimal currentPrice = position.getCurrentPrice();
                if (currentPrice != null && currentPrice.compareTo(BigDecimal.ZERO) > 0) {
                    boolean slOnWrongSide = isShort
                            ? newSL.compareTo(currentPrice) <= 0
                            : newSL.compareTo(currentPrice) >= 0;
                    if (slOnWrongSide) {
                        log.info("[EMA_TRAIL SL] Skip: newSL={} on wrong side of currentPrice={} (isShort={}) position={}",
                                newSL, currentPrice, isShort, position.getId());
                        continue;
                    }
                }

                BigDecimal existing = position.getStopLoss();
                boolean shouldUpdate;
                if (existing == null) {
                    shouldUpdate = true;
                } else if (!trailingOnly) {
                    shouldUpdate = true;   // 波段模式：允许倒退
                } else {
                    // trailing：LONG 只升（newSL > existing），SHORT 只降（newSL < existing）
                    shouldUpdate = isShort
                            ? newSL.compareTo(existing) < 0
                            : newSL.compareTo(existing) > 0;
                }
                if (!shouldUpdate) {
                    log.debug("[EMA_TRAIL SL] Skipped (unfavorable move): position={} existing={} new={} trailingOnly={}",
                            position.getId(), existing, newSL, trailingOnly);
                    continue;
                }

                position.setStopLoss(newSL);
                positionManagementService.updateStopLossOnly(position);
                log.info("[EMA_TRAIL SL] Updated: strategy={} position={} side={} minEma={} maxEma={} buffer={}% newSL={} trailing={}",
                        strategy.getName(), position.getId(), position.getSide(),
                        minEma, maxEma, strategy.getEmaTrailBufferPct(), newSL, trailingOnly);
            } catch (Exception e) {
                log.error("[EMA_TRAIL SL] Error updating position {}: {}", position.getId(), e.getMessage(), e);
            }
        }
    }

    public void updateSuperTrendStopLoss(Strategy strategy, BigDecimal superTrendValue, boolean trendUp) {
        if (strategy.getSuperTrendSlOffsetPct() == null
                || strategy.getSuperTrendSlOffsetPct().compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }

        List<Position> openPositions = positionManagementService.findOpenPositionsByStrategy(strategy.getId());
        if (openPositions.isEmpty()) {
            return;
        }

        BigDecimal pct = strategy.getSuperTrendSlOffsetPct()
                .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);

        for (Position position : openPositions) {
            try {
                boolean isShort = position.getSide() == PositionSide.SHORT;

                // 趋势反转时冻结止损，不更新
                if (isShort && trendUp) {
                    log.debug("[SuperTrend SL] Trend reversed (up) for SHORT position {}, skipping", position.getId());
                    continue;
                }
                if (!isShort && !trendUp) {
                    log.debug("[SuperTrend SL] Trend reversed (down) for LONG position {}, skipping", position.getId());
                    continue;
                }

                // 多仓：支撑位下方偏移；空仓：阻力位上方偏移
                BigDecimal stopLossPrice = isShort
                        ? superTrendValue.multiply(BigDecimal.ONE.add(pct)).setScale(8, RoundingMode.HALF_UP)
                        : superTrendValue.multiply(BigDecimal.ONE.subtract(pct)).setScale(8, RoundingMode.HALF_UP);

                // 止损价只向有利方向移动（LONG 只升不降 / SHORT 只降不升），防止 ATR 扩张时止损倒退
                BigDecimal existing = position.getSuperTrendStopLoss();
                boolean shouldUpdate = existing == null
                        || (isShort  && stopLossPrice.compareTo(existing) < 0)   // SHORT：止损价下降才更新
                        || (!isShort && stopLossPrice.compareTo(existing) > 0);  // LONG ：止损价上升才更新
                if (!shouldUpdate) {
                    log.debug("[SuperTrend SL] Skipped (unfavorable move): position={} existing={} new={}",
                            position.getId(), existing, stopLossPrice);
                    continue;
                }

                position.setSuperTrendStopLoss(stopLossPrice);
                positionManagementService.updateSuperTrendStopLoss(position);
                log.info("[SuperTrend SL] Updated: strategy={} position={} side={} superTrend={} trendUp={} stopLoss={}",
                        strategy.getName(), position.getId(), position.getSide(),
                        superTrendValue, trendUp, stopLossPrice);
            } catch (Exception e) {
                log.error("[SuperTrend SL] Error updating position {}: {}", position.getId(), e.getMessage(), e);
            }
        }
    }

    // ─── 出场条件处理 ─────────────────────────────────────────────────

    /**
     * 处理出场条件：时间止损 + 指标出场。
     * <p>
     * 每根K线收盘后由 {@link com.vertex.service.order.service.TradeExecutionListenerImpl#onExitConditionCheck} 触发。
     * <ul>
     *   <li>更新各持仓的 openBarCount（开仓后经历的K线根数）</li>
     *   <li>检查 maxHoldingBars 时间止损，超过则强制平仓</li>
     *   <li>根据 exitSignalType 判断方向：多头+SELL 或 空头+BUY 则平仓</li>
     * </ul>
     * </p>
     *
     * @param strategy        策略配置（含 maxHoldingBars、minSignalStrength）
     * @param exitSignalType  出场指标评估结果（NEUTRAL=无信号；SELL=多头出场；BUY=空头出场）
     * @param signalStrength  出场信号强度（0-100）
     */
    public void processExitConditions(Strategy strategy, SignalType exitSignalType, int signalStrength) {
        List<Position> openPositions = positionManagementService.findOpenPositionsByStrategy(strategy.getId());
        if (openPositions.isEmpty()) return;

        int minStrength = (strategy.getMinSignalStrength() != null && strategy.getMinSignalStrength() > 0)
                ? strategy.getMinSignalStrength() : 0;

        for (Position pos : openPositions) {
            try {
                // 1. 更新持仓K线计数（列级精确写入，避免覆盖并发更新的 superTrendStopLoss 等字段）
                int barCount = (pos.getOpenBarCount() != null ? pos.getOpenBarCount() : 0) + 1;
                pos.setOpenBarCount(barCount);
                positionManagementService.updateOpenBarCount(pos);

                // 2. 时间止损：超过最大持仓K线数强制平仓
                if (strategy.getMaxHoldingBars() != null && barCount >= strategy.getMaxHoldingBars()) {
                    log.info("[出场-时间止损] positionId={} side={} barCount={} maxBars={}",
                            pos.getId(), pos.getSide(), barCount, strategy.getMaxHoldingBars());
                    executeClose(pos);
                    continue;
                }

                // 3. 指标出场：NEUTRAL 信号时跳过；方向需与持仓方向匹配
                if (exitSignalType == SignalType.NEUTRAL) continue;
                boolean isLong = pos.getSide() == PositionSide.LONG;
                boolean shouldExit = (isLong && exitSignalType == SignalType.SELL)
                        || (!isLong && exitSignalType == SignalType.BUY);

                if (shouldExit && signalStrength >= minStrength) {
                    log.info("[出场-指标] positionId={} side={} signal={} strength={}",
                            pos.getId(), pos.getSide(), exitSignalType, signalStrength);
                    executeClose(pos);
                }
            } catch (Exception e) {
                log.error("[Exit] Error processing exit for position {}: {}", pos.getId(), e.getMessage(), e);
            }
        }
    }

    /**
     * NEUTRAL 信号时的补充平仓判据：入场指标反向占比 ≥ 阈值即平仓。
     * <p>
     * 触发方（{@link com.vertex.service.order.service.TradeExecutionListenerImpl#onNeutralVoteExitCheck}）
     * 已经保证只在 signal 为 NEUTRAL 且策略配了 {@code exitOnOppositeVoteRatio} 时才调用。
     * 这里只关心"对每个 OPEN 持仓算方向匹配的 close ratio 是否达标"。
     * </p>
     * <p>
     * closeRatio 语义（纯计数、不算权重、不算 FILTER）：
     * <pre>
     *   LONG 持仓：closeRatio = sellCount / (buyCount + sellCount + neutralCount)
     *   SHORT 持仓：closeRatio = buyCount / (buyCount + sellCount + neutralCount)
     *   closeRatio ≥ strategy.exitOnOppositeVoteRatio → 触发 executeClose
     * </pre>
     * </p>
     */
    public void processNeutralVoteExit(Strategy strategy,
                                       int buyCount, int sellCount, int neutralCount) {
        BigDecimal threshold = strategy.getExitOnOppositeVoteRatio();
        if (threshold == null || threshold.compareTo(BigDecimal.ZERO) <= 0) return;
        int total = buyCount + sellCount + neutralCount;
        if (total == 0) return;

        List<Position> openPositions =
                positionManagementService.findOpenPositionsByStrategy(strategy.getId());
        if (openPositions.isEmpty()) return;

        double thr = threshold.doubleValue();
        for (Position pos : openPositions) {
            try {
                int oppositeCount = (pos.getSide() == PositionSide.LONG) ? sellCount : buyCount;
                double closeRatio = (double) oppositeCount / total;
                if (closeRatio >= thr) {
                    log.info("[出场-反向占比] positionId={} side={} closeRatio={}/{}={} threshold={}",
                            pos.getId(), pos.getSide(), oppositeCount, total,
                            String.format("%.3f", closeRatio), threshold);
                    executeClose(pos);
                }
            } catch (Exception e) {
                log.error("[Exit-NeutralVote] Error processing position {}: {}",
                        pos.getId(), e.getMessage(), e);
            }
        }
    }

    /** INITIAL → BREAKEVEN：价格突破 entry + breakevenActivationMultiplier × ATR */
    private void evaluateBreakeven(Position position, Strategy strategy,
                                   BigDecimal currentPrice, BigDecimal atrValue, boolean isShort) {
        if (strategy.getBreakevenActivationMultiplier() == null) return;
        BigDecimal entryPrice = position.triggerBasePrice();
        BigDecimal threshold = atrValue.multiply(strategy.getBreakevenActivationMultiplier());

        boolean activated = isShort
                ? currentPrice.compareTo(entryPrice.subtract(threshold)) <= 0
                : currentPrice.compareTo(entryPrice.add(threshold)) >= 0;

        if (activated) {
            position.setStopLoss(entryPrice.setScale(8, RoundingMode.HALF_UP));
            position.setStopLossStage(StopLossStage.BREAKEVEN);
            positionManagementService.updateStopLossTakeProfit(position);
            log.info("[Trailing SL] BREAKEVEN activated: position={} side={} stopLoss=entryPrice={}",
                    position.getId(), position.getSide(), entryPrice);
        }
    }

    /** BREAKEVEN → TRAILING：价格突破 entry + trailingActivationMultiplier × ATR */
    private void evaluateTrailingActivation(Position position, Strategy strategy,
                                            BigDecimal currentPrice, BigDecimal atrValue, boolean isShort) {
        if (strategy.getTrailingActivationMultiplier() == null) return;
        BigDecimal entryPrice = position.triggerBasePrice();
        BigDecimal threshold = atrValue.multiply(strategy.getTrailingActivationMultiplier());

        boolean activated = isShort
                ? currentPrice.compareTo(entryPrice.subtract(threshold)) <= 0
                : currentPrice.compareTo(entryPrice.add(threshold)) >= 0;

        if (activated) {
            // 初始化极值追踪字段并立即计算追踪止损。
            // 若峰值回撤止损已记录了更优的历史极值（LONG:更高；SHORT:更低），保留其值，
            // 避免覆盖后使峰值回撤止损阈值变得宽松。
            if (isShort) {
                if (position.getLowestPrice() == null || currentPrice.compareTo(position.getLowestPrice()) < 0) {
                    position.setLowestPrice(currentPrice);
                }
            } else {
                if (position.getHighestPrice() == null || currentPrice.compareTo(position.getHighestPrice()) > 0) {
                    position.setHighestPrice(currentPrice);
                }
            }
            position.setStopLossStage(StopLossStage.TRAILING);
            updateTrailingStopPrice(position, strategy, currentPrice, atrValue, isShort);
            log.info("[Trailing SL] TRAILING activated: position={} side={} currentPrice={}",
                    position.getId(), position.getSide(), currentPrice);
        }
    }

    /** TRAILING：更新极值价格，止损只朝有利方向移动（LONG只升，SHORT只降） */
    private void updateTrailingStopPrice(Position position, Strategy strategy,
                                         BigDecimal currentPrice, BigDecimal atrValue, boolean isShort) {
        if (strategy.getTrailingDistanceMultiplier() == null) return;
        BigDecimal trailingOffset = atrValue.multiply(strategy.getTrailingDistanceMultiplier());
        boolean updated = false;

        if (isShort) {
            BigDecimal lowestPrice = position.getLowestPrice() != null ? position.getLowestPrice() : currentPrice;
            if (currentPrice.compareTo(lowestPrice) < 0) {
                position.setLowestPrice(currentPrice);
                lowestPrice = currentPrice;
                updated = true;
            }
            // SHORT 止损 = 最低价 + 追踪距离（止损只下移）
            BigDecimal newStop = lowestPrice.add(trailingOffset).setScale(8, RoundingMode.HALF_UP);
            if (position.getStopLoss() == null || newStop.compareTo(position.getStopLoss()) < 0) {
                position.setStopLoss(newStop);
                updated = true;
            }
        } else {
            BigDecimal highestPrice = position.getHighestPrice() != null ? position.getHighestPrice() : currentPrice;
            if (currentPrice.compareTo(highestPrice) > 0) {
                position.setHighestPrice(currentPrice);
                highestPrice = currentPrice;
                updated = true;
            }
            // LONG 止损 = 最高价 - 追踪距离（止损只上移）
            BigDecimal newStop = highestPrice.subtract(trailingOffset).setScale(8, RoundingMode.HALF_UP);
            if (position.getStopLoss() == null || newStop.compareTo(position.getStopLoss()) > 0) {
                position.setStopLoss(newStop);
                updated = true;
            }
        }

        if (updated) {
            positionManagementService.updateStopLossTakeProfit(position);
            log.debug("[Trailing SL] Stop updated: position={} side={} newStop={}",
                    position.getId(), position.getSide(), position.getStopLoss());
        }
    }

    /**
     * 使用 Wilder 平滑法（与 AtrIndicator 算法一致）计算 ATR。
     *
     * @param exchange 交易所
     * @param symbol   交易对
     * @param interval K 线周期
     * @param period   ATR 周期（通常为 14）
     * @return ATR 绝对值，数据不足时返回 null
     */
    private BigDecimal computeAtr(String exchange, String symbol, KLineInterval interval, int period) {
        try {
            // 多取 3 倍 period：前 period 根用作 Wilder 平滑种子，再 period 根用于充分预热，
            // 最后 1 根用于计算 True Range（需要 prevClose）。
            // 必须降序取最新 bar：升序 + 无时间区间会从 RocksDB 前缀起点读到最老的数据。
            // 多取 1 根以便剔除当前未收盘 bar（与回测只用已收盘 bar 对齐），再翻转为升序。
            List<KLine> latest = klineStore.query(
                    exchange, symbol, interval, null, null, period * 3 + 2, false);
            List<KLine> klines = null;
            if (latest != null) {
                klines = new java.util.ArrayList<>(latest.stream()
                        .filter(k -> !Boolean.FALSE.equals(k.getClosed()))
                        .limit(period * 3 + 1)
                        .toList());
                java.util.Collections.reverse(klines);
            }
            if (klines == null || klines.size() < 2) {
                log.warn("[ATR] Insufficient kline data for {} {} {}: got {}",
                        exchange, symbol, interval, klines == null ? 0 : klines.size());
                return null;
            }

            // 计算 True Range 序列
            double[] trueRanges = new double[klines.size() - 1];
            for (int i = 1; i < klines.size(); i++) {
                KLine cur  = klines.get(i);
                KLine prev = klines.get(i - 1);
                double highLow   = cur.getHigh().doubleValue()  - cur.getLow().doubleValue();
                double highClose = Math.abs(cur.getHigh().doubleValue() - prev.getClose().doubleValue());
                double lowClose  = Math.abs(cur.getLow().doubleValue()  - prev.getClose().doubleValue());
                trueRanges[i - 1] = Math.max(highLow, Math.max(highClose, lowClose));
            }

            // Wilder 平滑（首值取简单均值）
            int calcPeriod = Math.min(period, trueRanges.length);
            double atr = 0;
            for (int i = 0; i < calcPeriod; i++) atr += trueRanges[i];
            atr /= calcPeriod;
            for (int i = calcPeriod; i < trueRanges.length; i++) {
                atr = (atr * (period - 1) + trueRanges[i]) / period;
            }

            return BigDecimal.valueOf(atr);
        } catch (Exception e) {
            log.error("[ATR] Failed to compute ATR for {} {} {}: {}", exchange, symbol, interval, e.getMessage());
            return null;
        }
    }

    // ─── 工具方法 ─────────────────────────────────────────────

    // ─── 日亏损熔断 ───────────────────────────────────────────

    /**
     * 判断策略当前是否处于日亏损熔断暂停期。
     * <p>
     * 每次均从 DB 重新读取最新状态，避免信号处理与 StopLossTakeProfitTask
     * 并发写入之间的竞态——两者可能在同一根 K 线内分别读写 tradingPausedUntil。
     * tradingPausedUntil 在 DB 中持久化（ALWAYS 策略），重启后仍有效。
     * </p>
     */
    private boolean isStrategyTradingPaused(Strategy strategy) {
        try {
            Strategy fresh = strategyRefMapper.selectById(strategy.getId());
            if (fresh == null || fresh.getTradingPausedUntil() == null) return false;
            return LocalDateTime.now(ZoneOffset.UTC).isBefore(fresh.getTradingPausedUntil());
        } catch (Exception e) {
            log.warn("[StopLossPause] Failed to reload strategy {} for pause check, using cached value: {}",
                    strategy.getId(), e.getMessage());
            // 降级：使用传入对象的缓存值，保证不因 DB 异常阻塞交易
            if (strategy.getTradingPausedUntil() == null) return false;
            return LocalDateTime.now(ZoneOffset.UTC).isBefore(strategy.getTradingPausedUntil());
        }
    }

    /**
     * 止损专用平仓入口：执行平仓后，若策略启用了止损熔断开关且仓位实际亏损，则触发 24h 暂停。
     * <p>
     * 仅应由止损机制调用（固定止损、ATR移动止损、峰值回撤止损），不应由信号出场、止盈、时间止损调用。
     * 移动止损在盈利区间触发（如追踪锁利）不会激活熔断。
     * </p>
     */
    public void executeStopLossClose(Position position) {
        executeClose(position);
        // 仅当策略开启止损熔断 且 仓位实际亏损时触发暂停
        if (isPositionAtLoss(position)) {
            checkAndApplyStopLossPause(position);
        }
    }

    /**
     * Mid-bar close 后写入"短冷静期"：复用 {@link Strategy#getTradingPausedUntil()}，
     * 把 pause 持续到"出场 K 下一根 K 的收盘前"。
     * <p>
     * 由 {@link com.vertex.service.order.task.StopLossTakeProfitTask} 在每次 mid-bar 触发平仓后调用。
     * 覆盖所有 close 类型：固定 SL / SuperTrend / 峰值回撤 / 单级 TP / 分阶段 TP 末档。
     * </p>
     * <p>
     * 对齐语义：回测里 {@code closedByStopOrTp=true} 会屏蔽同根 K 的 signal 开仓。
     * 本方法把 tradingPausedUntil 设到"出场 K 结束后一个 K 的时长"，
     * 使 {@link #isStrategyTradingPaused} 在同根 K 的 signal 处理时返回 true，
     * 下一根 K 收盘时自动放行。
     * </p>
     * <p>
     * 并发/异步安全：直接写 DB（列级 update），不依赖 ThreadLocal / 事件 / 内存态。
     * 和已有 24h SL 熔断取 max，不缩短更长的 pause。
     * </p>
     */
    public void applyShortCooldown(Long strategyId) {
        if (strategyId == null) return;
        try {
            Strategy strategy = strategyRefMapper.selectById(strategyId);
            if (strategy == null || strategy.getInterval() == null) return;
            // TARGET 策略不写短冷静期
            if (StrategyType.isTarget(strategy.getStrategyType())) return;
            long intervalMs = strategy.getInterval().getMillis();
            if (intervalMs <= 0) return;

            long now = System.currentTimeMillis();
            long exitBarOpen = (now / intervalMs) * intervalMs;
            // Pause 到"出场 K 下一根 K 的结束"，保证同根 K 的 signal 被屏蔽、下一根 K 收盘时放行
            LocalDateTime cooldownUntil = Instant.ofEpochMilli(exitBarOpen + 2 * intervalMs)
                    .atZone(ZoneOffset.UTC).toLocalDateTime();

            // 和已有 tradingPausedUntil 取 max：不缩短 24h SL 熔断等更长的 pause
            LocalDateTime existing = strategy.getTradingPausedUntil();
            LocalDateTime target = (existing != null && existing.isAfter(cooldownUntil))
                    ? existing : cooldownUntil;

            // 列级 update，避免 updateById 覆盖并发修改的其他字段
            strategyRefMapper.update(null,
                    new LambdaUpdateWrapper<Strategy>()
                            .eq(Strategy::getId, strategyId)
                            .set(Strategy::getTradingPausedUntil, target));
            log.info("[Cooldown] Mid-bar close cooldown strategy=[{}] interval={} until={} UTC",
                    strategy.getName(), strategy.getInterval().getCode(), target);
        } catch (Exception e) {
            log.warn("[Cooldown] Failed to apply short cooldown for strategy {}: {}",
                    strategyId, e.getMessage());
        }
    }

    /**
     * 判断仓位是否以亏损状态平仓。
     * <ul>
     *   <li>PAPER 模式：{@code closePosition()} 执行后 realizedPnl 已更新，直接使用。</li>
     *   <li>LIVE 模式：{@code StopLossTakeProfitTask} 在调用前已更新 unrealizedPnl，以此作为代理。</li>
     *   <li>兜底：比较止损价与入场价方向判断。</li>
     * </ul>
     */
    private boolean isPositionAtLoss(Position position) {
        // PAPER：closePosition() 已将 realizedPnl 写入 position 对象
        if (position.getTradeMode() == ExecutionMode.PAPER) {
            return position.getRealizedPnl() != null
                    && position.getRealizedPnl().compareTo(BigDecimal.ZERO) < 0;
        }
        // LIVE：StopLossTakeProfitTask 在调用前刷新了 unrealizedPnl，以此估算方向
        if (position.getUnrealizedPnl() != null) {
            return position.getUnrealizedPnl().compareTo(BigDecimal.ZERO) < 0;
        }
        // 兜底：用有效止损价与入场价的方向关系判断是否亏损
        // LONG  SL < entryPrice → 亏损区; LONG  SL >= entryPrice → 移动止损/SuperTrend已锁利
        // SHORT SL > entryPrice → 亏损区; SHORT SL <= entryPrice → 移动止损/SuperTrend已锁利
        // 优先使用 superTrendStopLoss（仅配置了SuperTrend止损、没有固定SL时生效）
        BigDecimal effectiveSl = position.getStopLoss() != null
                ? position.getStopLoss()
                : position.getSuperTrendStopLoss();
        BigDecimal basePrice = position.triggerBasePrice();
        if (basePrice != null && effectiveSl != null) {
            boolean isShort = position.getSide() == PositionSide.SHORT;
            return isShort
                    ? effectiveSl.compareTo(basePrice) > 0
                    : effectiveSl.compareTo(basePrice) < 0;
        }
        return false; // 无法判断时保守处理：不触发熔断
    }

    /**
     * 止损平仓后触发熔断暂停。
     * <p>
     * 触发条件：策略启用了 pauseOnStopLoss 开关（=1）
     * 触发动作：将 tradingPausedUntil 设置为 now+24h 并写入 DB，重启后仍有效。
     * </p>
     */
    private void checkAndApplyStopLossPause(Position position) {
        if (position.getStrategyId() == null) return;
        try {
            Strategy strategy = strategyRefMapper.selectById(position.getStrategyId());
            if (strategy == null
                    || strategy.getPauseOnStopLoss() == null
                    || strategy.getPauseOnStopLoss() != 1) return;
            // TARGET 策略不写 24 小时止损暂停
            if (StrategyType.isTarget(strategy.getStrategyType())) return;

            // 已处于有效暂停期内则跳过（不重复写库）
            if (strategy.getTradingPausedUntil() != null
                    && LocalDateTime.now(ZoneOffset.UTC).isBefore(strategy.getTradingPausedUntil())) {
                return;
            }
            LocalDateTime pauseUntil = LocalDateTime.now(ZoneOffset.UTC).plusHours(24);
            // 列级更新：只写 tradingPausedUntil，避免 updateById 覆盖并发修改的其他字段（如 enabled）
            strategyRefMapper.update(null,
                    new LambdaUpdateWrapper<Strategy>()
                            .eq(Strategy::getId, strategy.getId())
                            .set(Strategy::getTradingPausedUntil, pauseUntil));
            log.warn("[StopLossPause] 熔断触发 strategy=[{}] 止损亏损，暂停开仓至 {} UTC",
                    strategy.getName(), pauseUntil);
        } catch (Exception e) {
            log.error("[StopLossPause] Error applying stop-loss pause for position {}: {}",
                    position.getId(), e.getMessage(), e);
        }
    }

    private MarketType getAccountMarketType(Long accountId) {
        if (accountId == null) return null;
        try {
            ExchangeAccount account = accountService.getAccountEntity(accountId);
            return account.getMarketType();
        } catch (Exception e) {
            log.warn("Failed to get account market type for accountId={}: {}", accountId, e.getMessage());
            return null;
        }
    }

    private String extractQuoteAsset(String symbol) {
        if (symbol == null) return "USDT";
        int idx = symbol.indexOf('-');
        if (idx > 0) return symbol.substring(idx + 1).toUpperCase();
        String upper = symbol.toUpperCase();
        for (String quote : new String[]{"USDT", "BUSD", "USDC", "BTC", "ETH", "BNB"}) {
            if (upper.endsWith(quote)) return quote;
        }
        return "USDT";
    }
}
