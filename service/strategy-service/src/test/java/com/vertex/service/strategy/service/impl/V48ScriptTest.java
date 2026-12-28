package com.vertex.service.strategy.service.impl;

import com.alibaba.fastjson2.JSON;
import com.vertex.api.trading.IExchangeAccountService;
import com.vertex.api.trading.IPositionService;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.strategy.StrategyIndicatorConfig;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.IndicatorType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.MarginType;
import com.vertex.model.entity.trading.MarketType;
import com.vertex.model.entity.trading.PositionSizing;
import com.vertex.model.entity.trading.TradeMode;
import com.vertex.model.vo.trading.ExchangeAccountVO;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.service.StrategyDataWarmupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * V48 模拟盘策略脚本核对（不连接数据库，也不执行 SQL）：
 * 解析脚本里的 INSERT 字面量，核对指标 JSON 能被 {@link StrategyIndicatorConfig} 解析、
 * 两条策略的固定字段，以及慢腿参数能通过后端真实的 TARGET 校验。
 */
class V48ScriptTest {

    private static final long FAST_ID = 2100000000000000151L;
    private static final long SLOW_ID = 2100000000000000152L;

    private static Map<String, Object> fast;
    private static Map<String, Object> slow;
    private static String source;

    @BeforeEach
    void loadOnce() throws IOException {
        if (source != null) {
            return;
        }
        String text = Files.readString(scriptPath());
        List<Map<String, Object>> rows = parseInserts(text);
        assertEquals(2, rows.size(), "脚本应有两条 INSERT（快腿、慢腿）");
        fast = rows.get(0);
        slow = rows.get(1);
        source = text;
    }

    private static Path scriptPath() {
        for (String candidate : new String[]{"sql/V48_v015_2_paper_strategies.sql",
                "../sql/V48_v015_2_paper_strategies.sql", "../../sql/V48_v015_2_paper_strategies.sql"}) {
            Path path = Paths.get(candidate);
            if (Files.exists(path)) {
                return path;
            }
        }
        throw new IllegalStateException("找不到 sql/V48_v015_2_paper_strategies.sql（working dir="
                + System.getProperty("user.dir") + "）");
    }

    // ─── 脚本说明与结构 ───────────────────────────────────────────

    @Test
    void headerDocumentsExecutionOrderLedgersAndRepeatability() {
        assertTrue(source.contains("V47"), "开头应说明先执行 V47");
        assertTrue(source.contains("默认停用"), "开头应说明两条策略默认停用");
        assertTrue(source.contains("在页面手动启用"), "开头应说明在页面启用");
        assertTrue(source.contains("独立的资金账本"), "应说明两条策略各自有资金账本");
        assertTrue(source.contains("近似比较"), "应说明只能与合并回测近似比较");
        assertEquals(2, occurrences(source.toUpperCase(), "NOT EXISTS"), "两条 INSERT 都应带 NOT EXISTS，可重复执行");
        assertTrue(source.contains("UPDATE stg_strategy SET enabled = 0 WHERE id IN (2100000000000000151, 2100000000000000152)"),
                "应给出可停用语句");
        assertEquals(0, occurrences(source, "\nUPDATE stg_strategy"), "不应有生效的 UPDATE，不修改已有策略");
        assertEquals(1, occurrences(source, "UPDATE stg_strategy SET"), "只有注释里的停用语句");
    }

    // ─── 快腿 ─────────────────────────────────────────────────────

