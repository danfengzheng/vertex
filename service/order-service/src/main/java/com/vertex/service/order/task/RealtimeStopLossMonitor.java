package com.vertex.service.order.task;

import com.vertex.api.config.TradingOverrides;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.trading.Position;
import com.vertex.model.entity.trading.PositionSide;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.service.impl.PositionManagementService;
import com.vertex.service.quote.event.PriceTickEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 行情推送驱动的实时止损止盈（止损优先）。
 * <p>
 * 行情线程只把推送合并进 {@link #pending}，由止损专用线程取出检查；即使该线程正忙于平仓，
 * 期间的最高/最低价也会保留到下一次检查。
 * </p>
 * <p>
 * 交易所约 2 秒推一次 K 线，两次推送之间的插针不会体现在最新价上，但会抬高（压低）K 线的
 * high（low）。因此与上一次推送比较：high 变大，说明新高出现在这段时间内。
 * 只有持仓和止损止盈价在这段时间开始前就已生效，才用这个极值判断，
 * 避免用开仓前或止损移动前的价格误触发；否则只看最新价。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "vertex.trading", name = "enabled", havingValue = "true")
public class RealtimeStopLossMonitor {

    /** 交易设置表的覆盖值；未部署时全部用 yaml */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.api.config.ITradingConfig tradingConfig = com.vertex.api.config.ITradingConfig.YAML_ONLY;

    private final PositionManagementService positionManagementService;
    private final StopLossChecker stopLossChecker;
    private final TakeProfitChecker takeProfitChecker;
    private final TradingProperties tradingProperties;

    /** 某根 K 线上一次推送时的状态 */
    private record Bar(long openTime, BigDecimal high, BigDecimal low, long receivedAt) {}

    /** 尚未检查的行情：price 为最新价，high / low 为 since 之后出现的极值 */
    private record Tick(BigDecimal price, BigDecimal high, BigDecimal low, long since) {
        Tick merge(Tick newer) {
            return new Tick(newer.price, high.max(newer.high), low.min(newer.low), Math.min(since, newer.since));
        }
    }

    /** 持仓当前的一组触发价，以及首次观察到它生效的时间 */
    private record Armed<T>(T levels, long since) {}

    private record Stops(BigDecimal stopLoss, BigDecimal superTrendStopLoss) {
        static Stops of(Position p) {
            return new Stops(normalize(p.getStopLoss()), normalize(p.getSuperTrendStopLoss()));
        }
    }

    private record Target(BigDecimal takeProfit, Integer stage) {
        static Target of(Position p) {
            return new Target(normalize(p.getTakeProfit()), p.getTakeProfitStage());
        }
    }

    /** 去掉末尾的 0，使数值相等的价格 equals 也相等 */
    private static BigDecimal normalize(BigDecimal v) {
        return v == null ? null : v.stripTrailingZeros();
    }

    private final Map<String, Bar> bars = new ConcurrentHashMap<>();
    private final Map<String, Tick> pending = new ConcurrentHashMap<>();
    /** 仅止损专用线程访问 */
    private final Map<Long, Armed<Stops>> armedStops = new HashMap<>();
    /** 仅止损专用线程访问；与止损分开记录，移动止损不影响止盈的极值判断 */
    private final Map<Long, Armed<Target>> armedTargets = new HashMap<>();

    /** 仅止损专用线程访问：上次处理时开关的变化计数 */
    private long seenEpoch;

    private boolean enabled(TradingOverrides settings) {
        return settings.realtimeStop(tradingProperties.isRealtimeStopEnabled());
    }

    /** 在行情 IO 线程上执行：只做内存合并，且不向行情链路抛异常 */
    @EventListener
    public void onPriceTick(PriceTickEvent event) {
        if (!enabled(tradingConfig.current())) {
            // 关闭期间的行情和 K 线高低点一律丢弃
            if (!bars.isEmpty()) bars.clear();
            if (!pending.isEmpty()) pending.clear();
            return;
        }
        try {
            accept(event, System.nanoTime());
        } catch (Exception e) {
            log.error("[Realtime SL] Failed to accept tick {}: {}", event, e.getMessage(), e);
        }
    }

