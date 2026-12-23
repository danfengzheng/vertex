package com.vertex.service.strategy.target;

import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * 4h 通道档位计算（无状态、纯计算，回测与实盘共用）。
 * <p>
 * 每个周期 N 的状态 p 从 0 开始，从第 N 根（下标 N，即已有 N 根历史）起逐根更新，
 * “前”均不含当前这根：
 * <ol>
 *   <li>收盘 &gt; 前 N 根最高价 → p = 1</li>
 *   <li>否则收盘 &lt; 前 N 根最低价 → p = -1</li>
 *   <li>否则若 p = 1 且收盘 &lt; 前 N/2 根最低价，或 p = -1 且收盘 &gt; 前 N/2 根最高价 → p = 0</li>
 *   <li>否则 p 不变</li>
 * </ol>
 * 目标档数 = max(0, 所有周期 p 之和)，偏空档位会抵消其他档位的 +1。
 * 比较全部为严格大于、小于。
 * </p>
 * <p>
 * 预热判据：每个周期必须在窗口内至少出现过一次“收盘突破前 N 根最高/最低价”
 * （状态变为 1 或 -1），此后状态只依赖窗口内已出现的数据、与更早历史无关，才视为确定。
 * {@link #calculate(List)} 用于实盘/取最新档位：只取最近 1000 根（输入至少 700 根），
 * 要求四个周期在窗口内都已确定，且不存在缺口、重复、乱序、未收盘 K 线，否则返回无效及原因。
 * {@link #calculateSeries(List)} 用于回测：从入参第一根开始增量计算所有 bar 的档数，
 * 返回全部周期首次确定的下标；使用单调队列维护滑动窗口，复杂度 O(n × 周期数)。
 * </p>
 */
public final class ChannelTargetCalculator {

    public static final int[] DEFAULT_PERIODS = {30, 60, 120, 240};
    /** 计算窗口最大长度 */
    public static final int WINDOW_SIZE = 1000;
    /** 计算窗口最少长度，低于该值返回数据不足 */
    public static final int MIN_WINDOW = 700;
    public static final long H4_MILLIS = KLineInterval.H4.getMillis();

    private ChannelTargetCalculator() {
    }

    /** 最新档位计算结果；valid=false 时 target 无意义，调用方必须检查 valid 并取 reason */
    public record Result(boolean valid, int target, String reason) {
        public static Result valid(int target) {
            return new Result(true, target, null);
        }

        public static Result invalid(String reason) {
            return new Result(false, -1, reason);
        }
    }

    /**
     * 整段序列计算结果；无效时不返回档数（targets 为 null），避免把无效误当作 0 档。
     * determinedFrom 为所有周期都已确定的起始下标：每个周期在序列内至少出现过一次
     * “收盘突破前 N 根最高/最低价”（状态变为 1 或 -1），此后该周期状态与更早历史无关。
     */
    public record SeriesResult(boolean valid, int[] targets, int determinedFrom, String reason) {
        public static SeriesResult valid(int[] targets, int determinedFrom) {
            return new SeriesResult(true, targets, determinedFrom, null);
        }

        public static SeriesResult invalid(String reason) {
            return new SeriesResult(false, null, -1, reason);
        }
    }

    /**
     * 用默认周期 30/60/120/240 计算最近档位（最近 1000 根窗口，至少 700 根）。
     */
    public static Result calculate(List<KLine> klines) {
        return calculate(klines, DEFAULT_PERIODS);
    }

    /**
     * 用指定周期计算最近档位（最近 1000 根窗口，至少 700 根）。
     */
    public static Result calculate(List<KLine> klines, int... periods) {
        String periodError = validatePeriods(periods);
        if (periodError != null) return Result.invalid(periodError);
        if (klines == null || klines.isEmpty()) {
            return Result.invalid("K线为空");
        }
        if (klines.size() < MIN_WINDOW) {
            return Result.invalid("4h K线不足 " + MIN_WINDOW + " 根，实际 " + klines.size() + " 根");
        }
        int from = Math.max(0, klines.size() - WINDOW_SIZE);
        List<KLine> window = klines.subList(from, klines.size());
        String error = validateSeries(window);
        if (error != null) return Result.invalid(error);
        Computation computation = computeSeries(window, periods);
        if (computation.determinedFrom() < 0) {
            return Result.invalid(undeterminedReason(periods, computation.firstDetermined()));
        }
        int[] targets = computation.targets();
        return Result.valid(targets[targets.length - 1]);
    }

    /**
     * 默认周期下计算整段 4h K 线的逐根档数。
     */
    public static SeriesResult calculateSeries(List<KLine> klines) {
        return calculateSeries(klines, DEFAULT_PERIODS);
    }

    /**
     * 计算整段 4h K 线的逐根档数（从第一根开始 p=0 增量推进）。
     * 会校验所有输入 K 线为升序、无缺口、无重复、已收盘且价格完整。
     */
    public static SeriesResult calculateSeries(List<KLine> klines, int... periods) {
        String periodError = validatePeriods(periods);
        if (periodError != null) return SeriesResult.invalid(periodError);
        if (klines == null || klines.isEmpty()) {
            return SeriesResult.invalid("K线为空");
        }
        String error = validateSeries(klines);
        if (error != null) return SeriesResult.invalid(error);
        Computation computation = computeSeries(klines, periods);
        if (computation.determinedFrom() < 0) {
            return SeriesResult.invalid(undeterminedReason(periods, computation.firstDetermined()));
        }
        return SeriesResult.valid(computation.targets(), computation.determinedFrom());
    }

    private static String validatePeriods(int[] periods) {
        if (periods == null || periods.length == 0) return "档位周期不能为空";
        for (int p : periods) {
            if (p < 2) return "档位周期无效: " + p;
        }
        return null;
    }

    private static String validateSeries(List<KLine> bars) {
        Long previousTime = null;
        for (int i = 0; i < bars.size(); i++) {
            KLine k = bars.get(i);
            if (k == null) return "第 " + (i + 1) + " 根 K 线为空";
            Long openTime = k.getOpenTime();
            if (openTime == null) return "第 " + (i + 1) + " 根 K 线缺少开盘时间";
            if (k.getInterval() != null && k.getInterval() != KLineInterval.H4) {
                return "第 " + (i + 1) + " 根 K 线周期不是 4h: " + k.getInterval().getCode();
            }
            if (k.getOpen() == null || k.getHigh() == null || k.getLow() == null || k.getClose() == null) {
                return "第 " + (i + 1) + " 根 K 线价格为空";
            }
            // 历史 K 线 closed 为 null 时按项目约定视为已收盘，只拒绝明确未收盘
            if (Boolean.FALSE.equals(k.getClosed())) {
                return "第 " + (i + 1) + " 根 K 线未收盘，openTime=" + openTime;
            }
            if (k.getHigh().compareTo(k.getLow()) < 0) {
                return "第 " + (i + 1) + " 根 K 线最高价低于最低价";
            }
            if (previousTime != null) {
                long diff = openTime - previousTime;
                if (diff == 0) {
                    return "存在重复 K 线，openTime=" + openTime;
                }
                if (diff < 0) {
                    return "K 线乱序，openTime=" + openTime;
                }
                if (diff != H4_MILLIS) {
                    return "K 线存在缺口，openTime=" + openTime + "，间隔=" + diff + "ms";
                }
            }
            previousTime = openTime;
        }
        return null;
    }

    private record Computation(int[] targets, int determinedFrom, int[] firstDetermined) {
    }

    private static Computation computeSeries(List<KLine> bars, int[] periods) {
        int n = bars.size();
        BigDecimal[] highs = new BigDecimal[n];
        BigDecimal[] lows = new BigDecimal[n];
        BigDecimal[] closes = new BigDecimal[n];
        for (int i = 0; i < n; i++) {
            KLine k = bars.get(i);
            highs[i] = k.getHigh();
            lows[i] = k.getLow();
            closes[i] = k.getClose();
        }

        int periodCount = periods.length;
        PeriodState[] states = new PeriodState[periodCount];
        for (int p = 0; p < periodCount; p++) {
            states[p] = new PeriodState(periods[p]);
        }
        int[] targets = new int[n];
        int[] firstDetermined = new int[periodCount];
        java.util.Arrays.fill(firstDetermined, -1);

        for (int i = 0; i < n; i++) {
            BigDecimal close = closes[i];
            int sum = 0;
            for (int p = 0; p < periodCount; p++) {
                PeriodState s = states[p];
                int period = s.period;
                int half = period / 2;

                // 移除窗口之外的旧下标，保留 [i-period, i-1] / [i-half, i-1]
                prune(s.maxHighN, i - period);
                prune(s.minLowN, i - period);
                prune(s.maxHighHalf, i - half);
                prune(s.minLowHalf, i - half);

                if (i >= period) {
                    BigDecimal prevHigh = highs[s.maxHighN.peekFirst()];
                    BigDecimal prevLow = lows[s.minLowN.peekFirst()];
                    if (close.compareTo(prevHigh) > 0) {
                        s.state = 1;
                        if (firstDetermined[p] < 0) firstDetermined[p] = i;
                    } else if (close.compareTo(prevLow) < 0) {
                        s.state = -1;
                        if (firstDetermined[p] < 0) firstDetermined[p] = i;
                    } else {
                        BigDecimal halfLow = lows[s.minLowHalf.peekFirst()];
                        BigDecimal halfHigh = highs[s.maxHighHalf.peekFirst()];
                        if (s.state == 1 && close.compareTo(halfLow) < 0) {
                            s.state = 0;
                        } else if (s.state == -1 && close.compareTo(halfHigh) > 0) {
                            s.state = 0;
                        }
                    }
                }
                sum += s.state;

                // 当前这根加入单调队列，供后续 K 线使用（不含当前自身）
                BigDecimal high = highs[i];
                BigDecimal low = lows[i];
                pushMax(s.maxHighN, i, highs, high);
                pushMin(s.minLowN, i, lows, low);
                pushMax(s.maxHighHalf, i, highs, high);
                pushMin(s.minLowHalf, i, lows, low);
            }
            targets[i] = Math.max(0, sum);
        }
        int determinedFrom = 0;
        for (int first : firstDetermined) {
            if (first < 0) {
                determinedFrom = -1;
                break;
            }
            if (first > determinedFrom) determinedFrom = first;
        }
        return new Computation(targets, determinedFrom, firstDetermined);
    }

    private static String undeterminedReason(int[] periods, int[] firstDetermined) {
        StringBuilder sb = new StringBuilder("档位状态未确定：");
        for (int p = 0; p < periods.length; p++) {
            if (firstDetermined[p] < 0) {
                if (sb.length() > "档位状态未确定：".length()) sb.append("、");
                sb.append("周期 ").append(periods[p])
                        .append(" 在窗口内未出现收盘突破前 N 根最高/最低价");
            }
        }
        return sb.toString();
    }

    private static void prune(Deque<Integer> deque, int minIndex) {
        while (!deque.isEmpty() && deque.peekFirst() < minIndex) {
            deque.pollFirst();
        }
    }

    private static void pushMax(Deque<Integer> deque, int index, BigDecimal[] values, BigDecimal value) {
        while (!deque.isEmpty() && values[deque.peekLast()].compareTo(value) <= 0) {
            deque.pollLast();
        }
        deque.addLast(index);
    }

    private static void pushMin(Deque<Integer> deque, int index, BigDecimal[] values, BigDecimal value) {
        while (!deque.isEmpty() && values[deque.peekLast()].compareTo(value) >= 0) {
            deque.pollLast();
        }
        deque.addLast(index);
    }

    private static final class PeriodState {
        final int period;
        int state;
        final Deque<Integer> maxHighN = new ArrayDeque<>();
        final Deque<Integer> minLowN = new ArrayDeque<>();
        final Deque<Integer> maxHighHalf = new ArrayDeque<>();
        final Deque<Integer> minLowHalf = new ArrayDeque<>();

        PeriodState(int period) {
            this.period = period;
        }
    }
}