    @Test
    void fastLegEntryIndicatorsParseAndHaveNoExitIndicators() {
        assertEquals(FAST_ID, ((Number) fast.get("id")).longValue());
        assertEquals("ETH-SWAP-V015-2-FAST", fast.get("name"));
        assertEquals("SIGNAL", fast.get("strategy_type"));
        assertEquals("binance", fast.get("exchange"));
        assertEquals("ETHUSDT", fast.get("symbol"));
        assertEquals("M5", fast.get("interval"));
        assertEquals("AUTO", fast.get("trade_mode"));
        assertEquals("PAPER", fast.get("execution_mode"));
        assertEquals("PERCENT", fast.get("position_sizing"));
        assertDecimal("0.26", fast.get("position_ratio"));
        assertDecimal("10000", fast.get("initial_capital"));
        assertDecimal("4", fast.get("stop_loss_pct"));
        assertDecimal("2", fast.get("take_profit_pct"));
        assertDecimal("0.0005", fast.get("fee_rate"));
        assertEquals(2, ((Number) fast.get("leverage")).intValue());
        assertEquals(0, ((Number) fast.get("enabled")).intValue(), "默认停用");
        assertEquals(1, ((Number) fast.get("auto_trade")).intValue());
        assertEquals(1, ((Number) fast.get("pause_on_stop_loss")).intValue(), "快腿止损后停 24 小时");
        assertEquals("live.account_id", fast.get("account_id"), "账户取自 id=1 的策略");
        assertEquals("live.create_by", fast.get("create_by"), "创建人取自 id=1 的策略");

        List<StrategyIndicatorConfig> configs = JSON.parseArray(
                (String) fast.get("indicator_configs"), StrategyIndicatorConfig.class);
        assertNotNull(configs);
        assertEquals(6, configs.size(), "入场指标与 V46 相同");
        assertEquals(List.of(IndicatorType.RSI, IndicatorType.SUPERTREND, IndicatorType.VOL_CONFIRM,
                        IndicatorType.VOL_CONFIRM, IndicatorType.ATR, IndicatorType.ADX),
                configs.stream().map(StrategyIndicatorConfig::getIndicatorType).toList());
        StrategyIndicatorConfig h1Vol = configs.get(2);
        StrategyIndicatorConfig m5Vol = configs.get(3);
        assertEquals(KLineInterval.H1, h1Vol.getInterval());
        assertEquals(2.4, ((Number) h1Vol.getParams().get("volMultiplier")).doubleValue(), 1e-9);
        assertEquals(KLineInterval.M5, m5Vol.getInterval());
        assertEquals(1.5, ((Number) m5Vol.getParams().get("volMultiplier")).doubleValue(), 1e-9);
        assertEquals(Boolean.TRUE, configs.get(0).getHardFilter());
        assertEquals(Boolean.TRUE, configs.get(1).getHardFilter());
        assertEquals(Boolean.TRUE, configs.get(5).getHardFilter());
        assertNotNull(configs.get(0).getFilterConditions());
        assertFalse(configs.get(0).getFilterConditions().isEmpty());

        String exitJson = (String) fast.get("exit_indicator_configs");
        assertNotNull(exitJson, "快腿没有出场指标，固定为空数组");
        List<StrategyIndicatorConfig> exits = JSON.parseArray(exitJson, StrategyIndicatorConfig.class);
        assertTrue(exits == null || exits.isEmpty(), "不能带 V46 的反向平仓出场指标");
    }

    // ─── 慢腿 ─────────────────────────────────────────────────────

