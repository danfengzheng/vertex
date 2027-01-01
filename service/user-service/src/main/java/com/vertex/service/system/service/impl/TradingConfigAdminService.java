package com.vertex.service.system.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.vertex.api.config.ITargetLivePositionCounter;
import com.vertex.api.config.ITradingConfigAdmin;
import com.vertex.api.config.TradingConfigDefaults;
import com.vertex.common.core.GlobalError;
import com.vertex.common.core.context.UserContext;
import com.vertex.common.core.crypto.AesGcmCryptoService;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.system.TradingConfigSaveDTO;
import com.vertex.model.entity.system.SysConfig;
import com.vertex.model.entity.system.SysConfigHistory;
import com.vertex.model.entity.system.User;
import com.vertex.model.vo.system.TradingConfigTestVO;
import com.vertex.model.vo.system.TradingConfigVO;
import com.vertex.service.system.config.TradingConfigKey;
import com.vertex.service.system.config.TradingConfigStore;
import com.vertex.service.system.mapper.SysConfigHistoryMapper;
import com.vertex.service.system.mapper.SysConfigMapper;
import com.vertex.service.system.mapper.UserMapper;
import lombok.extern.slf4j.Slf4j;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 交易设置的读写（只给设置页面用；运行时读取走 {@link TradingConfigStore}）。
 */
@Slf4j
@Service
public class TradingConfigAdminService implements ITradingConfigAdmin {

    private static final String DEFAULT_API_URL = "https://api.telegram.org";
    private static final long TEST_INTERVAL_MS = 10_000;
    private static final int HISTORY_LIMIT = 30;

    private final SysConfigMapper mapper;
    private final SysConfigHistoryMapper historyMapper;
    private final UserMapper userMapper;
    private final AesGcmCryptoService crypto;
    private final TradingConfigStore store;
    private final ObjectProvider<TradingConfigDefaults> defaults;
    private final ObjectProvider<ITargetLivePositionCounter> positionCounter;
    private final TransactionTemplate transaction;

    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .build();

    /** 限频用的单调时钟（毫秒），测试中替换 */
    LongSupplier clock = () -> System.nanoTime() / 1_000_000;
    private Long testedAt;

