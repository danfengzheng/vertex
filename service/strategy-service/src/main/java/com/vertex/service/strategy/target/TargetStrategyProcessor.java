package com.vertex.service.strategy.target;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.vertex.api.trading.ITradeExecutionListener;
import com.vertex.api.trading.TargetBarLevel;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.strategy.TargetState;
import com.vertex.service.quote.source.rest.KLineRestClient;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.mapper.TargetStateRefMapper;
import com.vertex.service.strategy.target.ChannelTargetCalculator.SeriesResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * TARGET（4h 通道档位）策略的计算与分发。
 * <p>
 * 每次处理一个策略：
 * </p>
 * <ol>
 *   <li>读取 {@code stg_target_state.last_bar_time}（由订单服务维护），判断哪些 K 线还没处理。</li>
 *   <li>有未处理的 K 线时，先用 REST 更新最近 3 根已收盘的 4h K 线
 *       （本地 4h K 线由成交流聚合，断线后最高/最低价可能不准，收盘后现有代码不会用 REST 校正）；
 *       REST 失败则用本地数据并告警。</li>
 *   <li>取最近 1000 根已收盘的 4h K 线，用 {@link ChannelTargetCalculator#calculateSeries} 计算每根的档数。
 *       K 线无效（缺口、重复、乱序、未收盘）或档位未确定时不调仓，保留 last_bar_time 等下次重试，并告警。</li>
 *   <li>把未处理各根的 K 线时间和档数按时间升序交给订单服务（{@link ITradeExecutionListener#onTargetLevels}）。
 *       订单服务处理成功才推进 last_bar_time；没成功时下次会原样再提交。</li>
 * </ol>
 * <p>
 * 触发方式：4h K 线收盘事件（{@code StrategyEngineService}）、每分钟补偿任务
 * （{@link TargetStrategyTask}）、启动后补跑（{@code StrategyStartupRecovery}）。
 * 同一策略的处理串行执行，并发触发时后到的直接跳过。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TargetStrategyProcessor {

    private static final long H4 = KLineInterval.H4.getMillis();
    /** 最近一根应已收盘的 4h K 线收盘超过这个时间仍未入库时告警 */
    static final long MISSING_BAR_ALERT_MS = 5 * 60_000L;
    /** K 线已提交给订单服务、但收盘超过这个时间仍未处理完成时告警（订单侧一直失败） */
    static final long PENDING_ALERT_MS = 10 * 60_000L;
    /** 计算前用 REST 更新的最近已收盘 4h K 线数量 */
    static final int REST_REFRESH_BARS = 3;

    private final KLineStore klineStore;
    private final List<KLineRestClient> restClients;
    private final TargetStateRefMapper targetStateRefMapper;
    private final StrategyMapper strategyMapper;
    private final TargetAlerts alerts;

    /** 交易执行监听器（可选依赖，交易模块未启用时为 null：只告警数据问题，不调仓） */
    @Autowired(required = false)
    private ITradeExecutionListener tradeExecutionListener;

    private final ConcurrentHashMap<Long, ReentrantLock> runLocks = new ConcurrentHashMap<>();

    /** 处理所有已启用的 TARGET 策略（补偿任务和启动补跑用） */
    public void processAllEnabled() {
        List<Strategy> strategies = strategyMapper.selectList(new LambdaQueryWrapper<Strategy>()
                .eq(Strategy::getStrategyType, StrategyType.TARGET)
                .eq(Strategy::getEnabled, 1)
                .eq(Strategy::getDeleted, 0));
        for (Strategy strategy : strategies) {
            try {
                process(strategy);
            } catch (Exception e) {
                log.error("[Target] 策略 [{}] 处理失败: {}", strategy.getName(), e.getMessage(), e);
            }
        }
    }

    public void process(Strategy strategy) {
        process(strategy, System.currentTimeMillis());
    }

    /**
     * 处理一个策略。
     *
     * @param now 当前时间（毫秒）。K 线是否已收盘、最近一根应已收盘的 K 线都以此为基准；
     *            回放历史时传入历史时间
     */
    public void process(Strategy strategy, long now) {
        if (strategy == null || strategy.getId() == null
                || !StrategyType.isTarget(strategy.getStrategyType())) {
            return;
        }
        ReentrantLock lock = runLocks.computeIfAbsent(strategy.getId(), id -> new ReentrantLock(true));
        if (!lock.tryLock()) {
            log.debug("[Target] 策略 [{}] 正在处理中，跳过本次触发", strategy.getName());
            return;
        }
        try {
            processInternal(strategy, now);
        } finally {
            lock.unlock();
        }
    }

    private void processInternal(Strategy strategy, long now) {
        Long strategyId = strategy.getId();
        String name = strategy.getName();
        String exchange = strategy.getExchange();
        String symbol = strategy.getSymbol();
        // 最近一根应已收盘的 4h K 线（UTC 对齐）
        long expectedLatestOpen = Math.floorDiv(now, H4) * H4 - H4;

        TargetState state = targetStateRefMapper.selectById(strategyId);
        Long lastBarTime = state == null ? null : state.getLastBarTime();

        KLine latestClosed = latestClosedBar(exchange, symbol, now);
        boolean missing = latestClosed == null || latestClosed.getOpenTime() < expectedLatestOpen;
        if (missing && now - (expectedLatestOpen + H4) > MISSING_BAR_ALERT_MS) {
            // 最近一根应已收盘的 K 线收盘超过 5 分钟仍未入库（收盘刷新丢失）：先用 REST 补回，补不上再告警
            String refillError = refreshLatestClosedBars(strategy, expectedLatestOpen, now);
            KLine refilled = latestClosedBar(exchange, symbol, now);
            if (refilled != null && refilled.getOpenTime() >= expectedLatestOpen) {
                latestClosed = refilled;
                missing = false;
                log.info("[Target] 策略 [{}] 最近一根已收盘的 4h K 线 {} 未入库，已用 REST 补回",
                        name, expectedLatestOpen);
            } else {
                alerts.alert(strategyId, name, TargetAlerts.BAR_MISSING,
                        "最近一根应已收盘的 4h K 线（开盘时间 " + expectedLatestOpen
                                + "）收盘超过 5 分钟仍未入库，无法计算档位"
                                + (refillError == null ? "，REST 也没有返回这根 K 线" : "，REST 补取失败: " + refillError));
            }
        }
        if (!missing) {
            alerts.clear(strategyId, TargetAlerts.BAR_MISSING);
        }
        if (latestClosed == null) {
            return;
        }
        if (lastBarTime != null && latestClosed.getOpenTime() <= lastBarTime) {
            // 最新一根已收盘 K 线已经处理过
            alerts.clear(strategyId, TargetAlerts.REBALANCE_PENDING);
            return;
        }

        // 用 REST 更新最近 3 根已收盘的 4h K 线；失败则继续用本地数据
        String refreshError = refreshLatestClosedBars(strategy, expectedLatestOpen, now);
        if (refreshError != null) {
            alerts.alert(strategyId, name, TargetAlerts.REST_REFRESH_FAILED,
                    "REST 更新最近 " + REST_REFRESH_BARS + " 根已收盘 4h K 线失败，改用本地数据: " + refreshError);
        } else {
            alerts.clear(strategyId, TargetAlerts.REST_REFRESH_FAILED);
        }

        List<KLine> bars = loadClosedBars(exchange, symbol, now);
        if (bars.size() < ChannelTargetCalculator.MIN_WINDOW) {
            alerts.alert(strategyId, name, TargetAlerts.INSUFFICIENT_DATA,
                    "已收盘 4h K 线不足 " + ChannelTargetCalculator.MIN_WINDOW + " 根（实际 " + bars.size()
                            + " 根），不调仓");
            return;
        }
        SeriesResult series = ChannelTargetCalculator.calculateSeries(bars);
        if (!series.valid()) {
            // 不调仓，last_bar_time 不变，下次重试
            alerts.alert(strategyId, name, TargetAlerts.INVALID_KLINE, "4h K 线无效，不调仓: " + series.reason());
            return;
        }
        int[] targets = series.targets();
        int determinedFrom = series.determinedFrom();

        // 未处理的 K 线：开盘时间在 last_bar_time 之后。从未处理过时只处理最新一根，不重放历史。
        List<TargetBarLevel> levels = new ArrayList<>();
        int skipped = 0;
        for (int i = 0; i < bars.size(); i++) {
            long openTime = bars.get(i).getOpenTime();
            if (openTime <= (lastBarTime == null ? Long.MIN_VALUE : lastBarTime)) {
                continue;
            }
            if (lastBarTime == null && i != bars.size() - 1) {
                continue;
            }
            if (i < determinedFrom) {
                // 落在计算窗口内档位还未确定的位置，无法知道当时的档数；跳过（锁定状态只会保持，不会误解锁）
                skipped++;
                continue;
            }
            levels.add(new TargetBarLevel(openTime, targets[i]));
        }
        if (skipped > 0) {
            alerts.alert(strategyId, name, TargetAlerts.UNDETERMINED_SKIPPED,
                    "有 " + skipped + " 根未处理的 4h K 线超出可计算范围（档位未确定），已跳过");
        } else {
            alerts.clear(strategyId, TargetAlerts.UNDETERMINED_SKIPPED);
        }
        if (levels.isEmpty()) {
            return;
        }
        alerts.clear(strategyId, TargetAlerts.INSUFFICIENT_DATA);
        alerts.clear(strategyId, TargetAlerts.INVALID_KLINE);

        if (tradeExecutionListener == null
                || strategy.getAutoTrade() == null || strategy.getAutoTrade() != 1) {
            // 交易模块未启用或未开启自动交易：只保证数据和告警正常，不调仓，也不推进 last_bar_time
            log.debug("[Target] 策略 [{}] 未开启自动交易或交易模块未启用，不调仓", name);
            return;
        }

        tradeExecutionListener.onTargetLevels(strategy, levels);
        log.info("[Target] 策略 [{}] 提交 {} 根未处理的 4h K 线给订单服务: {}", name, levels.size(), levels);

        // onTargetLevels 是同步调用，返回后看订单服务是否推进了 last_bar_time
        TargetState after = targetStateRefMapper.selectById(strategyId);
        Long processed = after == null ? null : after.getLastBarTime();
        long latestOpen = levels.get(levels.size() - 1).barTime();
        if (processed != null && processed >= latestOpen) {
            alerts.clear(strategyId, TargetAlerts.REBALANCE_PENDING);
        } else if (now - (latestOpen + H4) > PENDING_ALERT_MS) {
            alerts.alert(strategyId, name, TargetAlerts.REBALANCE_PENDING,
                    "K 线 " + latestOpen + " 的档位已提交，但收盘超过 " + (PENDING_ALERT_MS / 60_000)
                            + " 分钟仍未调仓完成，订单服务会继续重试");
        }
    }

    // ─── 数据读取 ───────────────────────────────────────────────

    /** 最新一根已收盘的 4h K 线（存储里最新的一根可能还没收盘，所以多取一根） */
    private KLine latestClosedBar(String exchange, String symbol, long now) {
        List<KLine> latest = klineStore.query(exchange, symbol, KLineInterval.H4, null, null, 2, false);
        if (latest == null) {
            return null;
        }
        for (KLine k : latest) {
            if (k != null && isClosed(k, now)) {
                return k;
            }
        }
        return null;
    }

    /** 最近 WINDOW_SIZE 根已收盘的 4h K 线，升序 */
    private List<KLine> loadClosedBars(String exchange, String symbol, long now) {
        List<KLine> latest = klineStore.query(exchange, symbol, KLineInterval.H4,
                null, null, ChannelTargetCalculator.WINDOW_SIZE + 1, false);
        List<KLine> closed = new ArrayList<>();
        if (latest != null) {
            for (KLine k : latest) {
                if (k != null && isClosed(k, now)) {
                    closed.add(k);
                    if (closed.size() == ChannelTargetCalculator.WINDOW_SIZE) {
                        break;
                    }
                }
            }
        }
        Collections.reverse(closed);
        return closed;
    }

    /** 历史 K 线 closed 为 null 时按项目约定视为已收盘，只拒绝明确未收盘或时间上还没走完的 */
    private static boolean isClosed(KLine k, long now) {
        return k.getOpenTime() != null && !Boolean.FALSE.equals(k.getClosed()) && k.getOpenTime() + H4 <= now;
    }

    /**
     * 用 REST 重新拉取最近 3 根已收盘的 4h K 线并覆盖本地数据。
     *
     * @return null 表示成功，否则为失败原因（此时继续使用本地数据）
     */
    private String refreshLatestClosedBars(Strategy strategy, long expectedLatestOpen, long now) {
        KLineRestClient client = restClients == null ? null : restClients.stream()
                .filter(c -> strategy.getExchange().equalsIgnoreCase(c.exchangeCode()))
                .findFirst()
                .orElse(null);
        if (client == null) {
            return "没有 " + strategy.getExchange() + " 的 REST 客户端";
        }
        List<KLine> fetched;
        try {
            // endTime 取当前未收盘 K 线开盘前一毫秒，只会取到已收盘的 K 线
            fetched = client.fetchKLines(strategy.getSymbol(), KLineInterval.H4,
                    null, expectedLatestOpen + H4 - 1, REST_REFRESH_BARS);
        } catch (Exception e) {
            return e.getMessage();
        }
        if (fetched == null || fetched.isEmpty()) {
            return "REST 没有返回 4h K 线";
        }
        List<KLine> usable = new ArrayList<>(fetched.size());
        for (KLine k : fetched) {
            if (isUsableRestBar(k, now)) {
                usable.add(k);
            }
        }
        if (usable.isEmpty()) {
            return "REST 返回的 " + fetched.size() + " 根 4h K 线都无效";
        }
        if (usable.size() < fetched.size()) {
            log.warn("[Target] 策略 [{}] REST 返回的 4h K 线中有 {} 根无效，已忽略",
                    strategy.getName(), fetched.size() - usable.size());
        }
        klineStore.saveBatch(usable);
        return null;
    }

    private static boolean isUsableRestBar(KLine k, long now) {
        if (k == null || k.getOpenTime() == null || k.getOpenTime() % H4 != 0) {
            return false;
        }
        if (!isClosed(k, now)) {
            return false;
        }
        return positive(k.getOpen()) && positive(k.getHigh()) && positive(k.getLow()) && positive(k.getClose())
                && k.getHigh().compareTo(k.getLow()) >= 0;
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }
}
