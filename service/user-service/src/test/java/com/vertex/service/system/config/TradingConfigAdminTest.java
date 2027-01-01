package com.vertex.service.system.config;

import com.vertex.common.core.context.UserContext;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.system.TradingConfigSaveDTO;
import com.vertex.model.vo.system.TradingConfigTestVO;
import com.vertex.model.vo.system.TradingConfigVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static com.vertex.service.system.config.TradingConfigTestSupport.TOKEN;
import static com.vertex.service.system.config.TradingConfigTestSupport.item;
import static org.junit.jupiter.api.Assertions.*;

/** 保存接口：权限、范围、整批、版本、确认标记、密钥、恢复默认、测试消息 */
@ExtendWith(OutputCaptureExtension.class)
class TradingConfigAdminTest {

    private static final String TP = "trading.tp-maker-live-enabled";
    private static final String TARGET = "trading.target-live-enabled";
    private static final String REALTIME = "trading.realtime-stop-enabled";
    private static final String MAX = "trading.slippage.max-slippage-pct";
    private static final String LIMIT = "trading.slippage.limit-price-pct";
    private static final String PULLBACK = "trading.realtime-tp-max-pullback-pct";
    private static final String INTERVAL = "strategy.min-eval-interval-ms";
    private static final String BOT = "telegram.bot-token";
    private static final String CHAT = "telegram.chat-id";

    private TradingConfigTestSupport s;

    @BeforeEach
    void setUp() {
        s = new TradingConfigTestSupport(true);
        s.store.refresh();
    }

    @AfterEach
    void tearDown() {
        s.close();
    }

    @Test
    void onlyAdministratorsMayReadSaveOrTest() {
        UserContext.set(2L, "user", 1);
        assertEquals(403, assertThrows(BizException.class, () -> s.admin.get()).getCode());
        TradingConfigSaveDTO dto = new TradingConfigSaveDTO();
        dto.setItems(java.util.List.of(item(CHAT, "42", 0)));
        assertEquals(403, assertThrows(BizException.class, () -> s.admin.save(dto)).getCode());
        assertEquals(403, assertThrows(BizException.class, () -> s.admin.sendTestMessage()).getCode());
        UserContext.clear();
        assertThrows(BizException.class, () -> s.admin.get());
        assertEquals(0, s.historyCount());
        assertTrue(s.telegramRequests.isEmpty());
    }

    @Test
    void savedValueTakesEffectImmediatelyAndIsListed() {
        TradingConfigVO vo = s.set(INTERVAL, "2000");
        assertEquals(2000, s.store.current().minEvalIntervalMs(5000));
        var item = vo.getItems().stream().filter(i -> i.getKey().equals(INTERVAL)).findFirst().orElseThrow();
        assertTrue(item.isModified());
        assertEquals("2000", item.getValue());
        assertEquals("5000", item.getDefaultValue());
        assertEquals(1, item.getVersion());
        assertEquals(1, vo.getHistory().size());
        assertNull(vo.getHistory().get(0).getOldValue());
        assertEquals("2000", vo.getHistory().get(0).getNewValue());
        assertEquals(2, vo.getTargetLivePositions());
    }