    @Test
    void slowLegFieldsMatchTheBriefAndPassRealBackendValidation() {
        assertEquals(SLOW_ID, ((Number) slow.get("id")).longValue());
        assertEquals("ETH-SWAP-V015-2-SLOW", slow.get("name"));
        assertEquals("TARGET", slow.get("strategy_type"));
        assertEquals("binance", slow.get("exchange"));
        assertEquals("ETHUSDT", slow.get("symbol"));
        assertEquals("H4", slow.get("interval"));
        assertEquals("[]", slow.get("indicator_configs"));
        assertEquals("[]", slow.get("exit_indicator_configs"));
        assertEquals("AUTO", slow.get("trade_mode"));
        assertEquals("PAPER", slow.get("execution_mode"));
        assertEquals("PERCENT", slow.get("position_sizing"));
        assertDecimal("0.26", slow.get("position_ratio"));
        assertDecimal("10000", slow.get("initial_capital"));
        assertDecimal("8", slow.get("stop_loss_pct"));
        assertNull(slow.get("take_profit_pct"), "慢腿无止盈");
        assertDecimal("0.0005", slow.get("fee_rate"));
        assertEquals(2, ((Number) slow.get("leverage")).intValue());
        assertEquals(0, ((Number) slow.get("enabled")).intValue(), "默认停用");
        assertEquals(1, ((Number) slow.get("auto_trade")).intValue());
        assertEquals(0, ((Number) slow.get("pause_on_stop_loss")).intValue(), "慢腿不止损后停");
        assertEquals(0, ((Number) slow.get("ema_trailing_enabled")).intValue(),
                "ema_trailing_enabled 列默认 1，必须显式写 0，否则 EMA 止损校验不通过");
        assertEquals("live.account_id", slow.get("account_id"));
        assertEquals("live.create_by", slow.get("create_by"));

        // 以 validateTargetStrategy 为准：所有不允许的字段必须为空或 0
        for (String col : List.of("max_holding_bars", "atr_stop_multiplier", "atr_take_profit_multiplier",
                "initial_stop_multiplier", "breakeven_activation_multiplier", "trailing_activation_multiplier",
                "trailing_distance_multiplier", "atr_interval", "trailing_drop_pct", "super_trend_sl_offset_pct",
                "exit_on_opposite_vote_ratio", "take_profit_pct1", "take_profit_size1", "take_profit_pct2",
                "take_profit_size2", "take_profit_pct3", "take_profit_size3", "ema_trail_period",
                "ema_trail_lookback", "ema_trail_buffer_pct")) {
            assertNull(slow.get(col), "慢腿 " + col + " 应为空");
        }
        assertEquals(0, ((Number) slow.get("move_stop_to_breakeven_after_stage")).intValue());

        Strategy strategy = toStrategy(slow);
        assertEquals(StrategyType.TARGET, strategy.getStrategyType());
        assertEquals(KLineInterval.H4, strategy.getInterval());
        assertEquals(42L, strategy.getAccountId(), "脚本里取自 id=1 的账户，这里模拟为 42");

        // 走真实 StrategyServiceImpl.enable → validateTargetStrategy
        @SuppressWarnings("unchecked")
        ObjectProvider<IPositionService> positions = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<IExchangeAccountService> accounts = mock(ObjectProvider.class);
        IExchangeAccountService accountService = mock(IExchangeAccountService.class);
        StrategyMapper mapper = mock(StrategyMapper.class);
        StrategyDataWarmupService warmup = mock(StrategyDataWarmupService.class);
        when(accounts.getIfAvailable()).thenReturn(accountService);
        when(accountService.getById(42L)).thenReturn(ExchangeAccountVO.builder()
                .id(42L).marketType(MarketType.USDM).build());
        when(mapper.selectById(SLOW_ID)).thenReturn(strategy);
        when(positions.getIfAvailable()).thenReturn(mock(IPositionService.class));
        StrategyServiceImpl service = new StrategyServiceImpl(mapper, List.of(), warmup, positions, accounts,
                new com.vertex.service.strategy.config.TargetLiveProperties(),
                mock(com.vertex.service.strategy.mapper.TargetStateRefMapper.class),
                mock(com.vertex.service.strategy.mapper.TargetRebalanceRefMapper.class),
                mock(com.vertex.service.strategy.mapper.OrderRefMapper.class));

        assertDoesNotThrow(() -> service.enable(SLOW_ID), "慢腿字段应能通过后端 TARGET 校验");
        assertEquals(1, strategy.getEnabled());
        verify(warmup).warmup(org.mockito.ArgumentMatchers.eq(strategy), org.mockito.ArgumentMatchers.any());

        // 校验确实在生效：任一带入不该有的值都会被拒绝
        Strategy bad = toStrategy(slow);
        bad.setEnabled(0);
        bad.setTakeProfitPct(new BigDecimal("5"));
        when(mapper.selectById(SLOW_ID)).thenReturn(bad);
        assertThrows(BizException.class, () -> service.enable(SLOW_ID));

        Strategy badEma = toStrategy(slow);
        badEma.setEnabled(0);
        badEma.setEmaTrailingEnabled(1);
        when(mapper.selectById(SLOW_ID)).thenReturn(badEma);
        assertThrows(BizException.class, () -> service.enable(SLOW_ID));
    }

