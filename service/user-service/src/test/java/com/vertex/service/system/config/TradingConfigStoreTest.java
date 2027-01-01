package com.vertex.service.system.config;

import com.vertex.api.config.TradingOverrides;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/** 内存快照：默认值、缺表、断库、损坏值、读取不查库 */
class TradingConfigStoreTest {

    /** 空表：每一项都返回调用方给的 yaml 值 */
    private static void assertAllYaml(TradingOverrides c) {
        for (boolean yaml : new boolean[]{true, false}) {
            assertEquals(yaml, c.tpMakerLive(yaml));
            assertEquals(yaml, c.targetLive(yaml));
            assertEquals(yaml, c.realtimeStop(yaml));
            assertEquals(!yaml, c.tpMakerLiveKnownOff(yaml));
        }
        BigDecimal outOfRange = new BigDecimal("99");
        assertSame(outOfRange, c.realtimeTpMaxPullbackPct(outOfRange));
        assertSame(outOfRange, c.maxSlippagePct(outOfRange));
        assertSame(outOfRange, c.limitPricePct(outOfRange));
        assertEquals(0, c.minEvalIntervalMs(0));
        assertEquals("yaml-token", c.botToken("yaml-token"));
        assertNull(c.botToken(null));
        assertEquals("yaml-chat", c.chatId("yaml-chat"));
    }

    @Test
    void emptyTableMeansYamlEverywhere() {
        try (var s = new TradingConfigTestSupport(true)) {
            s.store.refresh();
            assertAllYaml(s.store.current());
        }
    }

    @Test
    void missingTableMeansYamlAndPicksUpTheTableLater() {
        try (var s = new TradingConfigTestSupport(false)) {
            s.store.refresh();
            assertAllYaml(s.store.current());
            s.createTables();
            insert(s, "trading.target-live-enabled", "true");
            s.store.refresh();
            assertTrue(s.store.current().targetLive(false));
        }
    }

    private static void insert(TradingConfigTestSupport s, String key, String value) {
        s.jdbc.update("INSERT INTO sys_config (config_key, config_value, version) VALUES (?, ?, 1)", key, value);
    }

    @Test
    void neverLoadedKeepsLiveSwitchesOffButNotKnownOff() {
        try (var s = new TradingConfigTestSupport(true)) {
            s.down = true;
            s.store.refresh();
            TradingOverrides c = s.store.current();
            assertTrue(c.gatesUnknown());
            assertFalse(c.tpMakerLive(true));
            assertFalse(c.targetLive(true));
            assertFalse(c.tpMakerLiveKnownOff(true), "不能据此撤单");
            assertTrue(c.realtimeStop(true));
            assertEquals(5000, c.minEvalIntervalMs(5000));
            s.down = false;
            s.store.refresh();
            assertFalse(s.store.current().gatesUnknown());
            assertTrue(s.store.current().targetLive(true));
        }
    }

    @Test
    void databaseFailureAfterLoadingKeepsTheLastSnapshot() {
        try (var s = new TradingConfigTestSupport(true)) {
            insert(s, "trading.tp-maker-live-enabled", "true");
            insert(s, "strategy.min-eval-interval-ms", "2000");
            s.store.refresh();
            s.down = true;
            s.store.refresh();
            assertTrue(s.store.current().tpMakerLive(false));
            assertEquals(2000, s.store.current().minEvalIntervalMs(5000));
        }
    }

    /** 加载过之后表没了属于故障，不能退回 yaml */
    @Test
    void tableDisappearingAfterLoadingKeepsTheLastSnapshot() {
        try (var s = new TradingConfigTestSupport(true)) {
            insert(s, "trading.target-live-enabled", "false");
            s.store.refresh();
            s.jdbc.execute("DROP TABLE sys_config");
            s.store.refresh();
            assertFalse(s.store.current().targetLive(true));
        }
    }

    @Test
    void corruptedValuesFallBackAndLiveSwitchesGoOff() {
        try (var s = new TradingConfigTestSupport(true)) {
            insert(s, "trading.tp-maker-live-enabled", "yes");
            insert(s, "trading.target-live-enabled", "TRUE ");
            insert(s, "trading.realtime-stop-enabled", "0");
            insert(s, "trading.slippage.max-slippage-pct", "abc");
            insert(s, "trading.slippage.limit-price-pct", "50");
            insert(s, "strategy.min-eval-interval-ms", "1");
            insert(s, "telegram.bot-token", "not-a-ciphertext");
            insert(s, "unknown.key", "x");
            s.store.refresh();
            TradingOverrides c = s.store.current();
            assertFalse(c.tpMakerLive(true));
            assertTrue(c.tpMakerLiveKnownOff(true), "损坏按关处理");
            assertFalse(c.targetLive(true));
            assertTrue(c.realtimeStop(true));
            assertEquals(new BigDecimal("1.0"), c.maxSlippagePct(new BigDecimal("1.0")));
            assertEquals(new BigDecimal("0.5"), c.limitPricePct(new BigDecimal("0.5")));
            assertEquals(5000, c.minEvalIntervalMs(5000));
            assertEquals("yaml", c.botToken("yaml"));
        }
    }

    @Test
    void readingNeverTouchesTheDatabase() {
        try (var s = new TradingConfigTestSupport(true)) {
            insert(s, "telegram.chat-id", "42");
            s.store.refresh();
            int before = s.connections.get();
            s.down = true;
            for (int i = 0; i < 1000; i++) {
                assertEquals("42", s.store.current().chatId(null));
            }
            assertEquals(before, s.connections.get());
        }
    }

    @Test
    void epochAdvancesOnlyWhenTheRealtimeSwitchChanges() {
        try (var s = new TradingConfigTestSupport(true)) {
            s.store.refresh();
            long start = s.store.current().realtimeStopEpoch();
            insert(s, "telegram.chat-id", "42");
            s.store.refresh();
            assertEquals(start, s.store.current().realtimeStopEpoch());
            insert(s, "trading.realtime-stop-enabled", "false");
            s.store.refresh();
            s.store.refresh();
            assertEquals(start + 1, s.store.current().realtimeStopEpoch());
        }
    }

    @Test
    void periodicRefreshPicksUpChanges() throws InterruptedException {
        try (var s = new TradingConfigTestSupport(true)) {
            s.store.start();
            try {
                insert(s, "telegram.chat-id", "42");
                long deadline = System.currentTimeMillis() + 8000;
                while (s.store.current().telegramChatId() == null && System.currentTimeMillis() < deadline) {
                    Thread.sleep(100);
                }
                assertEquals("42", s.store.current().telegramChatId());
            } finally {
                s.store.stop();
            }
        }
    }
}