    @ParameterizedTest
    @CsvSource({
            "trading.realtime-tp-max-pullback-pct, 0, true",
            "trading.realtime-tp-max-pullback-pct, 1, true",
            "trading.realtime-tp-max-pullback-pct, -0.01, false",
            "trading.realtime-tp-max-pullback-pct, 1.01, false",
            "trading.slippage.max-slippage-pct, 5, true",
            "trading.slippage.max-slippage-pct, 5.01, false",
            "trading.slippage.max-slippage-pct, 0.09, false",
            "trading.slippage.limit-price-pct, 0.05, true",
            "trading.slippage.limit-price-pct, 0.04, false",
            "trading.slippage.limit-price-pct, 2.01, false",
            "strategy.min-eval-interval-ms, 1000, true",
            "strategy.min-eval-interval-ms, 60000, true",
            "strategy.min-eval-interval-ms, 999, false",
            "strategy.min-eval-interval-ms, 60001, false",
            "strategy.min-eval-interval-ms, 1500.5, false",
            "strategy.min-eval-interval-ms, 1e999999999, false",
            "trading.tp-maker-live-enabled, yes, false",
            "telegram.chat-id, -1001234567890, true",
            "telegram.chat-id, @my_channel, true",
            "telegram.chat-id, 'a\"b', false",
            "telegram.bot-token, abc/../def123456, false",
            "telegram.bot-token, 123456:has space_here, false",
    })
    void valuesAreValidated(String key, String value, boolean ok) {
        if (ok) {
            s.set(key, value);
            assertEquals(1, s.historyCount());
        } else {
            BizException e = assertThrows(BizException.class, () -> s.set(key, value));
            assertFalse(e.getMessage().contains(value), "错误信息不回显提交的值");
            assertEquals(0, s.historyCount());
        }
    }

    @Test
    void oneBadItemRejectsTheWholeBatch() {
        assertThrows(BizException.class, () -> s.save(true, item(CHAT, "42", 0), item(INTERVAL, "1", 0)));
        assertThrows(BizException.class, () -> s.save(true, item(CHAT, "42", 0), item("trading.enabled", "true", 0)));
        assertThrows(BizException.class, () -> s.save(true, item(CHAT, "42", 0), item(CHAT, "43", 0)));
        assertEquals(0, s.historyCount());
        assertNull(s.store.current().telegramChatId());
    }

    @Test
    void limitPriceMayNotExceedMaxSlippage() {
        assertThrows(BizException.class, () -> s.set(LIMIT, "1.5")); // yaml max 1.0
        assertThrows(BizException.class, () -> s.set(MAX, "0.4"));   // yaml limit 0.5
        s.save(true, item(LIMIT, "1.5", 0), item(MAX, "2", 0));
        // 恢复默认后 limit 1.5 > yaml max 1.0
        assertThrows(BizException.class, () -> s.reset(MAX, true));
        s.reset(LIMIT, true);
        s.reset(MAX, true);
    }

    /** yaml 本身超出范围时照用，不因此拒绝别的项 */
    @Test
    void outOfRangeYamlDoesNotBlockOtherItems() {
        s.yaml.put(MAX, "10");
        s.yaml.put(LIMIT, "20");
        s.set(CHAT, "42");
        assertEquals("20", s.view(LIMIT).getValue());
    }

    @Test
    void staleVersionIsRejectedAlsoAfterReset() {
        s.set(INTERVAL, "2000");
        BizException e = assertThrows(BizException.class, () -> s.save(true, item(INTERVAL, "3000", 0)));
        assertEquals(409, e.getCode());
        s.reset(INTERVAL, true);
        // 页面停在从未修改时的版本 0：中间改过又恢复默认，仍然算冲突
        assertEquals(409, assertThrows(BizException.class,
                () -> s.save(true, item(INTERVAL, "3000", 0))).getCode());
        assertEquals(2, s.version(INTERVAL));
        s.set(INTERVAL, "3000");
        assertEquals(3, s.version(INTERVAL));
    }

    @Test
    void conflictingBatchWritesNothing() {
        s.set(INTERVAL, "2000");
        assertThrows(BizException.class, () -> s.save(true, item(CHAT, "42", 0), item(INTERVAL, "3000", 0)));
        assertEquals(1, s.historyCount());
        assertNull(s.store.current().telegramChatId());
    }

    @Test
    void enablingLiveSwitchesNeedsConfirmation() {
        for (String key : new String[]{TP, TARGET}) {
            assertThrows(BizException.class, () -> s.save(false, item(key, "true", 0)));
            assertEquals(0, s.historyCount() % 2);
            s.save(true, item(key, "true", 0));
            // 关闭不需要确认
            s.save(false, item(key, "false", 1));
        }
        assertFalse(s.store.current().targetLive(true));
    }

