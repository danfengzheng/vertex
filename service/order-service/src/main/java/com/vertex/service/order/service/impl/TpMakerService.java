package com.vertex.service.order.service.impl;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.client.BinanceFuturesClient;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.mapper.TpOrderMapper;
import com.vertex.service.order.notify.CompositeTradeNotifier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import static com.vertex.model.entity.trading.TpOrder.State;

/**
 * 止盈挂单的内存活动表、平仓前撤单和单行状态同步。
 * <p>
 * <b>内存表不能比数据库少行</b>：挂单前先登记内存、再写 PLACING 行、再发请求；
 * 只有数据库里该行已结束之后才从内存删除。平仓路径靠“内存里没有活动行”直接返回。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TpMakerService {

    /** 交易设置表的覆盖值；未部署时全部用 yaml */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.api.config.ITradingConfig tradingConfig = com.vertex.api.config.ITradingConfig.YAML_ONLY;

    public static final String ID_PREFIX = "vxp";
    /** 全部成交的挂单让市价平仓单没下成时，订单上记的原因 */
    static final String FILLED_BY_TP = "止盈挂单已成交";

    private static final long RELEASE_BUDGET_MS = 1500;
    private static final long RELEASE_REQUEST_MS = 700;
    private static final long RELEASE_LOCK_WAIT_MS = 500;
    static final long QUIET_AFTER_RELEASE_MS = 60_000;
    private static final long COVER_FRESH_MS = 15_000;
    /** 距落库超过此时间仍查不到，才认定订单从未进入交易所；须大于 recvWindow */
    private static final long NOT_FOUND_AFTER_MS = 5500;
    /** 第 1、2 次拒单后的等待；第 3 次起停挂 */
    private static final long[] REJECT_BACKOFF_MS = {30_000, 120_000};
    private static final long TABLE_RETRY_MS = 300_000;
    private static final Set<String> TERMINAL = FuturesCloseService.TERMINAL;

    private final TpOrderMapper tpOrderMapper;
    private final PositionMapper positionMapper;
    private final BinanceFuturesClient client;
    private final ExchangeAccountServiceImpl accountService;
    private final TpOrderBooker booker;
    private final CompositeTradeNotifier notifier;
    private final TradingProperties properties;

    static final class Slot {
        volatile TpOrder row;
        /** 最近一次确认挂着的时间（clock 毫秒） */
        volatile long verifiedAt;
        volatile boolean verified;
        volatile boolean booking;
        volatile BigDecimal step;
        volatile BigDecimal tick;
        volatile long riskCheckedAt;
        int notFound;
        /** 对账连续失败次数 */
        int failures;

        Slot(TpOrder row) {
            this.row = row;
            this.step = row.getStepSize();
        }
    }

    record Reject(int count, long nextAt, BigDecimal price, BigDecimal quantity) {}

    public enum Release { CLEAR, UNRESOLVED }

    enum Outcome { TERMINAL, WORKING, PENDING, SUSPECT }

    final ConcurrentHashMap<Long, Slot> slots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ReentrantLock> tpLocks = new ConcurrentHashMap<>();
    final ConcurrentHashMap<Long, Long> releasedAt = new ConcurrentHashMap<>();
    final ConcurrentHashMap<Long, Reject> rejects = new ConcurrentHashMap<>();
    private final Set<String> alerted = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Long, Long> coverLogged = new ConcurrentHashMap<>();
    final Queue<TpOrderBooker.Booked> effects = new ConcurrentLinkedQueue<>();
    private volatile boolean loaded;
    private volatile long tableRetryAt;
    private volatile boolean tableMissing;
    private volatile Runnable nudge = () -> {};
    /** 限频与退避用的单调时钟（毫秒），测试中替换 */
    private volatile LongSupplier clock = () -> System.nanoTime() / 1_000_000;

    long now() {
        return clock.getAsLong();
    }

    ReentrantLock tpLock(Long positionId) {
        return tpLocks.computeIfAbsent(positionId, id -> new ReentrantLock(true));
    }

    public void onNudge(Runnable wakeUp) {
        this.nudge = wakeUp;
    }

    /** 请对账线程尽快跑一轮（开仓入账后、现货价已到止盈价时） */
    public void nudge() {
        if (tradingConfig.current().tpMakerLive(properties.isTpMakerLiveEnabled())) nudge.run();
    }

    // ─── 装载 ─────────────────────────────────────────────

    /**
     * 启动后首次使用时从库里装载活动行。
     *
     * @return false 表示没装载成功，不能认定没有挂单
     */
    synchronized boolean ensureLoaded() {
        if (loaded) return true;
        if (tableUnavailable()) return true; // 没有表就不可能有挂单
        try {
            List<TpOrder> rows = tpOrderMapper.selectList(new LambdaQueryWrapper<TpOrder>()
                    .eq(TpOrder::getActiveFlag, 1));
            for (TpOrder row : rows) slots.putIfAbsent(row.getPositionId(), new Slot(row));
            loaded = true;
            tableMissing = false;
            return true;
        } catch (Exception e) {
            if (noteMissingTable(e)) return true;
            log.warn("[TpMaker] Loading active rows failed: {}", e.getMessage());
            return false;
        }
    }

    boolean tableUnavailable() {
        return tableMissing && now() < tableRetryAt;
    }

    /** 没执行 V57：功能整体视为关闭，记一次 WARN，过一会儿再试 */
    boolean noteMissingTable(Exception e) {
        if (!(e instanceof org.springframework.jdbc.BadSqlGrammarException)) return false;
        String message = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
        if (!message.contains("_tp_") && !message.contains("strategy_tp")) return false;
        if (!tableMissing) log.warn("[TpMaker] 表不存在（未执行 V57），止盈挂单功能关闭");
        tableMissing = true;
        tableRetryAt = now() + TABLE_RETRY_MS;
        return true;
    }

    // ─── 查询 ─────────────────────────────────────────────

    public boolean isBooking(Long positionId) {
        Slot slot = slots.get(positionId);
        return slot != null && slot.booking;
    }

    /** 同一个 key 只有第一次返回 true */
    boolean firstTime(String key) {
        return alerted.add(key);
    }

    /** 这张平仓单对应的方向上是否还有没结清的挂单 */
    boolean hasUnsettled(Order order) {
        return slotFor(order) != null;
    }

    private Slot slotFor(Order order) {
        for (Slot slot : slots.values()) {
            TpOrder row = slot.row;
            if (row.getSide() == order.getSide() && row.getSymbol().equals(order.getSymbol())
                    && row.getAccountId().equals(order.getAccountId())
                    && row.getStrategyId().equals(order.getStrategyId())) {
                return slot;
            }
        }
        return null;
    }

    /**
     * 挂单刚核实有效且与持仓一致时返回 true，市价止盈让位给它。只看内存。
     */
    public boolean covers(Position position) {
        Slot slot = slots.get(position.getId());
        if (slot == null || tradingConfig.current().tpMakerLiveKnownOff(properties.isTpMakerLiveEnabled())) {
            return false;
        }
        TpOrder row = slot.row;
        if (row.getState() != State.RESTING || !slot.verified || slot.step == null
                || now() - slot.verifiedAt > COVER_FRESH_MS) {
            return false;
        }
        if (!matches(position, row, slot.step, slot.tick)) return false;
        Long logged = coverLogged.get(position.getId());
        if (logged == null || now() - logged > 60_000) {
            coverLogged.put(position.getId(), now());
            log.info("[TpMaker] Spot reached take profit, waiting for resting order: position={} price={}",
                    position.getId(), row.getPrice());
            nudge();
        }
        return true;
    }

    static boolean matches(Position position, TpOrder row, BigDecimal step, BigDecimal tick) {
        BigDecimal price = makerPrice(position, tick);
        return price != null && price.compareTo(row.getPrice()) == 0
                && floor(position.getQuantity(), step)
                .compareTo(row.getQuantity().subtract(row.getBookedQty())) == 0;
    }

    /** 止盈价换算到合约口径（开仓价 × 同样的比例），卖单向上、买单向下对齐 tick */
    static BigDecimal makerPrice(Position position, BigDecimal tick) {
        BigDecimal takeProfit = position.getTakeProfit();
        BigDecimal base = position.triggerBasePrice();
        if (takeProfit == null || takeProfit.signum() <= 0 || base == null || base.signum() <= 0
                || position.getEntryPrice() == null || tick == null || tick.signum() <= 0) {
            return null;
        }
        BigDecimal raw = takeProfit.multiply(position.getEntryPrice()).divide(base, 10, RoundingMode.HALF_UP);
        RoundingMode mode = position.getSide() == PositionSide.SHORT ? RoundingMode.DOWN : RoundingMode.CEILING;
        return raw.divide(tick, 0, mode).multiply(tick);
    }

    static BigDecimal floor(BigDecimal quantity, BigDecimal step) {
        return quantity.divide(step, 0, RoundingMode.DOWN).multiply(step);
    }

    // ─── 行状态 ───────────────────────────────────────────

    private static LambdaUpdateWrapper<TpOrder> active(TpOrder row) {
        return new LambdaUpdateWrapper<TpOrder>()
                .eq(TpOrder::getId, row.getId())
                .eq(TpOrder::getActiveFlag, 1)
                .set(TpOrder::getUpdateTime, LocalDateTime.now(ZoneOffset.UTC));
    }

    /** 按原状态做条件更新 */
    boolean transition(Slot slot, State to, State... from) {
        int rows = tpOrderMapper.update(null, active(slot.row)
                .in(TpOrder::getState, (Object[]) from)
                .set(TpOrder::getState, to));
        refresh(slot);
        return rows > 0;
    }

    void refresh(Slot slot) {
        TpOrder fresh = tpOrderMapper.selectById(slot.row.getId());
        if (fresh != null) slot.row = fresh;
        if (fresh == null || fresh.getActiveFlag() == null) slots.remove(slot.row.getPositionId(), slot);
    }

    void finish(Slot slot, State state, String exchangeStatus, String message) {
        tpOrderMapper.update(null, active(slot.row)
                .set(TpOrder::getState, state)
                .set(TpOrder::getActiveFlag, null)
                .set(TpOrder::getExchangeStatus, exchangeStatus)
                .set(TpOrder::getMessage, message));
        // 上面写库失败会抛异常，内存行保留
        refresh(slot);
    }

    void reject(TpOrder row, String reason) {
        Reject last = rejects.get(row.getPositionId());
        boolean same = last != null && last.price().compareTo(row.getPrice()) == 0
                && last.quantity().compareTo(row.getQuantity()) == 0;
        int count = same ? last.count() + 1 : 1;
        long wait = count <= REJECT_BACKOFF_MS.length ? REJECT_BACKOFF_MS[count - 1] : 0;
        rejects.put(row.getPositionId(), new Reject(count, now() + wait, row.getPrice(), row.getQuantity()));
        log.warn("[TpMaker] Order {} rejected ({}): {}", row.getClientOrderId(), count, reason);
        if (count > REJECT_BACKOFF_MS.length) {
            alertOnce("stopped:" + row.getPositionId(), "TP_STOPPED", row,
                    "止盈挂单连续 " + count + " 次未挂上，已停止重试，改由市价止盈。原因: " + reason);
        }
    }

    boolean blockedByRejects(Long positionId, BigDecimal price, BigDecimal quantity) {
        Reject last = rejects.get(positionId);
        if (last == null || last.price().compareTo(price) != 0 || last.quantity().compareTo(quantity) != 0) {
            return false;
        }
        return last.count() > REJECT_BACKOFF_MS.length || now() < last.nextAt();
    }

    /** 查单答复“订单不存在” */
    void notFound(Slot slot) {
        TpOrder row = slot.row;
        if (row.getBookedQty().signum() > 0) {
            suspect(slot, "已有成交入账但交易所查不到订单");
            return;
        }
        long age = Duration.between(row.getCreateTime(), LocalDateTime.now(ZoneOffset.UTC)).toMillis();
        if (age > NOT_FOUND_AFTER_MS && ++slot.notFound >= 2) {
            finish(slot, State.DONE, null, "交易所不存在该订单，未成交");
        }
    }

    private void suspect(Slot slot, String reason) {
        transition(slot, State.UNKNOWN, State.PLACING, State.RESTING, State.CANCELING, State.UNKNOWN);
        alertOnce("suspect:" + slot.row.getId(), "TP_ABNORMAL", slot.row, reason + "，请在币安核对");
    }

    /**
     * 按交易所返回的订单状态更新挂单行。
     *
     * @param guard 在持仓锁内执行入账；拿不到锁返回 false
     */
    Outcome apply(Slot slot, JSONObject remote, Predicate<Runnable> guard) {
        slot.notFound = 0;
        TpOrder row = slot.row;
        String status = remote.getString("status");
        BigDecimal executed = remote.getBigDecimal("executedQty");
        if (executed == null) executed = BigDecimal.ZERO;
        String exchangeOrderId = remote.getString("orderId");
        if (exchangeOrderId != null && row.getExchangeOrderId() == null) {
            tpOrderMapper.update(null, new LambdaUpdateWrapper<TpOrder>()
                    .eq(TpOrder::getId, row.getId())
                    .set(TpOrder::getExchangeOrderId, exchangeOrderId));
            row.setExchangeOrderId(exchangeOrderId);
        }
        if (executed.compareTo(row.getBookedQty()) < 0) {
            suspect(slot, "交易所累计成交小于已入账数量");
            return Outcome.SUSPECT;
        }
        if (executed.compareTo(row.getBookedQty()) > 0) {
            slot.booking = true;
            try {
                if (!guard.test(() -> {
                    TpOrderBooker.Booked booked = booker.book(row.getId(), remote);
                    if (booked != null) effects.add(booked);
                })) {
                    return Outcome.PENDING;
                }
            } finally {
                slot.booking = false;
            }
            refresh(slot);
        }
        if (TERMINAL.contains(status)) {
            boolean unrequested = executed.signum() == 0 && slot.row.getState() != State.CANCELING;
            finish(slot, unrequested ? State.REJECTED : State.DONE, status, null);
            if (unrequested) reject(row, "交易所状态 " + status);
            return Outcome.TERMINAL;
        }
        if ("NEW".equals(status) || "PARTIALLY_FILLED".equals(status)) {
            if (slot.row.getState() != State.CANCELING) {
                if (slot.row.getState() != State.RESTING) transition(slot, State.RESTING, State.PLACING, State.UNKNOWN);
                if (slot.row.getState() == State.RESTING) {
                    slot.verified = true;
                    slot.verifiedAt = now();
                }
            }
        }
        return Outcome.WORKING;
    }

    // ─── 撤单 ─────────────────────────────────────────────

    /**
     * 撤掉并结清一张挂单，撤单结果不明时按订单号查一次。调用方应持有挂单锁。
     *
     * @param deadline  System.nanoTime() 截止点
     * @param requestMs 单个请求的上限
     */
    void cancel(Slot slot, long deadline, long requestMs, Predicate<Runnable> guard) {
        slot.verified = false;
        try {
            transition(slot, State.CANCELING, State.PLACING, State.RESTING, State.UNKNOWN);
        } catch (Exception e) {
            log.warn("[TpMaker] Marking {} canceling failed: {}", slot.row.getClientOrderId(), e.getMessage());
        }
        if (slots.get(slot.row.getPositionId()) != slot) return;
        TpOrder row = slot.row;
        String[] credentials = accountService.getDecryptedCredentials(row.getAccountId());
        JSONObject remote = null;
        long left = Math.min(requestMs, millisUntil(deadline));
        if (left > 0) {
            try {
                remote = client.cancelOrderByClientId(credentials[0], credentials[1], row.getSymbol(),
                        row.getClientOrderId(), MarketType.USDM, left);
            } catch (Exception e) {
                log.warn("[TpMaker] Cancel of {} failed: {}", row.getClientOrderId(), e.getMessage());
            }
        }
        left = Math.min(requestMs, millisUntil(deadline));
        if (remote == null && left > 0) {
            try {
                remote = client.findOrderByClientId(credentials[0], credentials[1], row.getSymbol(),
                        row.getClientOrderId(), MarketType.USDM, left);
                if (remote == null) notFound(slot);
            } catch (Exception e) {
                log.warn("[TpMaker] Lookup of {} failed: {}", row.getClientOrderId(), e.getMessage());
            }
        }
        if (remote != null) apply(slot, remote, guard);
    }

    private static long millisUntil(long deadline) {
        return Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
    }

    /**
     * 平仓前撤掉该持仓的挂单（调用方已持有持仓锁）。永不抛异常；网络与等锁合计不超过 1.5 秒。
     * 没有活动行时不做任何数据库写入和网络请求。
     */
    public Release release(Position position) {
        Long positionId = position.getId();
        try {
            if (!ensureLoaded()) return Release.UNRESOLVED;
            Slot slot = slots.get(positionId);
            if (slot == null) return Release.CLEAR;
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RELEASE_BUDGET_MS);
            releasedAt.put(positionId, now());
            ReentrantLock lock = tpLock(positionId);
            boolean locked = false;
            try {
                locked = lock.tryLock(RELEASE_LOCK_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            try {
                cancel(slot, deadline, RELEASE_REQUEST_MS, action -> {
                    action.run();
                    return true;
                });
            } finally {
                if (locked) lock.unlock();
            }
        } catch (Exception e) {
            log.warn("[TpMaker] Release of position {} failed: {}", positionId, e.getMessage(), e);
        }
        try {
            refreshPosition(position);
        } catch (Exception e) {
            log.warn("[TpMaker] Reloading position {} failed: {}", positionId, e.getMessage());
        }
        Slot left = slots.get(positionId);
        if (left == null) return Release.CLEAR;
        alertOnce("cancel:" + left.row.getId(), "TP_CANCEL_PENDING", left.row,
                "撤销止盈挂单的结果未确认，仍继续发市价平仓单");
        return Release.UNRESOLVED;
    }

    /** 挂单成交改变了持仓时，让调用方手里的对象跟上（否则止损熔断会用旧浮亏判断） */
    private void refreshPosition(Position position) {
        Position fresh = positionMapper.selectById(position.getId());
        if (fresh == null) return;
        position.setQuantity(fresh.getQuantity());
        position.setRealizedPnl(fresh.getRealizedPnl());
        if (fresh.getStatus() != PositionStatus.OPEN) {
            position.setStatus(fresh.getStatus());
            position.setUnrealizedPnl(BigDecimal.ZERO);
        }
    }

    /** 市价平仓单因为挂单已全部成交而没下成 */
    void syncIfFilledByTp(Position position, Order close) {
        if (close.getStatus() == OrderStatus.REJECTED && FILLED_BY_TP.equals(close.getErrorMsg())) {
            refreshPosition(position);
        }
    }

    // ─── 告警 ─────────────────────────────────────────────

    void alertOnce(String key, String stage, TpOrder row, String message) {
        if (!alerted.add(key)) return;
        Order order = new Order();
        order.setStrategyId(row.getStrategyId());
        order.setAccountId(row.getAccountId());
        order.setExchange("binance");
        order.setSymbol(row.getSymbol());
        order.setSide(row.getSide());
        order.setOrderType(OrderType.LIMIT);
        order.setQuantity(row.getQuantity());
        order.setPrice(row.getPrice());
        order.setTradeMode(ExecutionMode.LIVE);
        order.setMarketType(MarketType.USDM);
        order.setClientOrderId(row.getClientOrderId());
        notifier.notifyCloseFailureAsync(order, stage, message + "（" + row.getSymbol()
                + "，订单号 " + row.getClientOrderId() + "）");
    }
}
