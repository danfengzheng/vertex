package com.vertex.service.order.task;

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
 * 行情推送驱动的实时止损。
 * <p>
 * 行情线程只把推送合并进 {@link #pending}，由止损专用线程取出检查；即使该线程正忙于平仓，
 * 期间的最高/最低价也会保留到下一次检查。
 * </p>
 * <p>
 * 交易所约 2 秒推一次 K 线，两次推送之间的插针不会体现在最新价上，但会抬高（压低）K 线的
 * high（low）。因此与上一次推送比较：high 变大，说明新高出现在这段时间内。
 * 只有持仓和止损价在这段时间开始前就已生效，才用这个极值判断，
 * 避免用开仓前或止损移动前的价格误触发；否则只看最新价。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "vertex.trading", name = "enabled", havingValue = "true")
public class RealtimeStopLossMonitor {

    private final PositionManagementService positionManagementService;
    private final StopLossChecker stopLossChecker;
    private final TradingProperties tradingProperties;

    /** 某根 K 线上一次推送时的状态 */
    private record Bar(long openTime, BigDecimal high, BigDecimal low, long receivedAt) {}

    /** 尚未检查的行情：price 为最新价，high / low 为 since 之后出现的极值 */
    private record Tick(BigDecimal price, BigDecimal high, BigDecimal low, long since) {
        Tick merge(Tick newer) {
            return new Tick(newer.price, high.max(newer.high), low.min(newer.low), Math.min(since, newer.since));
        }
    }

    /** 持仓当前的止损价，以及首次观察到它生效的时间 */
    private record Armed(BigDecimal stopLoss, BigDecimal superTrendStopLoss, long since) {
        boolean sameStops(Position p) {
            return same(stopLoss, p.getStopLoss()) && same(superTrendStopLoss, p.getSuperTrendStopLoss());
        }

        private static boolean same(BigDecimal a, BigDecimal b) {
            return a == null ? b == null : b != null && a.compareTo(b) == 0;
        }
    }

    private final Map<String, Bar> bars = new ConcurrentHashMap<>();
    private final Map<String, Tick> pending = new ConcurrentHashMap<>();
    /** 仅止损专用线程访问 */
    private final Map<Long, Armed> armed = new HashMap<>();

    /** 在行情 IO 线程上执行：只做内存合并，且不向行情链路抛异常 */
    @EventListener
    public void onPriceTick(PriceTickEvent event) {
        if (!tradingProperties.isRealtimeStopEnabled()) return;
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
        if (pending.isEmpty()) return;
        // 先查库再取行情：查库失败时行情仍保留，下一轮继续检查
        process(positionManagementService.findAllOpenPositions(), System.nanoTime());
    }

    void process(List<Position> openPositions, long loadedAt) {
        Set<Long> openIds = openPositions.stream().map(Position::getId).collect(Collectors.toSet());
        armed.keySet().retainAll(openIds);

        Map<String, Tick> ticks = new HashMap<>();
        for (String k : pending.keySet()) {
            Tick t = pending.remove(k);
            if (t != null) ticks.put(k, t);
        }

        for (Position position : openPositions) {
            Armed a = armed.get(position.getId());
            if (a == null || !a.sameStops(position)) {
                a = new Armed(position.getStopLoss(), position.getSuperTrendStopLoss(), loadedAt);
                armed.put(position.getId(), a);
            }
            Tick tick = ticks.get(key(position.getExchange(), position.getSymbol()));
            if (tick == null) continue;

            BigDecimal worst = tick.price();
            if (tick.since() - a.since() >= 0) {
                worst = position.getSide() == PositionSide.SHORT ? tick.high() : tick.low();
            }
            // 与轮询一致：盘中平仓需要启动策略冷静期
            PositionManagementService.markMidBarClose();
            try {
                stopLossChecker.checkStops(position, tick.price(), worst);
            } catch (Exception e) {
                log.error("[Realtime SL] Error checking position {}: {}", position.getId(), e.getMessage(), e);
            } finally {
                PositionManagementService.clearMidBarCloseMark();
            }
        }
    }

    private static String key(String exchange, String symbol) {
        return exchange + ":" + symbol;
    }
}