    @Test
    void disablingRealtimeStopNeedsConfirmation() {
        assertThrows(BizException.class, () -> s.save(false, item(REALTIME, "false", 0)));
        assertTrue(s.store.current().realtimeStop(true));
        s.save(true, item(REALTIME, "false", 0));
        assertFalse(s.store.current().realtimeStop(true));
        s.save(false, item(REALTIME, "true", 1));
    }

    @Test
    void resetThatTurnsSomethingRiskyNeedsConfirmation() {
        s.yaml.put(TP, "true");
        s.set(TP, "false");
        assertThrows(BizException.class, () -> s.reset(TP, false));
        assertFalse(s.store.current().tpMakerLive(true));
        s.reset(TP, true);
        assertTrue(s.store.current().tpMakerLive(true));

        s.yaml.put(REALTIME, "false");
        s.save(false, item(REALTIME, "true", 0));
        assertThrows(BizException.class, () -> s.reset(REALTIME, false));
        s.reset(REALTIME, true);
    }

    @Test
    void unchangedValuesWriteNoHistory() {
        // 与默认值相同
        s.save(false, item(INTERVAL, "5000", 0), item(MAX, "1", 0), item(TP, "false", 0));
        assertEquals(0, s.historyCount());
        s.set(INTERVAL, "2000");
        s.set(INTERVAL, "2000");
        s.set(BOT, TOKEN);
        s.set(BOT, TOKEN);
        assertEquals(2, s.historyCount());
        // 默认项恢复默认、token 留空
        s.reset(CHAT, false);
        s.save(false, item(BOT, "  ", 1));
        assertEquals(2, s.historyCount());
    }

    @Test
    void resetDeletesTheRow() {
        s.set(INTERVAL, "2000");
        TradingConfigVO vo = s.reset(INTERVAL, false);
        assertEquals(0, s.jdbc.queryForObject("SELECT COUNT(*) FROM sys_config", Integer.class));
        assertEquals(5000, s.store.current().minEvalIntervalMs(5000));
        assertEquals("2000", vo.getHistory().get(0).getOldValue());
        assertNull(vo.getHistory().get(0).getNewValue());
    }

    @Test
    void tokenIsEncryptedAndNeverComesBack(CapturedOutput output) {
        TradingConfigVO vo = s.set(BOT, TOKEN);
        String stored = s.jdbc.queryForObject("SELECT config_value FROM sys_config", String.class);
        assertFalse(stored.contains("SECRET-"));
        assertEquals(TOKEN, s.crypto.decrypt(stored));
        assertEquals(TOKEN, s.store.current().botToken(null));

        var item = s.view(BOT);
        assertNull(item.getValue());
        assertNull(item.getDefaultValue());
        assertEquals("WXYZ", item.getSecretTail());
        s.set(BOT, TOKEN + "2222");
        s.reset(BOT, false);
        var history = s.jdbc.queryForList("SELECT * FROM sys_config_history").toString();
        assertTrue(history.contains("****WXYZ") && history.contains("****2222"));
        for (String text : new String[]{vo.toString(), s.admin.get().toString(), history,
                s.store.current().toString(), output.getAll()}) {
            assertFalse(text.contains("SECRET-"), text);
        }
        TradingConfigSaveDTO dto = new TradingConfigSaveDTO();
        dto.setItems(java.util.List.of(item(BOT, TOKEN, 0)));
        assertFalse(dto.toString().contains("SECRET-"));
    }

    @Test
    void yamlTelegramValuesAreNotReturned() {
        s.yamlTelegram = new com.vertex.api.config.TradingConfigDefaults.Telegram(TOKEN, "777", s.apiUrl());
        assertFalse(s.admin.get().toString().contains("SECRET-"));
        assertNull(s.view(CHAT).getValue());
    }