    // ─── 解析工具 ─────────────────────────────────────────────────

    private static void assertDecimal(String expected, Object actual) {
        assertNotNull(actual, () -> "actual is null, expected " + expected);
        BigDecimal value = actual instanceof BigDecimal d ? d : new BigDecimal(actual.toString());
        assertEquals(0, new BigDecimal(expected).compareTo(value),
                () -> "期望 " + expected + "，实际 " + actual);
    }

    private static BigDecimal decimal(Object value) {
        if (value == null) {
            return null;
        }
        return value instanceof BigDecimal d ? d : new BigDecimal(value.toString());
    }

    private static Strategy toStrategy(Map<String, Object> row) {
        Strategy s = new Strategy();
        s.setId(((Number) row.get("id")).longValue());
        s.setName((String) row.get("name"));
        s.setDescription((String) row.get("description"));
        s.setExchange((String) row.get("exchange"));
        s.setSymbol((String) row.get("symbol"));
        s.setInterval(KLineInterval.valueOf((String) row.get("interval")));
        s.setStrategyType(StrategyType.valueOf((String) row.get("strategy_type")));
        s.setIndicatorConfigs((String) row.get("indicator_configs"));
        s.setExitIndicatorConfigs((String) row.get("exit_indicator_configs"));
        s.setEnabled(intValue(row.get("enabled")));
        s.setAutoTrade(intValue(row.get("auto_trade")));
        s.setMinSignalStrength(intValue(row.get("min_signal_strength")));
        s.setTradeMode(TradeMode.valueOf((String) row.get("trade_mode")));
        s.setExecutionMode(ExecutionMode.valueOf((String) row.get("execution_mode")));
        s.setAccountId(42L);
        s.setPositionSizing(PositionSizing.valueOf((String) row.get("position_sizing")));
        s.setPositionRatio(decimal(row.get("position_ratio")));
        s.setInitialCapital(decimal(row.get("initial_capital")));
        s.setStopLossPct(decimal(row.get("stop_loss_pct")));
        s.setTakeProfitPct(decimal(row.get("take_profit_pct")));
        s.setFeeRate(decimal(row.get("fee_rate")));
        s.setLeverage(intValue(row.get("leverage")));
        s.setMarginType(MarginType.valueOf((String) row.get("margin_type")));
        s.setMaxHoldingBars(intValue(row.get("max_holding_bars")));
        s.setAtrStopMultiplier(decimal(row.get("atr_stop_multiplier")));
        s.setAtrTakeProfitMultiplier(decimal(row.get("atr_take_profit_multiplier")));
        s.setInitialStopMultiplier(decimal(row.get("initial_stop_multiplier")));
        s.setBreakevenActivationMultiplier(decimal(row.get("breakeven_activation_multiplier")));
        s.setTrailingActivationMultiplier(decimal(row.get("trailing_activation_multiplier")));
        s.setTrailingDistanceMultiplier(decimal(row.get("trailing_distance_multiplier")));
        s.setAtrInterval(row.get("atr_interval") == null ? null
                : KLineInterval.valueOf((String) row.get("atr_interval")));
        s.setTrailingDropPct(decimal(row.get("trailing_drop_pct")));
        s.setSuperTrendSlOffsetPct(decimal(row.get("super_trend_sl_offset_pct")));
        s.setExitOnOppositeVoteRatio(decimal(row.get("exit_on_opposite_vote_ratio")));
        s.setPauseOnStopLoss(intValue(row.get("pause_on_stop_loss")));
        s.setTakeProfitPct1(decimal(row.get("take_profit_pct1")));
        s.setTakeProfitSize1(decimal(row.get("take_profit_size1")));
        s.setTakeProfitPct2(decimal(row.get("take_profit_pct2")));
        s.setTakeProfitSize2(decimal(row.get("take_profit_size2")));
        s.setTakeProfitPct3(decimal(row.get("take_profit_pct3")));
        s.setTakeProfitSize3(decimal(row.get("take_profit_size3")));
        s.setMoveStopToBreakevenAfterStage(intValue(row.get("move_stop_to_breakeven_after_stage")));
        s.setEmaTrailPeriod(intValue(row.get("ema_trail_period")));
        s.setEmaTrailLookback(intValue(row.get("ema_trail_lookback")));
        s.setEmaTrailBufferPct(decimal(row.get("ema_trail_buffer_pct")));
        s.setEmaTrailingEnabled(intValue(row.get("ema_trailing_enabled")));
        s.setCreateBy(7L);
        s.setDeleted(intValue(row.get("deleted")));
        return s;
    }

