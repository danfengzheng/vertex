package com.vertex.service.order.service.impl;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.client.BinanceFuturesClient;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.notify.CompositeTradeNotifier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Set;

/**
 * 合约实盘平仓单的提交与对账。
 * <p>
 * 只依据<b>这张订单自身</b>在交易所的状态判断成败，不看账户净仓位：
 * 同一账户可能有多个策略持有同一交易对，净仓位无法说明某张平仓单是否成交。
 * </p>
 * 处理后订单状态的含义：
 * <ul>
 *   <li>FILLED：订单已终结且有成交，filledQuantity 为真实成交量（可能小于委托量）</li>
 *   <li>REJECTED：确认没有成交，可以重新下单</li>
 *   <li>SUBMITTED：结果未知或仍在成交，<b>不得</b>再次下单，等待 {@link #reconcile}</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FuturesCloseService {

    private static final int MAX_ATTEMPTS = 3;
    /** 下单结果不明时，每次查单前的等待（毫秒） */
    private static final long[] CONFIRM_DELAYS_MS = {500, 1000, 2000, 2500};
    /** 距发出请求超过此时间仍查不到，才认定订单不存在。须大于 recvWindow（默认 5s），之后交易所会拒绝迟到的请求 */
    private static final long NOT_FOUND_AFTER_MS = 5500;
    /** 币安错误码中不能说明订单被拒绝的部分（超时、断连、未知状态、过载） */
    private static final Set<String> AMBIGUOUS_CODES = Set.of("-1000", "-1001", "-1006", "-1007", "-1008");
    static final Set<String> TERMINAL =
            Set.of("FILLED", "CANCELED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED");

    private final BinanceFuturesClient client;
    private final PositionMapper positionMapper;
    private final CompositeTradeNotifier notifier;
    /** 合约实盘止盈挂单（可选）。只在该方向有没结清的挂单时改变行为 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TpMakerService tpMaker;

    enum Lookup { FINAL, NOT_FOUND, UNRESOLVED }

    /** 提交平仓单，确认没有成交时才重试 */
    public void execute(Order order, String apiKey, String apiSecret) {
        execute(order, apiKey, apiSecret, false);
    }

    /**
     * @param quiet true 时不发告警：TARGET 平仓的后续重试由调用方按固定间隔去重告警，避免刷屏
     */
    void execute(Order order, String apiKey, String apiSecret, boolean quiet) {
        String firstError = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            String error = null;
            long startedAt = System.nanoTime();
            try {
                log.info("[Close] Placing order {} attempt {}/{}: {} {} qty={}", order.getClientOrderId(),
                        attempt, MAX_ATTEMPTS, order.getSide(), order.getSymbol(), order.getQuantity());
                JSONObject result = client.placeOrder(apiKey, apiSecret, order.getSymbol(),
                        order.getSide().name(), order.getOrderType().name(), order.getQuantity(),
                        order.getPrice(), true, order.getMarketType(), order.getClientOrderId());
                if (applyIfTerminal(order, result)) {
                    reportFinal(order, firstError, quiet);
                    return;
                }
            } catch (Exception e) {
                error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                log.warn("[Close] Order {} attempt {}/{} threw: {}",
                        order.getClientOrderId(), attempt, MAX_ATTEMPTS, error);
                if (firstError == null) {
                    firstError = error;
                    alert(quiet, order, "ATTEMPT_FAILED",
                            "第 1 次平仓请求异常，正在按订单号核实结果。错误: " + error);
                }
            }

            Lookup lookup;
            try {
                if (isDefinitiveRejection(error)) {
                    lookup = Lookup.NOT_FOUND;
                    if (attempt > 1) sleep(CONFIRM_DELAYS_MS[1]);
                } else {
                    lookup = confirm(order, apiKey, apiSecret, (System.nanoTime() - startedAt) / 1_000_000);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                lookup = Lookup.UNRESOLVED;
            }
            if (lookup == Lookup.FINAL) {
                reportFinal(order, firstError, quiet);
                return;
            }
            if (lookup == Lookup.UNRESOLVED) {
                order.setStatus(OrderStatus.SUBMITTED);
                order.setErrorMsg("平仓结果待确认");
                alert(quiet, order, "FINAL_GIVEUP",
                        "平仓单结果暂时无法确认，为避免重复平仓不再自动下单，系统会继续查单。请在币安核对 "
                                + order.getSymbol() + "，订单号 " + order.getClientOrderId());
                return;
            }

            if (tpMaker != null && tpMaker.hasUnsettled(order)) {
                if (!prepareTpRetry(order, error, apiKey, apiSecret)) return;
                // 挂单仍未结清时不能按“外部平仓”记账，否则挂单成交的部分会记两次
                if (tpMaker.hasUnsettled(order)) continue;
            }

            // 确认订单没有进入交易所。可能是仓位已在交易所侧消失（手动平仓 / 强平）
            if (markIfClosedExternally(order, apiKey, apiSecret)) {
                alert(quiet, order, "RECONCILED",
                        "交易所已无该方向仓位（可能已手动平仓或强平），本地持仓同步关闭，盈亏按标记价估算");
                return;
            }
        }
        order.setStatus(OrderStatus.REJECTED);
        order.setErrorMsg(firstError);
        alert(quiet, order, "FINAL_GIVEUP",
                "重试 " + MAX_ATTEMPTS + " 次均未成交，请立即在币安手动处理 " + order.getSymbol()
                        + "。首次错误: " + firstError);
    }

    /**
     * 市价单没下成且有止盈挂单：再撤一次并结清，按剩余数量重试。
     *
     * @return false 表示不应再下单（order 已置为 REJECTED）
     */
    private boolean prepareTpRetry(Order order, String error, String apiKey, String apiSecret) {
        Position local = openPositionOf(order);
        if (local == null) return true;
        tpMaker.release(local);
        local = openPositionOf(order);
        if (local == null) {
            order.setStatus(OrderStatus.REJECTED);
            order.setErrorMsg(TpMakerService.FILLED_BY_TP);
            return false;
        }
        if (error == null || !error.startsWith("[-2022]")) return true;
        if (tpMaker.firstTime("retry:" + local.getId())) {
            notifier.notifyCloseFailureAsync(order, "TP_REDUCE_ONLY_RETRY",
                    "市价平仓被只减仓限制拒绝，已再次撤销止盈挂单并按剩余数量重试 " + order.getSymbol());
        }
        try {
            BigDecimal quantity = order.getQuantity().min(local.getQuantity())
                    .min(remotePosition(order, apiKey, apiSecret).quantity());
            if (quantity.signum() > 0) {
                order.setQuantity(quantity);
            } else if (tpMaker.hasUnsettled(order)) {
                order.setStatus(OrderStatus.REJECTED);
                order.setErrorMsg("止盈挂单结果待确认");
                return false;
            }
        } catch (Exception e) {
            log.warn("[Close] Cannot verify remote position for {}: {}", order.getSymbol(), e.getMessage());
        }
        return true;
    }

    private Position openPositionOf(Order order) {
        return positionMapper.selectOne(new LambdaQueryWrapper<Position>()
                .eq(Position::getStrategyId, order.getStrategyId())
                .eq(Position::getAccountId, order.getAccountId())
                .eq(Position::getSymbol, order.getSymbol())
                .eq(Position::getSide, closedSide(order))
                .eq(Position::getStatus, PositionStatus.OPEN)
                .last("LIMIT 1"));
    }

    /**
     * 对结果未知的平仓单查单一次，仅修改内存中的 order，由调用方落库。
     *
     * @return true 表示已得到最终结果（FILLED / REJECTED）
     */
    public boolean reconcile(Order order, String apiKey, String apiSecret) {
        JSONObject remote = client.findOrderByClientId(apiKey, apiSecret, order.getSymbol(),
                order.getClientOrderId(), order.getMarketType());
        if (remote == null) {
            order.setStatus(OrderStatus.REJECTED);
            order.setErrorMsg("交易所不存在该订单，未成交");
            return true;
        }
        return applyIfTerminal(order, remote);
    }

    private void alert(boolean quiet, Order order, String stage, String message) {
        if (!quiet) notifier.notifyCloseFailureAsync(order, stage, message);
    }

    private void reportFinal(Order order, String firstError, boolean quiet) {
        if (order.getStatus() == OrderStatus.REJECTED) {
            alert(quiet, order, "FINAL_GIVEUP",
                    "平仓单未成交: " + order.getErrorMsg() + "，请在币安核对 " + order.getSymbol());
        } else if (order.getFilledQuantity().compareTo(order.getQuantity()) < 0) {
            log.warn("[Close] Order {} filled {} of {}", order.getClientOrderId(),
                    order.getFilledQuantity(), order.getQuantity());
        }
        if (firstError != null && order.getStatus() == OrderStatus.FILLED) {
            alert(quiet, order, "RECONCILED",
                    "已确认平仓单成交 " + order.getFilledQuantity() + "。首次错误: " + firstError);
        }
    }

    /** 交易所明确拒单（错误信息形如 "[-2022] ..."），订单一定没有成交 */
    static boolean isDefinitiveRejection(String error) {
        if (error == null || !error.startsWith("[-")) return false;
        int end = error.indexOf(']');
        return end > 0 && !AMBIGUOUS_CODES.contains(error.substring(1, end));
    }

    /** 测试中覆盖以跳过等待 */
    void sleep(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }

    Lookup confirm(Order order, String apiKey, String apiSecret, long elapsedMs)
            throws InterruptedException {
        int notFound = 0;
        for (long delay : CONFIRM_DELAYS_MS) {
            sleep(delay);
            elapsedMs += delay;
            try {
                JSONObject remote = client.findOrderByClientId(apiKey, apiSecret, order.getSymbol(),
                        order.getClientOrderId(), order.getMarketType());
                if (remote == null) {
                    if (++notFound >= 2 && elapsedMs > NOT_FOUND_AFTER_MS) return Lookup.NOT_FOUND;
                    continue;
                }
                if (applyIfTerminal(order, remote)) return Lookup.FINAL;
            } catch (Exception e) {
                log.warn("[Close] Lookup of order {} failed: {}", order.getClientOrderId(), e.getMessage());
            }
            notFound = 0;
        }
        return Lookup.UNRESOLVED;
    }

    /** 订单已终结则写入最终状态与成交；仍在成交返回 false */
    boolean applyIfTerminal(Order order, JSONObject remote) {
        if (remote.getString("orderId") != null) {
            order.setExchangeOrderId(remote.getString("orderId"));
        }
        String status = remote.getString("status");
        if (!TERMINAL.contains(status)) return false;

        BigDecimal executed = remote.getBigDecimal("executedQty");
        if (executed == null || executed.signum() <= 0) {
            order.setStatus(OrderStatus.REJECTED);
            order.setErrorMsg("Exchange status: " + status);
            return true;
        }
        BigDecimal price = remote.getBigDecimal("avgPrice");
        if (price == null || price.signum() <= 0) {
            BigDecimal quote = remote.getBigDecimal("cumQuote");
            price = quote != null && quote.signum() > 0
                    ? quote.divide(executed, 10, RoundingMode.HALF_UP) : markPrice(order);
        }
        if (price == null) return false; // 有成交但取不到价格，留待下次对账
        // 全平单完全成交但数量略小：交易所按步长截断了本地数量。按全部平掉记账，
        // 否则会留下低于步长、永远无法平掉的残余持仓。
        // 减仓单（partial_close=1，含分阶段止盈）不是全平，必须按交易所真实成交量入账。
        // 挂单未结清时交易所可能把超量单缩量成交，只能按实际成交量记
        boolean fullClose = order.isReduceOnly() && !order.isPartialClose() && "FILLED".equals(status)
                && (tpMaker == null || !tpMaker.hasUnsettled(order));
        order.setStatus(OrderStatus.FILLED);
        order.setFilledQuantity(fullClose ? order.getQuantity() : executed);
        order.setFilledPrice(price);
        order.setFee(BigDecimal.ZERO); // 真实手续费由结算时查成交明细写入
        order.setErrorMsg(null);
        return true;
    }

    /**
     * 平仓单未成交，且交易所已无该方向仓位时，同步关闭本地持仓。
     * 其他策略在同账户同交易对还有实盘持仓时不处理：单向模式下多空会互相抵消，
     * 净仓位为 0 不代表这笔持仓已平。
     */
    private boolean markIfClosedExternally(Order order, String apiKey, String apiSecret) {
        try {
            RemotePosition remote = remotePosition(order, apiKey, apiSecret);
            if (remote.quantity().signum() > 0) return false;
            PositionSide closedSide = closedSide(order);
            LambdaQueryWrapper<Position> othersQuery = new LambdaQueryWrapper<Position>()
                    .eq(Position::getAccountId, order.getAccountId())
                    .eq(Position::getSymbol, order.getSymbol())
                    .eq(Position::getStatus, PositionStatus.OPEN)
                    .eq(Position::getTradeMode, ExecutionMode.LIVE);
            if (remote.hedge()) {
                // 双向持仓：只有同方向的其他实盘持仓才妨碍判断（反方向互不影响）
                othersQuery.eq(Position::getSide, closedSide)
                        .and(w -> w.ne(Position::getStrategyId, order.getStrategyId())
                                .or().isNull(Position::getStrategyId));
            } else {
                // 单向（BOTH）：逻辑不变（反方向持仓会互相抵消，净仓位为 0 不代表这笔已平）
                othersQuery.and(w -> w.ne(Position::getStrategyId, order.getStrategyId())
                        .or().isNull(Position::getStrategyId)
                        .or().ne(Position::getSide, closedSide));
            }
            Long others = positionMapper.selectCount(othersQuery);
            if (others != null && others > 0) {
                log.warn("[Close] No remote {} for {} but {} other live positions exist, not closing locally",
                        closedSide, order.getSymbol(), others);
                return false;
            }
            BigDecimal price = markPrice(order);
            if (price == null) return false;
            order.setStatus(OrderStatus.FILLED);
            order.setFilledQuantity(externallyClosedQuantity(order));
            order.setFilledPrice(price);
            order.setErrorMsg("交易所已无仓位，本地同步关闭");
            return true;
        } catch (Exception e) {
            log.warn("[Close] Cannot verify remote position for {}: {}", order.getSymbol(), e.getMessage());
            return false;
        }
    }

    /** TARGET 减仓单发现交易所已无仓位时，本地整笔持仓都已不存在，不能只按减仓量入账 */
    private BigDecimal externallyClosedQuantity(Order order) {
        if (!order.isPartialClose() || order.getClientOrderId() == null
                || !order.getClientOrderId().startsWith(LiveTargetRebalanceTransaction.ORDER_ID_PREFIX)) {
            return order.getQuantity();
        }
        Position local = positionMapper.selectOne(new LambdaQueryWrapper<Position>()
                .eq(Position::getStrategyId, order.getStrategyId())
                .eq(Position::getAccountId, order.getAccountId())
                .eq(Position::getSymbol, order.getSymbol())
                .eq(Position::getSide, closedSide(order))
                .eq(Position::getStatus, PositionStatus.OPEN)
                .last("LIMIT 1"));
        return local == null ? order.getQuantity() : local.getQuantity().max(order.getQuantity());
    }

    private static PositionSide closedSide(Order order) {
        return order.getSide() == OrderSide.SELL ? PositionSide.LONG : PositionSide.SHORT;
    }

    /** 交易所上被平方向的仓位数量 + 是否为双向持仓模式（兼容单向 BOTH 与双向 LONG/SHORT） */
    private RemotePosition remotePosition(Order order, String apiKey, String apiSecret) {
        JSONArray positions = client.getPositionRisk(apiKey, apiSecret, order.getSymbol(), order.getMarketType());
        if (positions == null) throw new IllegalStateException("empty positionRisk response");
        String symbol = order.getSymbol().replace("-", "");
        boolean isLong = closedSide(order) == PositionSide.LONG;
        boolean hedge = false;
        BigDecimal total = BigDecimal.ZERO;
        for (int i = 0; i < positions.size(); i++) {
            JSONObject p = positions.getJSONObject(i);
            BigDecimal amt = p.getBigDecimal("positionAmt");
            if (amt == null || !symbol.equalsIgnoreCase(p.getString("symbol"))) continue;
            String side = p.getString("positionSide");
            if (side == null || "BOTH".equals(side)) {
                total = total.add((isLong ? amt : amt.negate()).max(BigDecimal.ZERO));
            } else {
                hedge = true;
                if (closedSide(order).name().equals(side)) {
                    total = total.add(amt.abs());
                }
            }
        }
        return new RemotePosition(total, hedge);
    }

    private record RemotePosition(BigDecimal quantity, boolean hedge) {}

    private BigDecimal markPrice(Order order) {
        try {
            JSONObject mark = client.getMarkPrice(order.getSymbol(), order.getMarketType());
            BigDecimal p = mark == null ? null : mark.getBigDecimal("markPrice");
            return p != null && p.signum() > 0 ? p : null;
        } catch (Exception e) {
            log.warn("[Close] fetch mark price for {} failed: {}", order.getSymbol(), e.getMessage());
            return null;
        }
    }
}