    void accept(PriceTickEvent e, long now) {
        BigDecimal price = e.price();
        BigDecimal high = price;
        BigDecimal low = price;
        long since = now;

        KLineInterval interval = e.interval();
        if (interval != null) {
            BigDecimal barHigh = e.high() != null ? e.high() : price;
            BigDecimal barLow = e.low() != null ? e.low() : price;
            String barKey = key(e.exchange(), e.symbol()) + ":" + interval.getCode();
            // 同一 (symbol, interval) 的推送来自同一条连接，按序到达
            Bar prev = bars.get(barKey);
            if (prev != null && e.openTime() < prev.openTime()) {
                return; // 乱序的旧 K 线
            }
            bars.put(barKey, new Bar(e.openTime(), barHigh, barLow, now));
            if (prev != null) {
                boolean newBar = e.openTime() > prev.openTime();
                if (newBar || barHigh.compareTo(prev.high()) > 0) high = barHigh.max(price);
                if (newBar || barLow.compareTo(prev.low()) < 0) low = barLow.min(price);
                since = prev.receivedAt();
            }
        }
        pending.merge(key(e.exchange(), e.symbol()), new Tick(price, high, low, since), Tick::merge);
    }

    /** 检查积压的行情，由 {@link StopLossTakeProfitTask} 在止损专用线程上定时调用 */
    public void processPending() {
        TradingOverrides settings = tradingConfig.current();
        boolean enabled = enabled(settings);
        if (!enabled || settings.realtimeStopEpoch() != seenEpoch) {
            // 开关关闭或刚切换过：清掉积压行情和已武装状态，不用旧高低价触发
            seenEpoch = settings.realtimeStopEpoch();
            bars.clear();
            pending.clear();
            armedStops.clear();
            armedTargets.clear();
        }
        if (!enabled || pending.isEmpty()) return;
        // 先查库再取行情：查库失败时行情仍保留，下一轮继续检查
        process(positionManagementService.findAllOpenPositions(), System.nanoTime());
    }

    void process(List<Position> openPositions, long loadedAt) {
        Set<Long> openIds = openPositions.stream().map(Position::getId).collect(Collectors.toSet());
        armedStops.keySet().retainAll(openIds);
        armedTargets.keySet().retainAll(openIds);

        Map<String, Tick> ticks = new HashMap<>();
        for (String k : pending.keySet()) {
            Tick t = pending.remove(k);
            if (t != null) ticks.put(k, t);
        }

        for (Position position : openPositions) {
            long stopsSince = armedSince(armedStops, position.getId(), Stops.of(position), loadedAt);
            long targetSince = armedSince(armedTargets, position.getId(), Target.of(position), loadedAt);
            Tick tick = ticks.get(key(position.getExchange(), position.getSymbol()));
            if (tick == null) continue;

            boolean isShort = position.getSide() == PositionSide.SHORT;
            BigDecimal price = tick.price();
            BigDecimal worst = tick.since() - stopsSince < 0 ? price : isShort ? tick.high() : tick.low();
            BigDecimal best = tick.since() - targetSince < 0 ? price : isShort ? tick.low() : tick.high();
            try {
                if (!stopLossChecker.checkStops(position, price, worst)) {
                    takeProfitChecker.checkTakeProfit(position, price, best);
                }
            } catch (Exception e) {
                log.error("[Realtime SL] Error checking position {}: {}", position.getId(), e.getMessage(), e);
            }
        }
    }

    /** 触发价与上次相同则沿用原生效时间，否则从 loadedAt 起重新计时 */
    private static <T> long armedSince(Map<Long, Armed<T>> armed, Long positionId, T levels, long loadedAt) {
        Armed<T> a = armed.get(positionId);
        if (a == null || !a.levels().equals(levels)) {
            a = new Armed<>(levels, loadedAt);
            armed.put(positionId, a);
        }
        return a.since();
    }

    private static String key(String exchange, String symbol) {
        return exchange + ":" + symbol;
    }
}