    public TradingConfigAdminService(SysConfigMapper mapper, SysConfigHistoryMapper historyMapper,
                                     UserMapper userMapper, AesGcmCryptoService crypto, TradingConfigStore store,
                                     ObjectProvider<TradingConfigDefaults> defaults,
                                     ObjectProvider<ITargetLivePositionCounter> positionCounter,
                                     PlatformTransactionManager transactionManager) {
        this.mapper = mapper;
        this.historyMapper = historyMapper;
        this.userMapper = userMapper;
        this.crypto = crypto;
        this.store = store;
        this.defaults = defaults;
        this.positionCounter = positionCounter;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    // ─── 读取 ─────────────────────────────────────────────

    @Override
    public TradingConfigVO get() {
        requireAdmin();
        Map<String, SysConfig> rows = new HashMap<>();
        Map<String, Integer> versions = new HashMap<>();
        List<SysConfigHistory> history = List.of();
        boolean ready = true;
        try {
            mapper.selectList(null).forEach(row -> rows.put(row.getConfigKey(), row));
            for (TradingConfigKey key : TradingConfigKey.values()) versions.put(key.key, version(key));
            history = historyMapper.selectList(new LambdaQueryWrapper<SysConfigHistory>()
                    .orderByDesc(SysConfigHistory::getId).last("LIMIT " + HISTORY_LIMIT));
        } catch (RuntimeException e) {
            if (!TradingConfigStore.isMissingTable(e)) throw e;
            ready = false;
        }

        Map<String, String> yaml = yamlValues();
        List<TradingConfigVO.Item> items = new ArrayList<>();
        for (TradingConfigKey key : TradingConfigKey.values()) {
            SysConfig row = rows.get(key.key);
            TradingConfigVO.Item item = new TradingConfigVO.Item();
            item.setKey(key.key);
            item.setType(key.type.name());
            item.setMin(key.min);
            item.setMax(key.max);
            item.setModified(row != null);
            item.setVersion(versions.getOrDefault(key.key, 0));
            // 密钥和 chat id 的 yaml 值不回传
            if (key.type != TradingConfigKey.Type.SECRET && key.type != TradingConfigKey.Type.TEXT) {
                item.setDefaultValue(yaml.get(key.key));
            }
            if (row == null) {
                item.setValue(item.getDefaultValue());
            } else {
                String plain = decode(key, row.getConfigValue());
                item.setBroken(plain == null);
                if (key.type == TradingConfigKey.Type.SECRET) {
                    item.setSecretTail(plain == null ? null : tail(plain));
                } else if (plain != null) {
                    item.setValue(plain);
                } else {
                    // 损坏时运行时实际用的值
                    item.setValue(isLiveGate(key) ? "false" : yaml.get(key.key));
                }
            }
            items.add(item);
        }

        TradingConfigVO vo = new TradingConfigVO();
        vo.setTableReady(ready);
        vo.setItems(items);
        vo.setHistory(toVO(history));
        vo.setTargetLivePositions(countTargetLivePositions());
        return vo;
    }

    private Integer countTargetLivePositions() {
        try {
            ITargetLivePositionCounter counter = positionCounter.getIfAvailable();
            return counter == null ? null : counter.countOpen();
        } catch (Exception e) {
            log.warn("[TradingConfig] 慢腿实盘持仓数查询失败: {}", e.getMessage());
            return null;
        }
    }

    private List<TradingConfigVO.History> toVO(List<SysConfigHistory> history) {
        Map<Long, String> names = new HashMap<>();
        return history.stream().map(row -> {
            TradingConfigVO.History vo = new TradingConfigVO.History();
            vo.setKey(row.getConfigKey());
            vo.setOldValue(row.getOldValue());
            vo.setNewValue(row.getNewValue());
            vo.setUpdateTime(row.getUpdateTime());
            if (row.getUpdateBy() != null) {
                vo.setUpdateBy(names.computeIfAbsent(row.getUpdateBy(), id -> {
                    User user = userMapper.selectById(id);
                    return user == null ? String.valueOf(id) : user.getUsername();
                }));
            }
            return vo;
        }).toList();
    }

    // ─── 保存 ─────────────────────────────────────────────

    /** 一项待写入的变化；value 为 null 表示删除该行 */
    private record Change(TradingConfigKey key, int version, SysConfig row, String value, String stored,
                          String oldDisplay, String newDisplay) {
    }

    @Override
    public TradingConfigVO save(TradingConfigSaveDTO dto) {
        requireAdmin();
        if (dto == null || dto.getItems() == null) throw param("没有要保存的内容");
        try {
            transaction.executeWithoutResult(status -> write(dto));
        } catch (DuplicateKeyException e) {
            throw conflict();
        } catch (RuntimeException e) {
            if (TradingConfigStore.isMissingTable(e)) throw param("请先执行 sql/V58_trading_config.sql");
            throw e;
        }
        // 事务已提交
        store.refresh();
        return get();
    }

    private void write(TradingConfigSaveDTO dto) {
        Map<String, SysConfig> rows = new HashMap<>();
        mapper.selectList(null).forEach(row -> rows.put(row.getConfigKey(), row));
        Map<String, String> yaml = yamlValues();
        Map<TradingConfigKey, Change> changes = new EnumMap<>(TradingConfigKey.class);
        Map<TradingConfigKey, Boolean> seen = new EnumMap<>(TradingConfigKey.class);

        for (TradingConfigSaveDTO.Item item : dto.getItems()) {
            if (item == null) throw param("请求内容不完整");
            TradingConfigKey key = TradingConfigKey.of(item.getKey())
                    .orElseThrow(() -> param("不支持的配置项"));
            if (seen.put(key, true) != null) throw param(key.label + " 重复提交");
            if (!item.isReset() && key.type == TradingConfigKey.Type.SECRET
                    && (item.getValue() == null || item.getValue().isBlank())) {
                continue; // 留空表示不改
            }
            int version = version(key);
            if (item.getVersion() == null || item.getVersion() != version) throw conflict();

            SysConfig row = rows.get(key.key);
            String current = row == null ? null : decode(key, row.getConfigValue());
            if (item.isReset()) {
                if (row == null) continue;
                changes.put(key, new Change(key, version, row, null, null, display(key, current, row), null));
                continue;
            }
            String value;
            try {
                value = key.normalize(item.getValue());
            } catch (IllegalArgumentException e) {
                throw param(e.getMessage());
            }
            // 值没变：表里的值相同，或本来就是默认值且与默认一致
            if (row != null ? value.equals(current) : sameValue(key, value, yaml.get(key.key))) continue;
            String stored = value;
            if (key.type == TradingConfigKey.Type.SECRET) {
                try {
                    stored = crypto.encrypt(value);
                } catch (Exception e) {
                    throw param("加密不可用（检查 vertex.crypto.key），未保存");
                }
            }
            changes.put(key, new Change(key, version, row, value, stored,
                    row == null ? null : display(key, current, row), display(key, value, null)));
        }

        validateSlippagePair(rows, yaml, changes);
        if (!dto.isConfirm() && changes.values().stream().anyMatch(c -> isRisky(c, rows, yaml))) {
            throw param("打开实盘开关或关闭实时止损需要确认");
        }

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        Long userId = UserContext.getUserId();
        for (Change change : changes.values()) {
            apply(change, userId, now);
        }
        if (!changes.isEmpty()) {
            log.info("[TradingConfig] userId={} 修改了 {}", userId,
                    changes.keySet().stream().map(k -> k.key).toList());
        }
    }

    private void apply(Change change, Long userId, LocalDateTime now) {
        String key = change.key().key;
        int next = change.version() + 1;
        SysConfigHistory history = new SysConfigHistory();
        history.setConfigKey(key);
        history.setVersion(next);
        history.setOldValue(change.oldDisplay());
        history.setNewValue(change.newDisplay());
        history.setUpdateBy(userId);
        history.setUpdateTime(now);
        // (config_key, version) 唯一：并发保存同一项时只有一个能成功
        historyMapper.insert(history);

        if (change.value() == null) {
            int deleted = mapper.delete(new LambdaQueryWrapper<SysConfig>()
                    .eq(SysConfig::getConfigKey, key)
                    .eq(SysConfig::getVersion, change.row().getVersion()));
            if (deleted != 1) throw conflict();
        } else if (change.row() == null) {
            SysConfig row = new SysConfig();
            row.setConfigKey(key);
            row.setConfigValue(change.stored());
            row.setVersion(next);
            row.setUpdateBy(userId);
            row.setUpdateTime(now);
            mapper.insert(row);
        } else {
            int updated = mapper.update(null, new LambdaUpdateWrapper<SysConfig>()
                    .eq(SysConfig::getConfigKey, key)
                    .eq(SysConfig::getVersion, change.row().getVersion())
                    .set(SysConfig::getConfigValue, change.stored())
                    .set(SysConfig::getVersion, next)
                    .set(SysConfig::getUpdateBy, userId)
                    .set(SysConfig::getUpdateTime, now));
            if (updated != 1) throw conflict();
        }
    }

    /** 该键被修改过几次（恢复默认删除行后仍然递增，旧页面不会误判为未变化） */
    private int version(TradingConfigKey key) {
        return Math.toIntExact(historyMapper.selectCount(new LambdaQueryWrapper<SysConfigHistory>()
                .eq(SysConfigHistory::getConfigKey, key.key)));
    }

    /** 限价容忍度不大于最大滑点。只约束涉及页面保存值的组合，yaml 原有组合照用 */
    private void validateSlippagePair(Map<String, SysConfig> rows, Map<String, String> yaml,
                                      Map<TradingConfigKey, Change> changes) {
        if (!changes.containsKey(TradingConfigKey.MAX_SLIPPAGE)
                && !changes.containsKey(TradingConfigKey.LIMIT_PRICE)) {
            return;
        }
        boolean anySaved = false;
        for (TradingConfigKey key : List.of(TradingConfigKey.MAX_SLIPPAGE, TradingConfigKey.LIMIT_PRICE)) {
            Change change = changes.get(key);
            anySaved |= change != null ? change.value() != null : rows.containsKey(key.key);
        }
        BigDecimal max = effectiveNumber(TradingConfigKey.MAX_SLIPPAGE, rows, yaml, changes);
        BigDecimal limit = effectiveNumber(TradingConfigKey.LIMIT_PRICE, rows, yaml, changes);
        if (anySaved && max != null && limit != null && limit.compareTo(max) > 0) {
            throw param("限价容忍度（" + limit.toPlainString() + "%）不能大于最大滑点（" + max.toPlainString() + "%）");
        }
    }

    private BigDecimal effectiveNumber(TradingConfigKey key, Map<String, SysConfig> rows,
                                       Map<String, String> yaml, Map<TradingConfigKey, Change> changes) {
        Change change = changes.get(key);
        String value = change != null ? change.value() : saved(key, rows);
        if (value == null) value = yaml.get(key.key);
        return value == null ? null : new BigDecimal(value);
    }

    private String saved(TradingConfigKey key, Map<String, SysConfig> rows) {
        SysConfig row = rows.get(key.key);
        return row == null ? null : decode(key, row.getConfigValue());
    }

    /** 打开实盘开关，或关闭实时止损（含恢复默认导致的变化） */
    private boolean isRisky(Change change, Map<String, SysConfig> rows, Map<String, String> yaml) {
        TradingConfigKey key = change.key();
        if (!isLiveGate(key) && key != TradingConfigKey.REALTIME_STOP) return false;
        boolean risky = isLiveGate(key); // 危险方向：实盘开关为 true，实时止损为 false
        SysConfig row = rows.get(key.key);
        // 损坏的实盘开关运行时按关
        String before = row == null ? yaml.get(key.key)
                : Objects.requireNonNullElse(decode(key, row.getConfigValue()),
                isLiveGate(key) ? "false" : String.valueOf(yaml.get(key.key)));
        String after = change.value() != null ? change.value() : yaml.get(key.key);
        // 默认值未知时按需要确认处理
        if (after == null) return true;
        boolean wasRisky = before != null && Boolean.parseBoolean(before) == risky;
        return Boolean.parseBoolean(after) == risky && !wasRisky;
    }

    // ─── 测试消息 ─────────────────────────────────────────

    @Override
    public TradingConfigTestVO sendTestMessage() {
        requireAdmin();
        synchronized (this) {
            long now = clock.getAsLong();
            if (testedAt != null && now - testedAt < TEST_INTERVAL_MS) {
                throw param("发送太频繁，请 10 秒后再试");
            }
            testedAt = now;
        }
        Map<String, SysConfig> rows = new HashMap<>();
        try {
            mapper.selectList(null).forEach(row -> rows.put(row.getConfigKey(), row));
        } catch (RuntimeException e) {
            if (!TradingConfigStore.isMissingTable(e)) throw e;
        }
        String token = saved(TradingConfigKey.BOT_TOKEN, rows);
        String chatId = saved(TradingConfigKey.CHAT_ID, rows);
        String apiUrl = null;
        // 表里没有的项取第一个配齐了的发送方 yaml
        for (TradingConfigDefaults source : defaults.orderedStream().toList()) {
            TradingConfigDefaults.Telegram yaml = source.telegram();
            if (yaml == null) continue;
            String t = token != null ? token : yaml.botToken();
            String c = chatId != null ? chatId : yaml.chatId();
            if (hasText(t) && hasText(c)) {
                token = t;
                chatId = c;
                apiUrl = yaml.apiUrl();
                break;
            }
        }
        if (!hasText(token) || !hasText(chatId)) {
            return new TradingConfigTestVO(false, "没有可用的 Bot Token 或 Chat ID");
        }
        return send(hasText(apiUrl) ? apiUrl : DEFAULT_API_URL, token, chatId);
    }

    /** 返回的原因和日志都不带 URL、响应内容或异常信息，避免带出 token */
    private TradingConfigTestVO send(String apiUrl, String token, String chatId) {
        try {
            Request request = new Request.Builder()
                    .url(apiUrl + "/bot" + token + "/sendMessage")
                    .post(new FormBody.Builder()
                            .add("chat_id", chatId)
                            .add("text", "Vertex 交易设置：测试消息")
                            .build())
                    .build();
            try (Response response = httpClient.newCall(request).execute()) {
                if (response.isSuccessful()) return new TradingConfigTestVO(true, "已发送");
                String reason = switch (response.code()) {
                    case 401, 404 -> "Bot Token 无效";
                    case 400 -> "Chat ID 无效";
                    case 403 -> "机器人没有向该会话发消息的权限";
                    case 429 -> "Telegram 限频，请稍后再试";
                    default -> "Telegram 返回错误";
                };
                log.warn("[TradingConfig] 测试消息发送失败: HTTP {}", response.code());
                return new TradingConfigTestVO(false, reason + "（HTTP " + response.code() + "）");
            }
        } catch (Exception e) {
            log.warn("[TradingConfig] 测试消息发送失败: {}", e.getClass().getSimpleName());
            return new TradingConfigTestVO(false, "网络错误或地址不可用（" + e.getClass().getSimpleName() + "）");
        }
    }

    // ─── 工具 ─────────────────────────────────────────────

    private Map<String, String> yamlValues() {
        Map<String, String> values = new HashMap<>();
        defaults.orderedStream().forEach(source -> values.putAll(source.values()));
        return values;
    }

    /** @return 表里值的明文/归一化值；损坏返回 null */
    private String decode(TradingConfigKey key, String stored) {
        try {
            return key.normalize(key.type == TradingConfigKey.Type.SECRET ? crypto.decrypt(stored) : stored);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean sameValue(TradingConfigKey key, String value, String yaml) {
        if (yaml == null) return false;
        if (key.type == TradingConfigKey.Type.DECIMAL || key.type == TradingConfigKey.Type.INTEGER) {
            return new BigDecimal(value).compareTo(new BigDecimal(yaml)) == 0;
        }
        return value.equals(yaml);
    }

    /** 写进历史的值；密钥只留末 4 位 */
    private static String display(TradingConfigKey key, String value, SysConfig row) {
        if (value == null) return row == null ? null : "（无法读取）";
        return key.type == TradingConfigKey.Type.SECRET ? "****" + tail(value) : value;
    }

    private static String tail(String secret) {
        return secret.substring(Math.max(0, secret.length() - 4));
    }

    private static boolean isLiveGate(TradingConfigKey key) {
        return key == TradingConfigKey.TP_MAKER_LIVE || key == TradingConfigKey.TARGET_LIVE;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static void requireAdmin() {
        if (!UserContext.isAdmin()) throw new BizException(GlobalError.FORBIDDEN);
    }

    private static BizException param(String message) {
        return new BizException(GlobalError.PARAM_ERROR, message);
    }

    private static BizException conflict() {
        return new BizException(409, "设置已被其他人修改，请刷新后重试");
    }
}