    @Test
    void withoutEncryptionKeyTheTokenIsNotSaved() {
        s.build(null);
        BizException e = assertThrows(BizException.class, () -> s.save(true, item(CHAT, "42", 0), item(BOT, TOKEN, 0)));
        assertFalse(e.getMessage().contains("SECRET-"));
        assertEquals(0, s.historyCount());
        assertEquals(0, s.jdbc.queryForObject("SELECT COUNT(*) FROM sys_config", Integer.class));
    }

    @Test
    void undecryptableTokenIsReportedAsBroken() {
        s.jdbc.update("INSERT INTO sys_config (config_key, config_value, version) VALUES (?, 'garbage', 1)", BOT);
        var item = s.view(BOT);
        assertTrue(item.isBroken());
        assertNull(item.getSecretTail());
        s.set(BOT, TOKEN);
        assertEquals("WXYZ", s.view(BOT).getSecretTail());
    }

    @Test
    void positionCountFailureIsReportedAsUnknownNotZero() {
        s.counter = () -> {
            throw new IllegalStateException("boom");
        };
        assertNull(s.admin.get().getTargetLivePositions());
    }

    @Test
    void withoutTablesThePageStillLoadsAndSaveIsRefused() {
        s.jdbc.execute("DROP TABLE sys_config");
        s.jdbc.execute("DROP TABLE sys_config_history");
        TradingConfigVO vo = s.admin.get();
        assertFalse(vo.isTableReady());
        assertEquals(9, vo.getItems().size());
        BizException e = assertThrows(BizException.class, () -> s.save(true, item(CHAT, "42", 0)));
        assertTrue(e.getMessage().contains("V58"), e.getMessage());
    }

    @Test
    void testMessageUsesSavedSettingsAndIsRateLimited(CapturedOutput output) throws Exception {
        s.yamlTelegram = new com.vertex.api.config.TradingConfigDefaults.Telegram("yaml-token-1", "777", s.apiUrl());
        s.set(BOT, TOKEN);
        s.set(CHAT, "42");
        var now = new long[]{0};
        org.springframework.test.util.ReflectionTestUtils.setField(s.admin, "clock",
                (java.util.function.LongSupplier) () -> now[0]);
        TradingConfigTestVO result = s.admin.sendTestMessage();
        assertTrue(result.isSuccess(), result.getMessage());
        assertTrue(s.telegramRequests.get(0).startsWith("/bot" + TOKEN + "/sendMessage chat_id=42&"),
                s.telegramRequests.get(0));
        now[0] = 9_999;
        assertThrows(BizException.class, () -> s.admin.sendTestMessage());
        assertEquals(1, s.telegramRequests.size());

        now[0] = 10_000;
        s.telegramStatus = 401;
        result = s.admin.sendTestMessage();
        assertFalse(result.isSuccess());
        assertTrue(result.getMessage().contains("401"));
        assertFalse(result.getMessage().contains("SECRET-"));

        now[0] = 20_000;
        s.telegram.stop(0);
        result = s.admin.sendTestMessage();
        assertFalse(result.isSuccess());
        assertFalse(result.getMessage().contains("SECRET-"), result.getMessage());
        assertFalse(output.getAll().contains("SECRET-"));
    }

    @Test
    void testMessageFallsBackToYamlAndReportsMissingConfig() {
        assertFalse(s.admin.sendTestMessage().isSuccess());
        org.springframework.test.util.ReflectionTestUtils.setField(s.admin, "testedAt", null);
        s.yamlTelegram = new com.vertex.api.config.TradingConfigDefaults.Telegram("yaml-token-1", "777", s.apiUrl());
        assertTrue(s.admin.sendTestMessage().isSuccess());
        assertTrue(s.telegramRequests.get(0).startsWith("/botyaml-token-1/sendMessage chat_id=777&"));
    }
}
