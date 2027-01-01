package com.vertex.service.strategy.backtest;

import com.vertex.common.core.GlobalError;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.strategy.BacktestConfigDTO;
import com.vertex.model.dto.strategy.CombinedBacktestConfigDTO;
import com.vertex.model.dto.strategy.TargetBacktestConfigDTO;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.vo.strategy.BacktestResultVO;
import com.vertex.model.vo.strategy.BacktestResultVO.EquityPoint;
import com.vertex.model.vo.strategy.BacktestResultVO.TradeRecord;
import com.vertex.model.vo.strategy.CombinedBacktestResultVO;
import com.vertex.model.vo.strategy.TargetBacktestResultVO;
import com.vertex.model.vo.strategy.TargetBacktestResultVO.RebalanceRecord;
import com.vertex.service.quote.service.QuoteBackfillService;
import com.vertex.service.quote.source.rest.BinanceFuturesHistoryClient;
import com.vertex.service.quote.store.KLineStore;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.target.ChannelTargetCalculator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

/**
 * 慢腿（4h 通道档位）回测与快慢两腿合并回测。
 * <p>
 * 逐 5 分钟推进（全部 UTC）：
 * 资金费（结算时刻等于该根开盘时间，恰逢调仓用调仓前数量）→ 快腿平仓 → 慢腿止损
 * （触发后锁定，直到 4h 档数归零解锁）→ 4h 最后一根 5m 收盘时按目标档数调仓 → 快腿开仓
 * → 日内低点/高点最差权益回撤 / 收盘价峰值更新。
 * 慢腿单独回测与合并回测共用同一个模拟核心（慢腿单独回测等价于没有快腿交易的合并回测）。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TargetBacktestService {

    static final BigDecimal AMOUNT_FACTOR = new BigDecimal("0.98");
    static final MathContext MC = MathContext.DECIMAL128;
    static final BigDecimal HUNDRED = new BigDecimal("100");
    static final BigDecimal FOUR = new BigDecimal("4");
    private static final long M5_MILLIS = KLineInterval.M5.getMillis();
    private static final long H4_MILLIS = KLineInterval.H4.getMillis();
    private static final long DAY_MILLIS = 86_400_000L;
    /** 5m 连续缺口最多允许补齐的根数（6 小时） */
    static final int MAX_GAP_BARS = 72;

    private final KLineStore klineStore;
    private final BacktestService backtestService;
    private final StrategyMapper strategyMapper;

    @Autowired(required = false)
    private BinanceFuturesHistoryClient futuresHistoryClient;

    /** 读 K 线前补齐缺口和过期未收盘的根；未注册时直接读库 */
    @Autowired(required = false)
    private QuoteBackfillService backfillService;

    private static final String BACKFILL_ADVICE = "。请到“数据源管理 → 历史补全”补全该时间段后重试";
    private static final DateTimeFormatter UTC_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private static String utc(long time) {
        return UTC_MINUTE.format(Instant.ofEpochMilli(time));
    }

    private static BizException badData(String message) {
        return new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA, message + BACKFILL_ADVICE);
    }

    private List<KLine> loadBars(String exchange, String symbol, KLineInterval interval, long from, long to) {
        return backfillService == null
                ? klineStore.query(exchange, symbol, interval, from, to, Integer.MAX_VALUE, true)
                : backfillService.queryRepairing(exchange, symbol, interval, from, to).bars();
    }

    // ─── 测试可直接调用的参数记录（包内可见） ─────────────────────────────

    record SlowParams(long startTime, long endTime, BigDecimal positionRatio, int leverage,
                      BigDecimal feeRate, BigDecimal slippageRate, BigDecimal stopLossRatio,
                      BigDecimal initialCapital) {
    }

    record CombinedParams(SlowParams slow, BigDecimal fastPositionRatio, int fastLeverage,
                          BigDecimal fastFeeRate, BigDecimal fastSlippageRate) {
    }

    private record MarketData(String exchange, String symbol, long startTime, long endTime,
                              KLine previousBar, List<KLine> bars,
                              NavigableMap<Long, Integer> targetsByCloseTime,
                              Map<Long, BigDecimal> futuresCloses,
                              NavigableMap<Long, BigDecimal> fundingRates,
                              String priceSource, int filledBars) {
    }

    record ValidatedM5(List<KLine> bars, int filledBars, Set<Long> filledOpenTimes) {
    }

    private record CoreResult(BigDecimal finalEquity, BigDecimal maxDrawdown,
                              List<RebalanceRecord> slowRecords, List<EquityPoint> daily,
                              BigDecimal slowFee, BigDecimal slowFunding, BigDecimal slowGross,
                              BigDecimal fastFee, BigDecimal fastFunding, BigDecimal fastGross,
                              int fastTradeCount, int slowRebalanceCount, int slowStopLossCount) {
    }

    // ─── 对外入口 ───────────────────────────────────────────────────────

    /**
     * 慢腿单独回测（不缓存）。
     */
    public TargetBacktestResultVO runTargetBacktest(TargetBacktestConfigDTO config) {
        String exchange = resolveExchange(config == null ? null : config.getExchange());
        SlowParams params = validateSlow(config, exchange);
        if (Boolean.TRUE.equals(config.getTpMaker())) {
            throw paramError("慢腿（TARGET 档位）回测不支持止盈挂单");
        }
        String symbol = config.getSymbol().trim();
        MarketData data = loadMarketData(exchange, symbol, params.startTime(), params.endTime());
        TargetBacktestResultVO result = simulateSlow(data.bars(), data.previousBar(),
                data.targetsByCloseTime(), data.futuresCloses(), data.fundingRates(),
                params, data.priceSource());
        result.setExchange(exchange);
        result.setSymbol(symbol);
        result.setFilledBars(data.filledBars());
        return result;
    }

    /**
     * 快慢两腿共用总权益的合并回测（不缓存）。
     */
    public CombinedBacktestResultVO runCombinedBacktest(CombinedBacktestConfigDTO config) {
        String exchange = resolveExchange(config == null ? null : config.getExchange());
        if (config == null) {
            throw paramError("配置不能为空");
        }
        String symbol = config.getSymbol() == null ? "" : config.getSymbol().trim();
        if (symbol.isEmpty()) throw paramError("交易对不能为空");
        Long startObj = config.getStartTime();
        Long endObj = config.getEndTime();
        if (startObj == null || endObj == null) throw paramError("起止时间不能为空");
        long startTime = startObj;
        long endTime = endObj;
        validateTimeRange(startTime, endTime);
        BigDecimal initialCapital = config.getInitialCapital() == null
                ? new BigDecimal("10000") : config.getInitialCapital();
        if (initialCapital.signum() <= 0) throw paramError("初始资金必须大于 0");
        BigDecimal slowPositionRatio = requirePositionRatio(config.getPositionRatio(), "慢腿仓位比例");
        Integer slowLeverageObj = config.getLeverage();
        if (slowLeverageObj == null || slowLeverageObj < 1) throw paramError("慢腿杠杆必须大于等于 1");
        int slowLeverage = slowLeverageObj;
        BigDecimal slowFee = defaultFee(config.getFeeRate());
        BigDecimal slowSlip = defaultSlippage(config.getSlippageRate());
        validateRate(slowFee, "慢腿手续费率");
        validateRate(slowSlip, "慢腿滑点");
        BigDecimal slowStop = normalizeStop(config.getStopLossRatio());
        if (config.getFastPositionRatio() != null) validateRate(config.getFastPositionRatio(), "快腿仓位比例");
        if (config.getFastFeeRate() != null) validateRate(config.getFastFeeRate(), "快腿手续费率");
        if (config.getFastSlippageRate() != null) validateRate(config.getFastSlippageRate(), "快腿滑点");

        Strategy strategy = strategyMapper.selectById(config.getStrategyId());
        if (strategy == null) {
            throw new BizException(GlobalError.STRATEGY_NOT_FOUND);
        }
        if (strategy.getExchange() == null || !strategy.getExchange().equalsIgnoreCase(exchange)) {
            throw paramError("快腿策略交易所与合并回测不一致");
        }
        if (strategy.getSymbol() == null || !strategy.getSymbol().equalsIgnoreCase(symbol)) {
            throw paramError("快腿策略交易对与合并回测不一致");
        }
        if (strategy.getInterval() != KLineInterval.M5) {
            throw paramError("合并回测仅支持 5 分钟快腿策略，当前周期=" + strategy.getInterval());
        }
        int fastLeverage = strategy.getLeverage() == null ? 1 : strategy.getLeverage();

        BacktestConfigDTO fastConfig = new BacktestConfigDTO();
        fastConfig.setStrategyId(config.getStrategyId());
        fastConfig.setStartTime(startTime);
        // 旧回测 query 的 endTime 含上界；这里统一为开区间 [start, end)
        fastConfig.setEndTime(endTime - 1);
        fastConfig.setInitialCapital(initialCapital);
        fastConfig.setPositionRatio(config.getFastPositionRatio());
        fastConfig.setFeeRate(config.getFastFeeRate());
        fastConfig.setSlippageRate(config.getFastSlippageRate());
        fastConfig.setTpMaker(config.getTpMaker());
        fastConfig.setMakerFeeRate(config.getMakerFeeRate());
        fastConfig.setEnableAiAnalysis(Boolean.FALSE);
        fastConfig.setForceRefresh(Boolean.TRUE);
        BacktestService.applyDefaults(fastConfig, strategy);
        BigDecimal fastPositionRatio = fastConfig.getPositionRatio();
        BigDecimal fastFeeRate = fastConfig.getFeeRate();
        BigDecimal fastSlippageRate = fastConfig.getSlippageRate();
        if (fastPositionRatio == null || fastFeeRate == null || fastSlippageRate == null) {
            throw paramError("快腿参数不完整");
        }
        validateRate(fastFeeRate, "快腿手续费率");
        validateRate(fastSlippageRate, "快腿滑点");

        List<TradeRecord> fastTrades = List.of();
        String fastSource = null;
        BacktestResultVO fastRun = null;
        if (fastPositionRatio.signum() == 0 && Boolean.TRUE.equals(config.getTpMaker())) {
            throw paramError("快腿仓位为 0，没有可按止盈挂单回测的交易");
        }
        if (fastPositionRatio.signum() > 0) {
            // 快腿仓位为 0 时不重放快腿，等价于只有慢腿；只有实际启用快腿时才校验其数据与来源
            // 无明显杠杆（<=1）的现货快腿来源为 SPOT，合并回测不支持
            if (fastLeverage <= 1) {
                throw paramError("合并回测不支持现货快腿（SPOT）");
            }
            if (hasStagedTakeProfit(strategy)) {
                throw paramError("合并回测暂不支持快腿分阶段止盈");
            }
            BacktestResultVO fastResult = backtestService.runBacktestUncached(fastConfig);
            fastRun = fastResult;
            if (fastResult.getTrades() != null) {
                for (TradeRecord t : fastResult.getTrades()) {
                    if (t.getExitReason() != null && t.getExitReason().startsWith("TAKE_PROFIT_")) {
                        throw paramError("合并回测暂不支持快腿分阶段止盈");
                    }
                }
            }
            fastSource = fastResult.getPriceSource();
            if (BacktestFuturesData.SOURCE_SPOT.equals(fastSource)) {
                throw paramError("合并回测不支持现货快腿（SPOT）");
            }
            fastTrades = fastResult.getTrades() == null ? List.of() : fastResult.getTrades();
        }

        SlowParams slowParams = new SlowParams(startTime, endTime, slowPositionRatio, slowLeverage,
                slowFee, slowSlip, slowStop, initialCapital);
        CombinedParams combinedParams = new CombinedParams(slowParams, fastPositionRatio, fastLeverage,
                fastFeeRate, fastSlippageRate);

        MarketData data = loadMarketData(exchange, symbol, startTime, endTime);
        String combinedSource;
        if (fastPositionRatio.signum() == 0) {
            combinedSource = data.priceSource();
        } else {
            combinedSource = BacktestFuturesData.SOURCE_FUTURES.equals(data.priceSource())
                    && BacktestFuturesData.SOURCE_FUTURES.equals(fastSource)
                    ? BacktestFuturesData.SOURCE_FUTURES
                    : BacktestFuturesData.SOURCE_SPOT_FALLBACK;
        }
        CombinedBacktestResultVO result = simulateCombined(data.bars(), data.previousBar(),
                data.targetsByCloseTime(), data.futuresCloses(), data.fundingRates(),
                fastTrades, combinedParams, combinedSource);
        result.setExchange(exchange);
        result.setSymbol(symbol);
        result.setStrategyId(strategy.getId());
        result.setStrategyName(strategy.getName());
        result.setFilledBars(data.filledBars());
        describeFastMaker(result, fastRun);
        return result;
    }

    static void describeFastMaker(CombinedBacktestResultVO result, BacktestResultVO fast) {
        if (fast == null) return;
        result.setTpMaker(fast.getTpMaker());
        result.setMakerFeeRate(fast.getMakerFeeRate());
        result.setTpMakerFills(fast.getTpMakerFills());
        result.setTpMakerNote(fast.getTpMakerNote());
    }

    // ─── 参数校验与数据加载 ──────────────────────────────────────────────

    private static String resolveExchange(String exchange) {
        return exchange == null || exchange.isBlank() ? "binance" : exchange.trim();
    }

    private SlowParams validateSlow(TargetBacktestConfigDTO config, String exchange) {
        if (config == null) throw paramError("配置不能为空");
        if (config.getSymbol() == null || config.getSymbol().isBlank()) throw paramError("交易对不能为空");
        if (config.getStartTime() == null || config.getEndTime() == null) throw paramError("起止时间不能为空");
        long start = config.getStartTime();
        long end = config.getEndTime();
        validateTimeRange(start, end);
        BigDecimal positionRatio = requirePositionRatio(config.getPositionRatio(), "仓位比例");
        Integer leverage = config.getLeverage();
        if (leverage == null || leverage < 1) throw paramError("杠杆必须大于等于 1");
        BigDecimal feeRate = defaultFee(config.getFeeRate());
        BigDecimal slippageRate = defaultSlippage(config.getSlippageRate());
        validateRate(feeRate, "手续费率");
        validateRate(slippageRate, "滑点");
        BigDecimal stop = normalizeStop(config.getStopLossRatio());
        BigDecimal initialCapital = config.getInitialCapital() == null
                ? new BigDecimal("10000") : config.getInitialCapital();
        if (initialCapital.signum() <= 0) throw paramError("初始资金必须大于 0");
        return new SlowParams(start, end, positionRatio, leverage, feeRate, slippageRate, stop, initialCapital);
    }

    private static void validateTimeRange(long start, long end) {
        if (end <= start) throw paramError("结束时间必须晚于开始时间");
        if (start % H4_MILLIS != 0) {
            throw paramError("开始时间必须对齐 4h（UTC），startTime=" + start);
        }
    }

    private static BigDecimal requirePositionRatio(BigDecimal value, String name) {
        if (value == null) throw paramError(name + "不能为空");
        validateRate(value, name);
        return value;
    }

    private static BigDecimal defaultFee(BigDecimal feeRate) {
        return feeRate == null ? new BigDecimal("0.0005") : feeRate;
    }

    private static BigDecimal defaultSlippage(BigDecimal slippageRate) {
        return slippageRate == null ? new BigDecimal("0.0002") : slippageRate;
    }

    private static BigDecimal normalizeStop(BigDecimal stopLossRatio) {
        BigDecimal stop = stopLossRatio == null ? BigDecimal.ZERO : stopLossRatio;
        if (stop.signum() < 0 || stop.compareTo(new BigDecimal("0.5")) > 0) {
            throw paramError("止损比例必须在 0～0.5 之间");
        }
        return stop;
    }

    /** 比例（0～1）统一校验 */
    private static void validateRate(BigDecimal rate, String name) {
        if (rate == null || rate.signum() < 0 || rate.compareTo(BigDecimal.ONE) > 0) {
            throw paramError(name + "必须在 0～1 之间");
        }
    }

    private static boolean hasStagedTakeProfit(Strategy strategy) {
        return strategy.getTakeProfitSize1() != null
                && strategy.getTakeProfitSize1().compareTo(BigDecimal.ZERO) > 0
                && strategy.getTakeProfitPct1() != null
                && strategy.getTakeProfitPct1().compareTo(BigDecimal.ZERO) > 0;
    }

    private static BizException paramError(String message) {
        return new BizException(GlobalError.PARAM_ERROR.getCode(), message);
    }

    private MarketData loadMarketData(String exchange, String symbol, long startTime, long endTime) {
        // 最后一根完整 5m K 线：closeTime <= endTime
        long lastCompleteOpen = Math.floorDiv(endTime, M5_MILLIS) * M5_MILLIS - M5_MILLIS;
        if (lastCompleteOpen < startTime) {
            throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA,
                    "回测区间内没有完整的 5m K线");
        }
        List<KLine> loadedM5 = loadBars(exchange, symbol, KLineInterval.M5,
                startTime - M5_MILLIS, lastCompleteOpen);
        if (loadedM5 == null || loadedM5.isEmpty()) {
            throw badData("未找到 5m K线数据：" + utc(startTime - M5_MILLIS) + " 至 " + utc(lastCompleteOpen));
        }
        Long firstRawOpen = loadedM5.get(0) == null ? null : loadedM5.get(0).getOpenTime();
        if (firstRawOpen == null || firstRawOpen != startTime - M5_MILLIS) {
            throw badData("回测预热不足：缺少起始时刻前一根 5m K线（" + utc(startTime - M5_MILLIS) + "）");
        }
        KLine lastRaw = loadedM5.get(loadedM5.size() - 1);
        Long lastRawOpen = lastRaw == null ? null : lastRaw.getOpenTime();
        if (lastRawOpen == null || lastRawOpen != lastCompleteOpen) {
            throw badData("5m K线未覆盖到结束时间，最后一根 " + (lastRawOpen == null ? "无" : utc(lastRawOpen))
                    + "，应到 " + utc(lastCompleteOpen));
        }
        ValidatedM5 validated = normalizeAndFillM5(loadedM5, exchange, symbol);
        if (validated.filledBars() > 0) {
            log.info("[TargetBacktest] filled {} missing 5m bars for {} {} ({}~{})",
                    validated.filledBars(), exchange, symbol, startTime, endTime);
        }
        List<KLine> allM5 = validated.bars();
        KLine previousBar = allM5.get(0);
        List<KLine> bars = allM5.subList(1, allM5.size());
        if (bars.isEmpty()) {
            throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA, "回测区间内没有 5m K线");
        }

        // 4h 现货 K 线：取最近 1000 根窗口 + 回测区间，按精确判据校验预热
        long h4From = Math.max(0L, startTime - (long) ChannelTargetCalculator.WINDOW_SIZE * H4_MILLIS);
        long h4QueryEnd = endTime - 1;
        List<KLine> rawH4 = loadBars(exchange, symbol, KLineInterval.H4, h4From, h4QueryEnd - H4_MILLIS + 1);
        List<KLine> h4Bars = new ArrayList<>();
        if (rawH4 != null) {
            for (KLine k : rawH4) {
                if (k == null || k.getOpenTime() == null) continue;
                // 只保留在 endTime 前已经收盘的 4h K 线，绝不使用未来 / 未收盘数据
                if (k.getOpenTime() < endTime && k.getOpenTime() + H4_MILLIS <= endTime) {
                    h4Bars.add(k);
                }
            }
        }
        if (h4Bars.isEmpty()) {
            throw badData("未找到 4h K线数据：" + utc(h4From) + " 至 " + utc(endTime));
        }
        requireCompleteH4(h4Bars);
        ChannelTargetCalculator.SeriesResult series = ChannelTargetCalculator.calculateSeries(h4Bars);
        if (!series.valid()) {
            throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA,
                    "4h K线无效: " + series.reason());
        }
        long startBarOpen = startTime - H4_MILLIS;
        int startIndex = -1;
        for (int i = 0; i < h4Bars.size(); i++) {
            if (h4Bars.get(i).getOpenTime() == startBarOpen) {
                startIndex = i;
                break;
            }
        }
        if (startIndex < 0) {
            throw badData("回测预热不足：缺少起始时刻对应收盘的 4h K线（" + utc(startBarOpen) + "）");
        }
        int determinedFrom = series.determinedFrom();
        if (determinedFrom < 0 || startIndex < determinedFrom) {
            throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA,
                    "4h档位状态未确定：起始对应 4h 根下标=" + startIndex
                            + "，所有周期首次确定于=" + (determinedFrom < 0 ? "从未" : determinedFrom));
        }
        int[] targets = series.targets();
        NavigableMap<Long, Integer> targetsByClose = new TreeMap<>();
        for (int i = 0; i < h4Bars.size(); i++) {
            targetsByClose.put(h4Bars.get(i).getOpenTime() + H4_MILLIS, targets[i]);
        }

        // 合约收盘价与资金费率：与 BacktestService.loadFuturesData 规则一致；
        // 补齐根可能没有合约价，忽略其缺失，沿用上一价差
        BacktestFuturesData.FuturesData futures = BacktestFuturesData.load(futuresHistoryClient, true,
                exchange, symbol, KLineInterval.M5, startTime - M5_MILLIS, allM5,
                validated.filledOpenTimes());
        return new MarketData(exchange, symbol, startTime, endTime, previousBar, bars,
                targetsByClose, futures.closes(), futures.funding(), futures.source(),
                validated.filledBars());
    }

    /** 计算器的报错只有下标和毫秒时间戳，缺口和未收盘在这里先给出看得懂的提示 */
    private static void requireCompleteH4(List<KLine> bars) {
        Long previous = null;
        for (KLine k : bars) {
            if (previous != null && k.getOpenTime() - previous > H4_MILLIS) {
                throw badData("4h K线缺失：" + utc(previous + H4_MILLIS) + " 起缺 "
                        + ((k.getOpenTime() - previous) / H4_MILLIS - 1) + " 根");
            }
            if (Boolean.FALSE.equals(k.getClosed())) {
                throw badData("4h K线未收盘：" + utc(k.getOpenTime()));
            }
            previous = k.getOpenTime();
        }
    }

    /**
     * 校验 5m K 线并补齐区间内部不超过 {@link #MAX_GAP_BARS} 根的缺口（用上一根收盘价，成交量 0）。
     * 起始前一根与最后一根缺失由调用方提前校验；重复、乱序、非 5m 对齐仍报错。
     */
    static ValidatedM5 normalizeAndFillM5(List<KLine> loadedM5, String exchange, String symbol) {
        List<KLine> normalized = new ArrayList<>(loadedM5.size());
        Set<Long> filledTimes = new HashSet<>();
        int filled = 0;
        Long prevTime = null;
        KLine prev = null;
        for (KLine k : loadedM5) {
            validateM5Bar(k);
            long openTime = k.getOpenTime();
            if (prevTime != null) {
                long diff = openTime - prevTime;
                if (diff == 0) {
                    throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA,
                            "5m K线重复，openTime=" + openTime);
                }
                if (diff < 0) {
                    throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA,
                            "5m K线乱序，openTime=" + openTime);
                }
                if (diff % M5_MILLIS != 0) {
                    throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA,
                            "5m K线时间未对齐，openTime=" + openTime + "，间隔=" + diff + "ms");
                }
                int missing = (int) (diff / M5_MILLIS - 1);
                if (missing > MAX_GAP_BARS) {
                    throw badData("5m K线缺口过大：" + utc(prevTime + M5_MILLIS) + " 起缺失 " + missing
                            + " 根，最多允许补齐 " + MAX_GAP_BARS + " 根");
                }
                if (missing > 0) {
                    BigDecimal price = prev.getClose();
                    for (int j = 1; j <= missing; j++) {
                        long fillTime = prevTime + j * M5_MILLIS;
                        normalized.add(KLine.builder()
                                .exchange(prev.getExchange() == null ? exchange : prev.getExchange())
                                .symbol(prev.getSymbol() == null ? symbol : prev.getSymbol())
                                .interval(KLineInterval.M5)
                                .openTime(fillTime).closeTime(fillTime + M5_MILLIS - 1)
                                .open(price).high(price).low(price).close(price)
                                .volume(BigDecimal.ZERO).closed(true)
                                .build());
                        filledTimes.add(fillTime);
                        filled++;
                    }
                }
            }
            normalized.add(k);
            prev = k;
            prevTime = openTime;
        }
        return new ValidatedM5(normalized, filled, filledTimes);
    }

    private static void validateM5Bar(KLine k) {
        if (k == null || k.getOpenTime() == null) {
            throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA, "5m K线为空");
        }
        if (k.getInterval() != null && k.getInterval() != KLineInterval.M5) {
            throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA,
                    "5m K线周期错误: " + k.getInterval());
        }
        // 历史 K 线 closed 为 null 时按项目约定视为已收盘，只拒绝明确未收盘
        if (Boolean.FALSE.equals(k.getClosed())) {
            throw badData("5m K线未收盘：" + utc(k.getOpenTime()));
        }
        if (k.getOpen() == null || k.getHigh() == null || k.getLow() == null || k.getClose() == null) {
            throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA,
                    "5m K线价格为空，openTime=" + k.getOpenTime());
        }
        if (k.getOpen().signum() <= 0 || k.getHigh().signum() <= 0
                || k.getLow().signum() <= 0 || k.getClose().signum() <= 0) {
            throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA,
                    "5m K线价格非正，openTime=" + k.getOpenTime());
        }
    }

    // ─── 公共模拟核心（慢腿单独回测 = 无快腿交易的合并回测） ────────────────

    /**
     * 慢腿单独模拟（包内可见，供单元测试直接构造数据验证）。
     */
    TargetBacktestResultVO simulateSlow(List<KLine> bars, KLine previousBar,
                                        NavigableMap<Long, Integer> targetsByCloseTime,
                                        Map<Long, BigDecimal> futuresCloses,
                                        NavigableMap<Long, BigDecimal> fundingRates,
                                        SlowParams p, String priceSource) {
        CombinedParams params = new CombinedParams(p, BigDecimal.ZERO, 1,
                BigDecimal.ZERO, BigDecimal.ZERO);
        CoreResult core = simulateCore(bars, previousBar, targetsByCloseTime, futuresCloses,
                fundingRates, List.of(), params);
        BigDecimal finalEquity = core.finalEquity();
        return TargetBacktestResultVO.builder()
                .startTime(p.startTime())
                .endTime(p.endTime())
                .initialCapital(scale2(p.initialCapital()))
                .finalCapital(scale2(finalEquity))
                .totalProfit(scale2(finalEquity.subtract(p.initialCapital())))
                .returnRate(scale2(percentChange(p.initialCapital(), finalEquity)))
                .maxDrawdown(scale2(core.maxDrawdown()))
                .annualizedReturn(annualized(p.initialCapital(), finalEquity, p.startTime(), p.endTime()))
                .rebalanceCount(core.slowRebalanceCount())
                .stopLossCount(core.slowStopLossCount())
                .totalFee(scale2(core.slowFee()))
                .totalFunding(scale2(core.slowFunding()))
                .priceSource(priceSource)
                .positionRatio(p.positionRatio())
                .leverage(p.leverage())
                .feeRate(p.feeRate())
                .slippageRate(p.slippageRate())
                .stopLossRatio(p.stopLossRatio())
                .filledBars(0)
                .rebalances(core.slowRecords())
                .dailyEquity(core.daily())
                .build();
    }

    /**
     * 合并回测模拟（包内可见，供单元测试直接构造数据验证）。
     */
    CombinedBacktestResultVO simulateCombined(List<KLine> bars, KLine previousBar,
                                              NavigableMap<Long, Integer> targetsByCloseTime,
                                              Map<Long, BigDecimal> futuresCloses,
                                              NavigableMap<Long, BigDecimal> fundingRates,
                                              List<TradeRecord> fastTrades,
                                              CombinedParams p, String priceSource) {
        CoreResult core = simulateCore(bars, previousBar, targetsByCloseTime, futuresCloses,
                fundingRates, fastTrades, p);
        SlowParams sp = p.slow();
        BigDecimal finalEquity = core.finalEquity();
        BigDecimal fastProfit = core.fastGross().subtract(core.fastFee()).subtract(core.fastFunding());
        BigDecimal slowProfit = core.slowGross().subtract(core.slowFee()).subtract(core.slowFunding());
        BigDecimal totalFee = core.fastFee().add(core.slowFee());
        BigDecimal totalFunding = core.fastFunding().add(core.slowFunding());
        return CombinedBacktestResultVO.builder()
                .startTime(sp.startTime())
                .endTime(sp.endTime())
                .initialCapital(scale2(sp.initialCapital()))
                .finalCapital(scale2(finalEquity))
                .totalProfit(scale2(finalEquity.subtract(sp.initialCapital())))
                .returnRate(scale2(percentChange(sp.initialCapital(), finalEquity)))
                .maxDrawdown(scale2(core.maxDrawdown()))
                .annualizedReturn(annualized(sp.initialCapital(), finalEquity, sp.startTime(), sp.endTime()))
                .totalFee(scale2(totalFee))
                .totalFunding(scale2(totalFunding))
                .fastProfit(scale2(fastProfit))
                .fastFee(scale2(core.fastFee()))
                .fastFunding(scale2(core.fastFunding()))
                .fastTradeCount(core.fastTradeCount())
                .slowProfit(scale2(slowProfit))
                .slowFee(scale2(core.slowFee()))
                .slowFunding(scale2(core.slowFunding()))
                .slowRebalanceCount(core.slowRebalanceCount())
                .slowStopLossCount(core.slowStopLossCount())
                .priceSource(priceSource)
                .filledBars(0)
                .fastPositionRatio(p.fastPositionRatio())
                .fastLeverage(p.fastLeverage())
                .fastFeeRate(p.fastFeeRate())
                .slowPositionRatio(sp.positionRatio())
                .slowLeverage(sp.leverage())
                .slowFeeRate(sp.feeRate())
                .slowStopLossRatio(sp.stopLossRatio())
                .slowRebalances(core.slowRecords())
                .dailyEquity(core.daily())
                .build();
    }

    private CoreResult simulateCore(List<KLine> bars, KLine previousBar,
                                    NavigableMap<Long, Integer> targetsByCloseTime,
                                    Map<Long, BigDecimal> futuresCloses,
                                    NavigableMap<Long, BigDecimal> fundingRates,
                                    List<TradeRecord> fastTrades,
                                    CombinedParams p) {
        if (bars == null || bars.isEmpty()) throw paramError("5m K线为空");
        if (previousBar == null) throw paramError("缺少起始时刻前一根 5m K线");
        SlowParams sp = p.slow();
        Integer startTarget = targetsByCloseTime.get(sp.startTime());
        if (startTarget == null) {
            throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA,
                    "缺少起始时刻对应的 4h 档数，startTime=" + sp.startTime());
        }

        // 快腿交易时间字段含义（已读 BacktestService）：
        // entryTime / exitTime 均为触发该笔交易的 5m K 线 openTime，实际成交发生在该根 K 线收盘；
        // 因此重放时在该根 K 线内按“资金费 → 快腿平仓 → 慢腿止损 → 慢腿调仓 → 快腿开仓”处理。
        Map<Long, List<TradeRecord>> entriesAt = new HashMap<>();
        Map<Long, List<TradeRecord>> exitsAt = new HashMap<>();
        if (fastTrades != null) {
            for (TradeRecord trade : fastTrades) {
                validateFastTrade(trade, sp.startTime(), sp.endTime());
                entriesAt.computeIfAbsent(trade.getEntryTime(), k -> new ArrayList<>()).add(trade);
                if (trade.getExitTime() > trade.getEntryTime()) {
                    exitsAt.computeIfAbsent(trade.getExitTime(), k -> new ArrayList<>()).add(trade);
                }
            }
        }

        BigDecimal sharedRealized = sp.initialCapital();
        SlowLeg slow = new SlowLeg(sp.feeRate(), sp.slippageRate(), sp.stopLossRatio());
        List<RebalanceRecord> slowRecords = new ArrayList<>();
        List<EquityPoint> daily = new ArrayList<>();
        BigDecimal slowFee = BigDecimal.ZERO;
        BigDecimal slowFunding = BigDecimal.ZERO;
        BigDecimal slowGross = BigDecimal.ZERO;

        // 快腿状态
        BigDecimal fastQty = BigDecimal.ZERO;
        BigDecimal fastAvg = BigDecimal.ZERO;
        int fastSide = 0; // +1 多，-1 空
        long fastEntryBarOpen = 0L;
        BigDecimal fastFee = BigDecimal.ZERO;
        BigDecimal fastFunding = BigDecimal.ZERO;
        BigDecimal fastGross = BigDecimal.ZERO;
        int fastTradeCount = 0;

        BigDecimal peak = sp.initialCapital();
        BigDecimal maxDrawdown = BigDecimal.ZERO;
        BigDecimal fundingQty = BigDecimal.ZERO;
        // 初始价差沿用起始前一根的合约价；若区间第一根就是补齐根（无合约映射），
        // 仍能保持上一价差而不是退回现货价
        BigDecimal previousMapped = futuresCloses.get(previousBar.getOpenTime());
        BigDecimal basis = previousMapped == null ? BigDecimal.ZERO
                : previousMapped.subtract(previousBar.getClose());
        BigDecimal lastFuturesClose = null;
        FundingCursor funding = new FundingCursor(fundingRates);

        // 起始时刻慢腿档位：用前一根 5m 收盘价立即执行
        if (startTarget > 0) {
            BigDecimal prevFutures = futuresCloses.get(previousBar.getOpenTime());
            BigDecimal contractPrice = prevFutures == null ? previousBar.getClose() : prevFutures;
            BigDecimal execPrice = contractPrice.multiply(BigDecimal.ONE.add(sp.slippageRate()));
            BigDecimal targetQty = slow.targetQuantity(sp.initialCapital(), startTarget,
                    sp.positionRatio(), sp.leverage(), sp.feeRate(), contractPrice);
            if (targetQty.signum() > 0) {
                BigDecimal fee = targetQty.multiply(execPrice).multiply(sp.feeRate());
                sharedRealized = sharedRealized.subtract(fee);
                slowFee = slowFee.add(fee);
                slow.qty = targetQty;
                slow.contractAvg = execPrice;
                slow.spotAvg = previousBar.getClose();
                slow.executedLevel = startTarget;
                slow.rebalanceCount++;
                BigDecimal equityAfter = sharedRealized
                        .add(slow.qty.multiply(execPrice.subtract(slow.contractAvg)));
                slowRecords.add(record(sp.startTime(), "INITIAL", 0, startTarget, targetQty,
                        slow.qty, execPrice, equityAfter));
            }
        }

        for (int i = 0; i < bars.size(); i++) {
            KLine bar = bars.get(i);
            long t = bar.getOpenTime();
            long closeTime = t + M5_MILLIS;
            BigDecimal spotOpen = bar.getOpen();
            BigDecimal spotHigh = bar.getHigh();
            BigDecimal spotLow = bar.getLow();
            BigDecimal spotClose = bar.getClose();
            BigDecimal mappedFutures = futuresCloses.get(t);
            if (mappedFutures != null) {
                basis = mappedFutures.subtract(spotClose);
            }
            BigDecimal futuresClose = spotClose.add(basis);
            if (futuresClose.signum() <= 0) {
                throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA,
                        "合约收盘价非正，openTime=" + t);
            }
            lastFuturesClose = futuresClose;

            // 1. 资金费（两腿各自按规则扣减；慢腿用调仓前数量，快腿排除开仓成交时刻的结算）
            BigDecimal rate = funding.rateAt(t);
            if (rate != null && fundingQty.signum() > 0) {
                BigDecimal amount = fundingQty.multiply(spotOpen.add(basis)).multiply(rate);
                sharedRealized = sharedRealized.subtract(amount);
                slowFunding = slowFunding.add(amount);
            }
            if (fastQty.signum() > 0 && fundingRates != null && !fundingRates.isEmpty()) {
                NavigableMap<Long, BigDecimal> inBar = fundingRates.subMap(t, true, t + M5_MILLIS, false);
                if (!inBar.isEmpty()) {
                    BigDecimal notional = fastQty.multiply(spotOpen.add(basis));
                    long skipTime = fastEntryBarOpen + M5_MILLIS;
                    for (Map.Entry<Long, BigDecimal> e : inBar.entrySet()) {
                        if (e.getKey() == skipTime) continue;
                        BigDecimal cost = notional.multiply(e.getValue());
                        BigDecimal expense = fastSide > 0 ? cost : cost.negate();
                        sharedRealized = sharedRealized.subtract(expense);
                        fastFunding = fastFunding.add(expense);
                    }
                }
            }

            // 盘中回撤准备：用事件发生前持仓与当根最低/最高价计算两腿合计，取较差者
            BigDecimal preRealized = sharedRealized;
            BigDecimal slowPreQty = slow.qty;
            BigDecimal slowPreAvg = slow.contractAvg;
            BigDecimal fastPreQty = fastQty;
            BigDecimal fastPreAvg = fastAvg;
            int fastPreSide = fastSide;
            BigDecimal lowMark = spotLow.add(basis);
            BigDecimal highMark = spotHigh.add(basis);
            BigDecimal preLowEquity = preRealized
                    .add(slowPreQty.multiply(lowMark.subtract(slowPreAvg)))
                    .add(fastUnrealized(fastPreSide, fastPreQty, fastPreAvg, lowMark));
            BigDecimal preHighEquity = preRealized
                    .add(slowPreQty.multiply(highMark.subtract(slowPreAvg)))
                    .add(fastUnrealized(fastPreSide, fastPreQty, fastPreAvg, highMark));
            BigDecimal preWorst = preLowEquity.min(preHighEquity);
            maxDrawdown = trackDrawdown(peak, preWorst, maxDrawdown);

            // 2. 快腿平仓
            List<TradeRecord> exits = exitsAt.get(t);
            if (exits != null) {
                for (TradeRecord trade : exits) {
                    if (fastQty.signum() <= 0) {
                        throw paramError("快腿平仓记录缺少对应持仓，exitTime=" + t);
                    }
                    int tradeSide = "SHORT".equals(trade.getType()) ? -1 : 1;
                    if (tradeSide != fastSide) {
                        throw paramError("快腿平仓方向与持仓不一致，exitTime=" + t);
                    }
                    BigDecimal exitPrice = trade.getExitPrice();
                    BigDecimal pnl = fastSide > 0
                            ? fastQty.multiply(exitPrice.subtract(fastAvg))
                            : fastQty.multiply(fastAvg.subtract(exitPrice));
                    // 挂单回测的交易带各自的平仓费率
                    BigDecimal closeFee = fastQty.multiply(exitPrice).multiply(
                            trade.getExitFeeRate() != null ? trade.getExitFeeRate() : p.fastFeeRate());
                    sharedRealized = sharedRealized.add(pnl).subtract(closeFee);
                    fastGross = fastGross.add(pnl);
                    fastFee = fastFee.add(closeFee);
                    fastQty = BigDecimal.ZERO;
                    fastAvg = BigDecimal.ZERO;
                    fastSide = 0;
                    maxDrawdown = trackDrawdown(peak,
                            totalEquity(sharedRealized, slow, fastSide, fastQty, fastAvg, futuresClose),
                            maxDrawdown);
                }
            }

            // 3. 慢腿止损
            SlowLeg.StopResult stop = slow.checkStop(spotOpen, spotLow, basis);
            if (stop != null) {
                sharedRealized = sharedRealized.add(stop.cashDelta());
                slowFee = slowFee.add(stop.fee());
                slowGross = slowGross.add(stop.grossPnl());
                BigDecimal equityAfter = totalEquityAtSlowMark(sharedRealized, slow, stop.fillPrice(),
                        fastSide, fastQty, fastAvg, futuresClose);
                slowRecords.add(record(closeTime, "STOP_LOSS", stop.fromLevel(), 0,
                        stop.closedQty().negate(), BigDecimal.ZERO, stop.fillPrice(), equityAfter));
                maxDrawdown = trackDrawdown(peak, equityAfter, maxDrawdown);
            }

            // 4. 慢腿调仓
            BigDecimal qtyBeforeRebalance = slow.qty;
            boolean boundary = closeTime % H4_MILLIS == 0;
            boolean canRebalance = boundary && i < bars.size() - 1;
            if (canRebalance) {
                Integer rawTarget = targetsByCloseTime.get(closeTime);
                if (rawTarget == null) {
                    throw new BizException(GlobalError.BACKTEST_INSUFFICIENT_DATA,
                            "缺少 4h 档数，closeTime=" + closeTime);
                }
                BigDecimal equity = totalEquity(sharedRealized, slow, fastSide, fastQty, fastAvg,
                        futuresClose);
                SlowLeg.RebalanceResult rebalance = slow.rebalanceIfNeeded(rawTarget, futuresClose, spotClose,
                        equity, sp.positionRatio(), sp.leverage(), sp.feeRate(), sp.slippageRate());
                if (rebalance != null) {
                    sharedRealized = sharedRealized.add(rebalance.cashDelta());
                    slowFee = slowFee.add(rebalance.fee());
                    slowGross = slowGross.add(rebalance.grossPnl());
                    BigDecimal equityAfter = totalEquityAtSlowMark(sharedRealized, slow,
                            rebalance.fillPrice(), fastSide, fastQty, fastAvg, futuresClose);
                    slowRecords.add(record(closeTime, "REBALANCE", rebalance.fromLevel(), rebalance.toLevel(),
                            rebalance.delta(), slow.qty, rebalance.fillPrice(), equityAfter));
                    maxDrawdown = trackDrawdown(peak, equityAfter, maxDrawdown);
                }
            }
            fundingQty = canRebalance ? qtyBeforeRebalance : slow.qty;

            // 5. 快腿开仓
            List<TradeRecord> entries = entriesAt.get(t);
            if (entries != null) {
                for (TradeRecord trade : entries) {
                    if (fastQty.signum() > 0) {
                        throw paramError("快腿交易持仓重叠，entryTime=" + t);
                    }
                    int tradeSide = "SHORT".equals(trade.getType()) ? -1 : 1;
                    BigDecimal entryPrice = trade.getEntryPrice();
                    if (entryPrice.signum() <= 0) {
                        throw paramError("快腿开仓价非正，entryTime=" + t);
                    }
                    BigDecimal equity = totalEquity(sharedRealized, slow, fastSide, fastQty, fastAvg,
                            futuresClose);
                    BigDecimal qty = slow.fastTargetQuantity(equity, p.fastPositionRatio(), p.fastLeverage(),
                            p.fastFeeRate(), entryPrice);
                    if (qty.signum() > 0) {
                        BigDecimal openFee = qty.multiply(entryPrice).multiply(p.fastFeeRate());
                        sharedRealized = sharedRealized.subtract(openFee);
                        fastFee = fastFee.add(openFee);
                        fastQty = qty;
                        fastAvg = entryPrice;
                        fastSide = tradeSide;
                        fastEntryBarOpen = t;
                        fastTradeCount++;
                        if (trade.getExitTime() == t) {
                            // 开仓即触发结束平仓（通常只出现在最后一根 K 线的 END_OF_BACKTEST）
                            BigDecimal exitPrice = trade.getExitPrice();
                            BigDecimal pnl = fastSide > 0
                                    ? fastQty.multiply(exitPrice.subtract(fastAvg))
                                    : fastQty.multiply(fastAvg.subtract(exitPrice));
                            // 挂单回测的交易带各自的平仓费率
                            BigDecimal closeFee = fastQty.multiply(exitPrice).multiply(
                                    trade.getExitFeeRate() != null ? trade.getExitFeeRate() : p.fastFeeRate());
                            sharedRealized = sharedRealized.add(pnl).subtract(closeFee);
                            fastGross = fastGross.add(pnl);
                            fastFee = fastFee.add(closeFee);
                            fastQty = BigDecimal.ZERO;
                            fastAvg = BigDecimal.ZERO;
                            fastSide = 0;
                        }
                    }
                    maxDrawdown = trackDrawdown(peak,
                            totalEquity(sharedRealized, slow, fastSide, fastQty, fastAvg, futuresClose),
                            maxDrawdown);
                }
            }

            // 6. 收盘权益与峰值
            BigDecimal closeEquity = totalEquity(sharedRealized, slow, fastSide, fastQty, fastAvg,
                    futuresClose);
            maxDrawdown = trackDrawdown(peak, closeEquity, maxDrawdown);
            if (closeEquity.compareTo(peak) > 0) peak = closeEquity;
            if (closeTime % DAY_MILLIS == 0) {
                daily.add(EquityPoint.builder().time(closeTime).equity(scale2(closeEquity)).build());
            }
        }

        // 若快腿仍有持仓（正常不会：BacktestService 会在末尾生成 END_OF_BACKTEST 交易）
        if (fastQty.signum() > 0) {
            BigDecimal exitFactor = fastSide > 0
                    ? BigDecimal.ONE.subtract(p.fastSlippageRate())
                    : BigDecimal.ONE.add(p.fastSlippageRate());
            BigDecimal exitPrice = lastFuturesClose.multiply(exitFactor);
            BigDecimal pnl = fastSide > 0
                    ? fastQty.multiply(exitPrice.subtract(fastAvg))
                    : fastQty.multiply(fastAvg.subtract(exitPrice));
            BigDecimal closeFee = fastQty.multiply(exitPrice).multiply(p.fastFeeRate());
            sharedRealized = sharedRealized.add(pnl).subtract(closeFee);
            fastGross = fastGross.add(pnl);
            fastFee = fastFee.add(closeFee);
            fastQty = BigDecimal.ZERO;
            fastAvg = BigDecimal.ZERO;
            fastSide = 0;
        }

        // 慢腿结束平仓：最后一根合约收盘价减滑点并收手续费
        if (slow.qty.signum() > 0) {
            BigDecimal execPrice = lastFuturesClose.multiply(BigDecimal.ONE.subtract(sp.slippageRate()));
            BigDecimal closeFee = slow.qty.multiply(execPrice).multiply(sp.feeRate());
            BigDecimal pnl = slow.qty.multiply(execPrice.subtract(slow.contractAvg));
            sharedRealized = sharedRealized.add(pnl).subtract(closeFee);
            slowFee = slowFee.add(closeFee);
            slowGross = slowGross.add(pnl);
            int fromLevel = slow.executedLevel;
            BigDecimal closedQty = slow.qty;
            slow.closeAll();
            slowRecords.add(record(sp.endTime(), "END_OF_BACKTEST", fromLevel, 0,
                    closedQty.negate(), BigDecimal.ZERO, execPrice, sharedRealized));
            maxDrawdown = trackDrawdown(peak, sharedRealized, maxDrawdown);
            if (sharedRealized.compareTo(peak) > 0) peak = sharedRealized;
        }
        BigDecimal finalEquity = sharedRealized;
        appendOrReplaceFinalDaily(daily, sp.endTime(), finalEquity);
        return new CoreResult(finalEquity, maxDrawdown, slowRecords, daily,
                slowFee, slowFunding, slowGross,
                fastFee, fastFunding, fastGross,
                fastTradeCount, slow.rebalanceCount, slow.stopLossCount);
    }

    // ─── 慢腿持仓状态与操作 ──────────────────────────────────────────────

    private static final class SlowLeg {
        final BigDecimal feeRate;
        final BigDecimal slippageRate;
        final BigDecimal stopLossRatio;
        BigDecimal qty = BigDecimal.ZERO;
        BigDecimal contractAvg = BigDecimal.ZERO;
        BigDecimal spotAvg = BigDecimal.ZERO;
        int executedLevel;
        boolean locked;
        int rebalanceCount;
        int stopLossCount;

        SlowLeg(BigDecimal feeRate, BigDecimal slippageRate, BigDecimal stopLossRatio) {
            this.feeRate = feeRate;
            this.slippageRate = slippageRate;
            this.stopLossRatio = stopLossRatio;
        }

        BigDecimal targetQuantity(BigDecimal equity, int target, BigDecimal positionRatio,
                                  int leverage, BigDecimal fee, BigDecimal price) {
            if (target <= 0 || equity.signum() <= 0 || price.signum() <= 0) return BigDecimal.ZERO;
            return equity.multiply(positionRatio)
                    .multiply(BigDecimal.valueOf(leverage))
                    .multiply(AMOUNT_FACTOR)
                    .multiply(BigDecimal.ONE.subtract(fee))
                    .multiply(BigDecimal.valueOf(target))
                    .divide(FOUR, MC)
                    .divide(price, MC);
        }

        BigDecimal fastTargetQuantity(BigDecimal equity, BigDecimal positionRatio, int leverage,
                                      BigDecimal fee, BigDecimal price) {
            if (equity.signum() <= 0 || price.signum() <= 0) return BigDecimal.ZERO;
            return equity.multiply(positionRatio)
                    .multiply(BigDecimal.valueOf(leverage))
                    .multiply(AMOUNT_FACTOR)
                    .multiply(BigDecimal.ONE.subtract(fee))
                    .divide(price, MC);
        }

        StopResult checkStop(BigDecimal spotOpen, BigDecimal spotLow, BigDecimal basis) {
            if (stopLossRatio.signum() <= 0 || qty.signum() <= 0 || locked) return null;
            BigDecimal stopPrice = spotAvg.multiply(BigDecimal.ONE.subtract(stopLossRatio));
            if (spotLow.compareTo(stopPrice) > 0) return null;
            BigDecimal trigger = stopPrice.min(spotOpen);
            BigDecimal fillPrice = trigger.add(basis).multiply(BigDecimal.ONE.subtract(slippageRate));
            BigDecimal fee = qty.multiply(fillPrice).multiply(feeRate);
            BigDecimal pnl = qty.multiply(fillPrice.subtract(contractAvg));
            int fromLevel = executedLevel;
            BigDecimal closedQty = qty;
            closeAll();
            locked = true;
            executedLevel = 0;
            stopLossCount++;
            return new StopResult(fromLevel, closedQty, fillPrice, fee, pnl, pnl.subtract(fee));
        }

        RebalanceResult rebalanceIfNeeded(int rawTarget, BigDecimal futuresClose, BigDecimal spotClose,
                                          BigDecimal equity, BigDecimal positionRatio, int leverage,
                                          BigDecimal fee, BigDecimal slip) {
            int target;
            if (locked) {
                if (rawTarget == 0) locked = false;
                target = 0;
            } else {
                target = rawTarget;
            }
            if (target == executedLevel) return null;
            int fromLevel = executedLevel;
            BigDecimal targetQty = targetQuantity(equity, target, positionRatio, leverage, fee, futuresClose);
            BigDecimal delta = targetQty.subtract(qty);
            BigDecimal fillPrice;
            BigDecimal feeAmount = BigDecimal.ZERO;
            BigDecimal pnl = BigDecimal.ZERO;
            BigDecimal cashDelta;
            if (delta.signum() > 0) {
                fillPrice = futuresClose.multiply(BigDecimal.ONE.add(slip));
                feeAmount = delta.multiply(fillPrice).multiply(fee);
                cashDelta = feeAmount.negate();
                BigDecimal oldQty = qty;
                contractAvg = oldQty.multiply(contractAvg).add(delta.multiply(fillPrice))
                        .divide(targetQty, MC);
                spotAvg = oldQty.multiply(spotAvg).add(delta.multiply(spotClose))
                        .divide(targetQty, MC);
                qty = targetQty;
            } else if (delta.signum() < 0) {
                fillPrice = futuresClose.multiply(BigDecimal.ONE.subtract(slip));
                BigDecimal reduce = delta.negate();
                feeAmount = reduce.multiply(fillPrice).multiply(fee);
                pnl = reduce.multiply(fillPrice.subtract(contractAvg));
                cashDelta = pnl.subtract(feeAmount);
                qty = targetQty;
                if (qty.signum() == 0) {
                    contractAvg = BigDecimal.ZERO;
                    spotAvg = BigDecimal.ZERO;
                }
            } else {
                fillPrice = futuresClose;
                cashDelta = BigDecimal.ZERO;
            }
            executedLevel = target;
            rebalanceCount++;
            return new RebalanceResult(fromLevel, target, delta, fillPrice, feeAmount, pnl, cashDelta);
        }

        void closeAll() {
            qty = BigDecimal.ZERO;
            contractAvg = BigDecimal.ZERO;
            spotAvg = BigDecimal.ZERO;
        }

        record StopResult(int fromLevel, BigDecimal closedQty, BigDecimal fillPrice,
                          BigDecimal fee, BigDecimal grossPnl, BigDecimal cashDelta) {
        }

        record RebalanceResult(int fromLevel, int toLevel, BigDecimal delta, BigDecimal fillPrice,
                               BigDecimal fee, BigDecimal grossPnl, BigDecimal cashDelta) {
        }
    }

    // ─── 工具方法 ───────────────────────────────────────────────────────

    private static final class FundingCursor {
        private final java.util.Iterator<Map.Entry<Long, BigDecimal>> iterator;
        private Map.Entry<Long, BigDecimal> next;

        FundingCursor(NavigableMap<Long, BigDecimal> rates) {
            this.iterator = rates == null ? null : rates.entrySet().iterator();
            this.next = iterator != null && iterator.hasNext() ? iterator.next() : null;
        }

        BigDecimal rateAt(long time) {
            if (iterator == null) return null;
            while (next != null && next.getKey() < time) {
                next = iterator.hasNext() ? iterator.next() : null;
            }
            if (next != null && next.getKey() == time) {
                BigDecimal rate = next.getValue();
                // 推进游标，同刻只处理一条结算记录
                next = iterator.hasNext() ? iterator.next() : null;
                return rate;
            }
            return null;
        }
    }

    private static BigDecimal fastUnrealized(int side, BigDecimal qty, BigDecimal avg, BigDecimal mark) {
        if (side == 0 || qty.signum() == 0) return BigDecimal.ZERO;
        return side > 0 ? qty.multiply(mark.subtract(avg)) : qty.multiply(avg.subtract(mark));
    }

    private static BigDecimal totalEquity(BigDecimal realized, SlowLeg slow, int fastSide,
                                          BigDecimal fastQty, BigDecimal fastAvg, BigDecimal futuresClose) {
        return realized
                .add(slow.qty.multiply(futuresClose.subtract(slow.contractAvg)))
                .add(fastUnrealized(fastSide, fastQty, fastAvg, futuresClose));
    }

    private static BigDecimal totalEquityAtSlowMark(BigDecimal realized, SlowLeg slow, BigDecimal slowMark,
                                                    int fastSide, BigDecimal fastQty, BigDecimal fastAvg,
                                                    BigDecimal futuresClose) {
        return realized
                .add(slow.qty.multiply(slowMark.subtract(slow.contractAvg)))
                .add(fastUnrealized(fastSide, fastQty, fastAvg, futuresClose));
    }

    private static void validateFastTrade(TradeRecord trade, long startTime, long endTime) {
        if (trade == null) throw paramError("快腿交易记录为空");
        if (trade.getEntryTime() == null || trade.getExitTime() == null) {
            throw paramError("快腿交易缺少开平时间");
        }
        if (trade.getEntryPrice() == null || trade.getExitPrice() == null) {
            throw paramError("快腿交易缺少开平价格");
        }
        if (!"LONG".equals(trade.getType()) && !"SHORT".equals(trade.getType())) {
            throw paramError("快腿交易方向无效: " + trade.getType());
        }
        if (trade.getEntryTime() < startTime || trade.getEntryTime() >= endTime) {
            throw paramError("快腿开仓时间超出回测范围: " + trade.getEntryTime());
        }
        if (trade.getExitTime() < trade.getEntryTime() || trade.getExitTime() >= endTime) {
            throw paramError("快腿平仓时间无效: " + trade.getExitTime());
        }
        if (trade.getEntryTime() % M5_MILLIS != 0 || trade.getExitTime() % M5_MILLIS != 0) {
            throw paramError("快腿交易时间未对齐 5m");
        }
    }

    private static BigDecimal trackDrawdown(BigDecimal peak, BigDecimal candidate, BigDecimal currentMax) {
        if (peak == null || peak.signum() <= 0 || candidate == null) return currentMax;
        BigDecimal drawdown = peak.subtract(candidate).divide(peak, MC).multiply(HUNDRED);
        return drawdown.compareTo(currentMax) > 0 ? drawdown : currentMax;
    }

    private static BigDecimal percentChange(BigDecimal initial, BigDecimal finalCapital) {
        if (initial == null || initial.signum() <= 0) return BigDecimal.ZERO;
        return finalCapital.subtract(initial).divide(initial, MC).multiply(HUNDRED);
    }

    private static BigDecimal annualized(BigDecimal initial, BigDecimal finalCapital, long start, long end) {
        double years = (end - start) / (DAY_MILLIS * 365.0);
        if (years <= 0 || initial == null || initial.signum() <= 0) return BigDecimal.ZERO;
        double ratio = finalCapital.doubleValue() / initial.doubleValue();
        if (ratio <= 0) return BigDecimal.valueOf(-100).setScale(2, RoundingMode.HALF_UP);
        double exponent = Math.log(ratio) / years;
        if (exponent > 700.0) {
            // 极短区间且正收益时年化会溢出 double，返回可序列化的巨大值
            return BigDecimal.valueOf(Double.MAX_VALUE).setScale(2, RoundingMode.HALF_UP);
        }
        double pct = Math.expm1(exponent) * 100.0;
        if (!Double.isFinite(pct)) {
            return BigDecimal.valueOf(Double.MAX_VALUE).setScale(2, RoundingMode.HALF_UP);
        }
        return BigDecimal.valueOf(pct).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal scale2(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal scale8(BigDecimal value) {
        return value == null ? null : value.setScale(8, RoundingMode.HALF_UP);
    }

    private static RebalanceRecord record(long time, String reason, int fromLevel, int toLevel,
                                          BigDecimal quantity, BigDecimal positionAfter,
                                          BigDecimal price, BigDecimal equityAfter) {
        return RebalanceRecord.builder()
                .time(time)
                .reason(reason)
                .fromLevel(fromLevel)
                .toLevel(toLevel)
                .quantity(scale8(quantity))
                .positionAfter(scale8(positionAfter))
                .price(scale8(price))
                .equityAfter(scale2(equityAfter))
                .build();
    }

    private static void appendOrReplaceFinalDaily(List<EquityPoint> daily, long endTime,
                                                  BigDecimal finalEquity) {
        BigDecimal equity = scale2(finalEquity);
        if (!daily.isEmpty()) {
            EquityPoint last = daily.get(daily.size() - 1);
            if (last.getTime() != null && last.getTime() == endTime) {
                daily.set(daily.size() - 1, EquityPoint.builder().time(endTime).equity(equity).build());
                return;
            }
        }
        daily.add(EquityPoint.builder().time(endTime).equity(equity).build());
    }
}
