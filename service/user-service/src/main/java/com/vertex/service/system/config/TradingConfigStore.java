package com.vertex.service.system.config;

import com.vertex.api.config.ITradingConfig;
import com.vertex.api.config.TradingOverrides;
import com.vertex.common.core.crypto.AesGcmCryptoService;
import com.vertex.model.entity.system.SysConfig;
import com.vertex.service.system.mapper.SysConfigMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 交易设置的内存快照。读取只看内存；数据库访问只发生在刷新线程和保存之后。
 * <p>
 * 失败处理：缺表 → 全部用 yaml；加载过之后读库失败 → 沿用上次快照；
 * 从未加载成功 → 实盘开关按关处理（见 {@link TradingOverrides#UNKNOWN}）；
 * 单个值损坏 → 该项用 yaml，实盘开关按关。
 * </p>
 */
@Slf4j
@Component
public class TradingConfigStore implements ITradingConfig {

    private static final long REFRESH_SECONDS = 5;

    private final SysConfigMapper mapper;
    private final AesGcmCryptoService crypto;

    private volatile TradingOverrides snapshot = TradingOverrides.UNKNOWN;
    /** 以下三个字段仅在 refresh 的锁内访问 */
    private boolean loaded;
    private boolean tableWarned;
    private boolean failing;
    /** 已告警过的损坏值，避免每 5 秒刷一次日志 */
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    /** 不注册为 Bean，避免影响其他 @Scheduled 任务的调度器选择 */
    private ScheduledExecutorService executor;

    public TradingConfigStore(SysConfigMapper mapper, AesGcmCryptoService crypto) {
        this.mapper = mapper;
        this.crypto = crypto;
    }

    @PostConstruct
    public void start() {
        refresh();
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "trading-config");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(this::refresh, REFRESH_SECONDS, REFRESH_SECONDS, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void stop() {
        if (executor != null) executor.shutdownNow();
    }

    @Override
    public TradingOverrides current() {
        return snapshot;
    }

    /** 读库并替换快照。串行执行，避免较早的读取结果盖掉较新的 */
    public synchronized void refresh() {
        try {
            List<SysConfig> rows = mapper.selectList(null);
            publish(parse(rows));
            loaded = true;
            tableWarned = false;
            if (failing) log.info("[TradingConfig] 读取恢复正常");
            failing = false;
        } catch (Throwable e) {
            if (!loaded && isMissingTable(e)) {
                publish(TradingOverrides.NONE);
                if (!tableWarned) log.warn("[TradingConfig] 表不存在（未执行 V58），全部使用 yaml 配置");
                tableWarned = true;
                return;
            }
            if (!failing) {
                log.warn("[TradingConfig] 读取失败，{}: {}",
                        snapshot.gatesUnknown() ? "实盘开关按关闭处理，其余使用 yaml" : "沿用上次的设置", e.getMessage());
            }
            failing = true;
        }
    }

    public static boolean isMissingTable(Throwable e) {
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof SQLException sql && "42S02".equals(sql.getSQLState())) return true;
        }
        return false;
    }

    private void publish(TradingOverrides next) {
        TradingOverrides old = snapshot;
        long epoch = old.realtimeStopEpoch()
                + (Objects.equals(old.realtimeStop(), next.realtimeStop()) ? 0 : 1);
        snapshot = new TradingOverrides(next.tpMakerLive(), next.targetLive(), next.realtimeStop(),
                next.realtimeTpMaxPullbackPct(), next.maxSlippagePct(), next.limitPricePct(),
                next.minEvalIntervalMs(), next.telegramBotToken(), next.telegramChatId(),
                next.gatesUnknown(), epoch);
    }

    private TradingOverrides parse(List<SysConfig> rows) {
        Map<TradingConfigKey, String> values = new HashMap<>();
        for (SysConfig row : rows) {
            TradingConfigKey.of(row.getConfigKey())
                    .ifPresent(key -> values.put(key, decode(key, row.getConfigValue())));
        }
        return new TradingOverrides(
                gate(values, TradingConfigKey.TP_MAKER_LIVE),
                gate(values, TradingConfigKey.TARGET_LIVE),
                bool(values.get(TradingConfigKey.REALTIME_STOP)),
                number(values.get(TradingConfigKey.REALTIME_TP_MAX_PULLBACK)),
                number(values.get(TradingConfigKey.MAX_SLIPPAGE)),
                number(values.get(TradingConfigKey.LIMIT_PRICE)),
                values.get(TradingConfigKey.MIN_EVAL_INTERVAL) == null ? null
                        : Long.valueOf(values.get(TradingConfigKey.MIN_EVAL_INTERVAL)),
                values.get(TradingConfigKey.BOT_TOKEN),
                values.get(TradingConfigKey.CHAT_ID),
                false, 0);
    }

    /** @return 归一化后的值；损坏返回 null */
    private String decode(TradingConfigKey key, String stored) {
        try {
            String plain = key.type == TradingConfigKey.Type.SECRET ? crypto.decrypt(stored) : stored;
            return key.normalize(plain);
        } catch (Exception e) {
            if (warned.add(key.key + ":" + Objects.hashCode(stored))) {
                // 不打印值和异常信息：可能是密钥
                log.warn("[TradingConfig] {} 的值无法使用，{}", key.key,
                        isLiveGate(key) ? "按关闭处理" : "使用 yaml 配置");
            }
            return null;
        }
    }

    private static boolean isLiveGate(TradingConfigKey key) {
        return key == TradingConfigKey.TP_MAKER_LIVE || key == TradingConfigKey.TARGET_LIVE;
    }

    /** 实盘开关：有行但值损坏按关 */
    private static Boolean gate(Map<TradingConfigKey, String> values, TradingConfigKey key) {
        if (!values.containsKey(key)) return null;
        return Boolean.parseBoolean(values.get(key));
    }

    private static Boolean bool(String value) {
        return value == null ? null : Boolean.valueOf(value);
    }

    private static BigDecimal number(String value) {
        return value == null ? null : new BigDecimal(value);
    }
}