    private static Integer intValue(Object value) {
        return value == null ? null : ((Number) value).intValue();
    }

    private static List<Map<String, Object>> parseInserts(String sql) {
        Pattern pattern = Pattern.compile(
                "INSERT INTO stg_strategy \\((.*?)\\)\\s*SELECT\\s+(.*?)\\s+FROM stg_strategy live\\s+WHERE live\\.id = 1",
                Pattern.DOTALL);
        Matcher matcher = pattern.matcher(sql);
        List<Map<String, Object>> rows = new ArrayList<>();
        while (matcher.find()) {
            List<String> columns = splitTopLevel(stripComments(matcher.group(1)));
            List<String> values = splitTopLevel(stripComments(matcher.group(2)));
            assertEquals(columns.size(), values.size(), "INSERT 列数和 SELECT 值个数应一致");
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 0; i < columns.size(); i++) {
                row.put(columns.get(i).replace("`", "").trim(), parseLiteral(values.get(i)));
            }
            rows.add(row);
        }
        return rows;
    }

    private static String stripComments(String sql) {
        return sql.replaceAll("(?m)--[^\\n]*", "");
    }

    /** 按顶层逗号切分（忽略单引号字符串里的逗号） */
    private static List<String> splitTopLevel(String text) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\'') {
                if (inQuote && i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                    current.append("''");
                    i++;
                    continue;
                }
                inQuote = !inQuote;
                current.append(c);
            } else if (c == ',' && !inQuote) {
                parts.add(current.toString().trim());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (current.toString().trim().length() > 0) {
            parts.add(current.toString().trim());
        }
        return parts;
    }

    private static Object parseLiteral(String raw) {
        String v = raw.trim();
        if (v.equalsIgnoreCase("NULL")) {
            return null;
        }
        if (v.startsWith("'") && v.endsWith("'")) {
            return v.substring(1, v.length() - 1).replace("''", "'");
        }
        if (v.startsWith("live.")) {
            return v;
        }
        if (v.equals("@fast_id")) {
            return FAST_ID;
        }
        if (v.equals("@slow_id")) {
            return SLOW_ID;
        }
        if (v.equals("@now")) {
            return "@now";
        }
        if (v.matches("-?\\d+")) {
            return Long.parseLong(v);
        }
        if (v.matches("-?\\d+\\.\\d+")) {
            return new BigDecimal(v);
        }
        throw new IllegalStateException("无法解析 SQL 字面量: " + raw);
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        int from = 0;
        while ((from = text.indexOf(needle, from)) >= 0) {
            count++;
            from += needle.length();
        }
        return count;
    }
}
