package com.vertex.service.order.service.impl;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.vertex.api.config.TradingOverrides;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyTp;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.client.BinanceFuturesClient;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.mapper.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

import static com.vertex.model.entity.trading.TpOrder.State;

/**
 * 止盈挂单对账：核实活动行、按增量入账、撤掉不该挂的、给符合条件的持仓挂单。
 * 只在自己的单线程上运行。网络请求期间只持有挂单锁，持仓锁只在读写数据库时 tryLock。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TpMakerReconciler {

    /** 交易设置表的覆盖值；未部署时全部用 yaml */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.api.config.ITradingConfig tradingConfig = com.vertex.api.config.ITradingConfig.YAML_ONLY;

    /** 对账线程单个请求的上限 */
    private static final long REQUEST_MS = 2000;
    private static final long RISK_CHECK_MS = 30_000;
    private static final long FEE_RETRY_MS = 30_000;
    private static final Duration FEE_ESTIMATE_AFTER = Duration.ofMinutes(10);
    private static final long SWEEP_MS = 300_000;
    /** 雪花 ID 的起始时间 */
    private static final long SNOWFLAKE_EPOCH = 1288834974657L;

    private final TpMakerService tp;
    private final TpOrderBooker booker;
    private final TradeExecutionService trades;
    private final PositionManagementService positionManagementService;
    private final PaperTradingService paperTradingService;
    private final TradeFeeService tradeFeeService;
    private final ExchangeAccountServiceImpl accountService;
    private final BinanceFuturesClient client;
    private final TradingProperties properties;
    private final TpOrderMapper tpOrderMapper;
    private final StrategyTpRefMapper strategyTpMapper;
    private final StrategyRefMapper strategyRefMapper;
    private final PositionMapper positionMapper;
    private final OrderMapper orderMapper;

    private final ConcurrentHashMap<Long, Long> feeTriedAt = new ConcurrentHashMap<>();
    private long sweptAt = Long.MIN_VALUE;

    public synchronized void runOnce() {
        if (!tp.ensureLoaded() || tp.tableUnavailable()) return;
        // 整轮用同一份快照
        TradingOverrides settings = tradingConfig.current();
        boolean gate = settings.tpMakerLive(properties.isTpMakerLiveEnabled());
        // 闸门关着且没有活动行时，不发任何新的交易所请求
        boolean mayRequest = gate || !tp.slots.isEmpty();
        for (TpMakerService.Slot slot : new ArrayList<>(tp.slots.values())) {
            guarded("sync " + slot.row.getClientOrderId(), () -> {
                try {
                    sync(slot, settings);
                    slot.failures = 0;
                } catch (RuntimeException e) {
                    if (++slot.failures >= 3) {
                        tp.alertOnce("failing:" + slot.row.getId(), "TP_ABNORMAL", slot.row,
                                "止盈挂单连续对账失败，成交可能还没有入账，请在币安核对");
                    }
                    throw e;
                }
            });
        }
        if (gate) guarded("place", this::placeMissing);
        guarded("fee", () -> settleFees(mayRequest));
        guarded("effects", this::drainEffects);
        if (gate) guarded("sweep", this::sweepOrphans);
    }

    private void guarded(String what, Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            if (!tp.noteMissingTable(e)) log.warn("[TpMaker] {} failed: {}", what, e.getMessage(), e);
        }
    }

    /** 在持仓锁内执行，拿不到就放弃 */
    private Predicate<Runnable> underPositionLock(Long positionId) {
        return action -> {
            ReentrantLock lock = trades.positionCloseLock(positionId);
            if (!lock.tryLock()) return false;
            try {
                action.run();
                return true;
            } finally {
                lock.unlock();
            }
        };
    }

    // ─── 活动行 ───────────────────────────────────────────

    private void sync(TpMakerService.Slot slot, TradingOverrides settings) {
        Long positionId = slot.row.getPositionId();
        ReentrantLock lock = tp.tpLock(positionId);
        if (!lock.tryLock()) return;
        try {
            if (tp.slots.get(positionId) != slot) return;
            tp.refresh(slot);
            if (tp.slots.get(positionId) != slot) return;
            TpOrder row = slot.row;
            String[] credentials = accountService.getDecryptedCredentials(row.getAccountId());
            JSONObject remote;
            try {
                remote = client.findOrderByClientId(credentials[0], credentials[1], row.getSymbol(),
                        row.getClientOrderId(), MarketType.USDM, REQUEST_MS);
            } catch (Exception e) {
                log.warn("[TpMaker] Lookup of {} failed: {}", row.getClientOrderId(), e.getMessage());
                slot.verified = false;
                tp.transition(slot, State.UNKNOWN, State.PLACING, State.RESTING);
                return;
            }
            Predicate<Runnable> guard = underPositionLock(positionId);
            if (remote == null) {
                slot.verified = false;
                tp.notFound(slot);
                return;
            }
            if (slot.tick == null) {
                slot.tick = client.tickSize(row.getSymbol(), MarketType.USDM);
            }
            if (tp.apply(slot, remote, guard) != TpMakerService.Outcome.WORKING) return;
            String reason = slot.row.getState() == State.CANCELING ? "撤单中" : cancelReason(slot, settings);
            if (reason != null) {
                log.info("[TpMaker] Canceling {}: {}", row.getClientOrderId(), reason);
                tp.cancel(slot, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2 * REQUEST_MS),
                        REQUEST_MS, guard);
            }
        } finally {
            lock.unlock();
        }
    }

    private String cancelReason(TpMakerService.Slot slot, TradingOverrides settings) {
        if (settings.tpMakerLiveKnownOff(properties.isTpMakerLiveEnabled())) return "全局开关关闭";
        TpOrder row = slot.row;
        Position position = positionManagementService.getById(row.getPositionId());
        if (position == null || position.getStatus() != PositionStatus.OPEN) return "持仓已平";
        String reason = ineligible(position, strategyRefMapper.selectById(row.getStrategyId()));
        if (reason != null) return reason;
        if (!TpMakerService.matches(position, row, slot.step, slot.tick)) return "价格或数量已变化";
        if (tp.now() - slot.riskCheckedAt > RISK_CHECK_MS) {
            slot.riskCheckedAt = tp.now();
            if (!exchangeAgrees(position, slot.step)) return "交易所仓位与本地不一致";
        }
        return null;
    }

    // ─── 适用条件 ─────────────────────────────────────────

    /** @return 不适用的原因；null 表示适用（不含交易所仓位核对和拒单退避） */
    private String ineligible(Position position, Strategy strategy) {
        if (position.getMarketType() != MarketType.USDM || position.getTradeMode() != ExecutionMode.LIVE) {
            return "不是 U 本位实盘持仓";
        }
        if (strategy == null || strategy.getStrategyType() != StrategyType.SIGNAL) return "不是信号类策略";
        if (strategy.getTakeProfitSize1() != null && strategy.getTakeProfitSize1().signum() > 0) return "分阶段止盈";
        if (position.getTakeProfit() == null) return "没有止盈价";
        StrategyTp config = strategyTpMapper.selectById(strategy.getId());
        if (config == null || config.getEnabled() == null || config.getEnabled() != 1) return "策略开关关闭";
        Long createdAt = createdAtMs(position);
        if (createdAt == null || config.getEnabledAtMs() == null || createdAt <= config.getEnabledAtMs()) {
            return "持仓早于开关打开时间";
        }
        Long others = positionMapper.selectCount(new LambdaQueryWrapper<Position>()
                .eq(Position::getAccountId, position.getAccountId())
                .eq(Position::getSymbol, position.getSymbol())
                .eq(Position::getStatus, PositionStatus.OPEN)
                .eq(Position::getTradeMode, ExecutionMode.LIVE)
                .ne(Position::getId, position.getId()));
        if (others != null && others > 0) return "同账户同交易对还有其他持仓";
        Long pending = orderMapper.selectCount(new LambdaQueryWrapper<Order>()
                .eq(Order::getStrategyId, position.getStrategyId())
                .eq(Order::getSymbol, position.getSymbol())
                .eq(Order::getStatus, OrderStatus.SUBMITTED));
        if (pending != null && pending > 0) return "还有未结束的订单";
        BigDecimal spot = paperTradingService.getCurrentPrice(position.getExchange(), position.getSymbol());
        if (spot != null && (crossed(position, spot, position.getStopLoss())
                || crossed(position, spot, position.getSuperTrendStopLoss()))) {
            return "价格已越过止损价";
        }
        return null;
    }

    private static boolean crossed(Position position, BigDecimal price, BigDecimal stop) {
        if (stop == null || stop.signum() <= 0) return false;
        return position.getSide() == PositionSide.SHORT ? price.compareTo(stop) >= 0 : price.compareTo(stop) <= 0;
    }

    /** 雪花 ID 里的时间与创建时间对得上才采信；对不上按不适用处理 */
    static Long createdAtMs(Position position) {
        if (position.getId() == null || position.getCreateTime() == null) return null;
        long fromId = (position.getId() >>> 22) + SNOWFLAKE_EPOCH;
        long created = position.getCreateTime().toInstant(ZoneOffset.UTC).toEpochMilli();
        return Math.abs(fromId - created) <= 60_000 ? fromId : null;
    }

    private boolean exchangeAgrees(Position position, BigDecimal step) {
        String[] credentials = accountService.getDecryptedCredentials(position.getAccountId());
        JSONArray remote = client.getPositionRisk(credentials[0], credentials[1], position.getSymbol(),
                MarketType.USDM);
        String symbol = position.getSymbol().replace("-", "");
        boolean isLong = position.getSide() == PositionSide.LONG;
        BigDecimal total = BigDecimal.ZERO;
        for (int i = 0; i < remote.size(); i++) {
            JSONObject p = remote.getJSONObject(i);
            BigDecimal amount = p.getBigDecimal("positionAmt");
            if (amount == null || !symbol.equalsIgnoreCase(p.getString("symbol"))) continue;
            String side = p.getString("positionSide");
            if (side == null || "BOTH".equals(side)) {
                total = total.add((isLong ? amount : amount.negate()).max(BigDecimal.ZERO));
            } else if (position.getSide().name().equals(side)) {
                total = total.add(amount.abs());
            }
        }
        return total.subtract(position.getQuantity()).abs().compareTo(step) < 0;
    }

    // ─── 挂单 ─────────────────────────────────────────────

    private void placeMissing() {
        List<StrategyTp> enabled = strategyTpMapper.selectList(new LambdaQueryWrapper<StrategyTp>()
                .eq(StrategyTp::getEnabled, 1));
        for (StrategyTp config : enabled) {
            List<Position> positions = positionMapper.selectList(new LambdaQueryWrapper<Position>()
                    .eq(Position::getStrategyId, config.getStrategyId())
                    .eq(Position::getStatus, PositionStatus.OPEN)
                    .eq(Position::getTradeMode, ExecutionMode.LIVE));
            for (Position position : positions) {
                if (tp.slots.containsKey(position.getId())) continue;
                guarded("place for position " + position.getId(), () -> place(position));
            }
        }
    }

    private boolean quiet(Long positionId) {
        Long released = tp.releasedAt.get(positionId);
        return released != null && tp.now() - released < TpMakerService.QUIET_AFTER_RELEASE_MS;
    }

    private void place(Position position) {
        Long positionId = position.getId();
        if (quiet(positionId)) return;
        Strategy strategy = strategyRefMapper.selectById(position.getStrategyId());
        if (ineligible(position, strategy) != null) return;
        BigDecimal step = client.stepSize(position.getSymbol(), MarketType.USDM);
        BigDecimal tick = client.tickSize(position.getSymbol(), MarketType.USDM);
        if (step == null || step.signum() <= 0 || tick == null || tick.signum() <= 0) return;
        BigDecimal price = TpMakerService.makerPrice(position, tick);
        BigDecimal quantity = TpMakerService.floor(position.getQuantity(), step);
        if (price == null || quantity.signum() <= 0) return;
        if (price.multiply(quantity).compareTo(client.minNotional(position.getSymbol(), MarketType.USDM)) < 0) return;
        if (tp.blockedByRejects(positionId, price, quantity)) return;
        if (!exchangeAgrees(position, step)) return;

        ReentrantLock lock = tp.tpLock(positionId);
        if (!lock.tryLock()) return;
        try {
            TpMakerService.Slot[] registered = new TpMakerService.Slot[1];
            underPositionLock(positionId).test(() ->
                    registered[0] = register(positionId, strategy, price, quantity, step));
            TpMakerService.Slot slot = registered[0];
            if (slot == null) return;
            slot.tick = tick;
            slot.riskCheckedAt = tp.now();
            send(slot);
        } finally {
            lock.unlock();
        }
    }

    /** 持仓锁内复核条件，先登记内存、再写 PLACING 行 */
    private TpMakerService.Slot register(Long positionId, Strategy strategy, BigDecimal price, BigDecimal quantity,
                                         BigDecimal step) {
        Position fresh = positionManagementService.getById(positionId);
        if (fresh == null || fresh.getStatus() != PositionStatus.OPEN || quiet(positionId)
                || ineligible(fresh, strategy) != null
                || fresh.getQuantity().compareTo(quantity) < 0) {
            return null;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        TpOrder row = new TpOrder();
        row.setId(IdWorker.getId());
        row.setPositionId(positionId);
        row.setStrategyId(fresh.getStrategyId());
        row.setAccountId(fresh.getAccountId());
        row.setSymbol(fresh.getSymbol());
        row.setSide(fresh.getSide() == PositionSide.SHORT ? OrderSide.BUY : OrderSide.SELL);
        row.setClientOrderId(TpMakerService.ID_PREFIX + row.getId());
        row.setPrice(price);
        row.setQuantity(quantity);
        row.setStepSize(step);
        row.setBookedQty(BigDecimal.ZERO);
        row.setBookedQuote(BigDecimal.ZERO);
        row.setBookedFee(BigDecimal.ZERO);
        row.setFeePending(false);
        row.setState(State.PLACING);
        row.setActiveFlag(1);
        row.setCreateTime(now);
        row.setUpdateTime(now);
        TpMakerService.Slot slot = new TpMakerService.Slot(row);
        if (tp.slots.putIfAbsent(positionId, slot) != null) return null;
        try {
            tpOrderMapper.insert(row);
        } catch (RuntimeException e) {
            // 插入结果不明时（行可能已在库里）保留内存行，交给对账按订单号核实
            if (tpOrderMapper.selectById(row.getId()) == null) tp.slots.remove(positionId, slot);
            throw e;
        }
        return slot;
    }

    private void send(TpMakerService.Slot slot) {
        Long positionId = slot.row.getPositionId();
        tp.refresh(slot);
        if (tp.slots.get(positionId) != slot) return;
        TpOrder row = slot.row;
        if (row.getState() != State.PLACING || quiet(positionId)) {
            // 请求还没发出就要撤：直接结束
            tp.finish(slot, State.DONE, null, "发送前放弃");
            return;
        }
        String[] credentials = accountService.getDecryptedCredentials(row.getAccountId());
        JSONObject result;
        try {
            result = client.placeOrder(credentials[0], credentials[1], row.getSymbol(), row.getSide().name(),
                    "LIMIT_GTX", row.getQuantity(), row.getPrice(), true, MarketType.USDM, row.getClientOrderId());
        } catch (Exception e) {
            String error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (e instanceof BinanceFuturesClient.OrderNotSentException
                    || FuturesCloseService.isDefinitiveRejection(error)) {
                tp.finish(slot, State.REJECTED, null, error.length() > 250 ? error.substring(0, 250) : error);
                tp.reject(row, error);
            } else {
                log.warn("[TpMaker] Order {} result unknown: {}", row.getClientOrderId(), error);
                tp.transition(slot, State.UNKNOWN, State.PLACING);
            }
            return;
        }
        Predicate<Runnable> guard = underPositionLock(positionId);
        tp.apply(slot, result, guard);
        // 请求在途时平仓方已决定撤单
        if (tp.slots.get(positionId) == slot && slot.row.getState() == State.CANCELING) {
            tp.cancel(slot, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2 * REQUEST_MS), REQUEST_MS, guard);
        }
    }

    // ─── 手续费与成交后的动作 ─────────────────────────────

    private void settleFees(boolean mayRequest) {
        List<TpOrder> pending = tpOrderMapper.selectList(new LambdaQueryWrapper<TpOrder>()
                .eq(TpOrder::getFeePending, true));
        for (TpOrder row : pending) {
            Long tried = feeTriedAt.get(row.getId());
            if (tried != null && tp.now() - tried < FEE_RETRY_MS) continue;
            if (mayRequest && row.getExchangeOrderId() != null) {
                Order probe = new Order();
                probe.setId(row.getFeeOrderId());
                probe.setStrategyId(row.getStrategyId());
                probe.setAccountId(row.getAccountId());
                probe.setSymbol(row.getSymbol());
                probe.setMarketType(MarketType.USDM);
                probe.setExchangeOrderId(row.getExchangeOrderId());
                probe.setFilledQuantity(row.getBookedQty());
                probe.setFilledPrice(row.getPrice());
                TradeFeeService.LiveFill fill = tradeFeeService.resolveLiveFuturesFill(probe);
                if (fill.avgPrice() != null) {
                    booker.bookFee(row.getId(), fill.fee(), row.getBookedQty());
                    feeTriedAt.remove(row.getId());
                    continue;
                }
                feeTriedAt.put(row.getId(), tp.now());
            }
            if (Duration.between(row.getUpdateTime(), LocalDateTime.now(ZoneOffset.UTC))
                    .compareTo(FEE_ESTIMATE_AFTER) > 0) {
                StrategyTp config = strategyTpMapper.selectById(row.getStrategyId());
                BigDecimal rate = config == null || config.getMakerFeeRate() == null
                        ? new BigDecimal("0.0002") : config.getMakerFeeRate();
                BigDecimal fee = row.getBookedQuote().multiply(rate).setScale(10, RoundingMode.HALF_UP);
                log.warn("[TpMaker] Using ESTIMATED maker fee for {}: {}", row.getClientOrderId(), fee);
                booker.bookFee(row.getId(), fee, row.getBookedQty());
            }
        }
    }

    private void drainEffects() {
        TpOrderBooker.Booked booked;
        while ((booked = tp.effects.poll()) != null) {
            if (booked.orphan()) {
                TpOrder row = tpOrderMapper.selectById(booked.rowId());
                tp.alertOnce("orphan:" + booked.rowId(), "TP_ORPHAN_FILL", row,
                        "止盈挂单有成交但找不到对应的未平仓持仓，盈亏未入账，请核对");
                continue;
            }
            Order order = orderMapper.selectById(booked.order().getId());
            trades.afterTakeProfitFill(order, booked.closed());
        }
    }

    // ─── 孤儿单 ───────────────────────────────────────────

    /** 只撤“本库有对应行且该行已结束”的 vxp 单，其他一律不碰 */
    private void sweepOrphans() {
        if (sweptAt != Long.MIN_VALUE && tp.now() - sweptAt < SWEEP_MS) return;
        sweptAt = tp.now();
        Map<String, TpOrder> pairs = new LinkedHashMap<>();
        for (TpOrder row : tpOrderMapper.selectList(new LambdaQueryWrapper<TpOrder>()
                .orderByDesc(TpOrder::getId).last("LIMIT 200"))) {
            pairs.putIfAbsent(row.getAccountId() + ":" + row.getSymbol(), row);
        }
        for (TpOrder pair : pairs.values()) {
            guarded("sweep " + pair.getSymbol(), () -> sweep(pair));
        }
    }

    private void sweep(TpOrder pair) {
        String[] credentials = accountService.getDecryptedCredentials(pair.getAccountId());
        JSONArray open = client.getOpenOrders(credentials[0], credentials[1], pair.getSymbol(), MarketType.USDM);
        for (int i = 0; i < open.size(); i++) {
            String clientId = open.getJSONObject(i).getString("clientOrderId");
            if (clientId == null || !clientId.startsWith(TpMakerService.ID_PREFIX)) continue;
            TpOrder row = tpOrderMapper.selectOne(new LambdaQueryWrapper<TpOrder>()
                    .eq(TpOrder::getClientOrderId, clientId));
            if (row == null) {
                TpOrder unknown = new TpOrder();
                unknown.setAccountId(pair.getAccountId());
                unknown.setSymbol(pair.getSymbol());
                unknown.setClientOrderId(clientId);
                tp.alertOnce("unknown:" + clientId, "TP_UNKNOWN_ORDER", unknown,
                        "币安上有本系统前缀但库里没有记录的挂单，未做处理");
            } else if (row.getActiveFlag() == null) {
                log.warn("[TpMaker] Canceling orphan order {}", clientId);
                client.cancelOrderByClientId(credentials[0], credentials[1], pair.getSymbol(), clientId,
                        MarketType.USDM, REQUEST_MS);
            }
        }
    }
}
