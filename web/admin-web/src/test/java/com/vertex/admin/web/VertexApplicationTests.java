package com.vertex.admin.web;

import com.vertex.service.order.task.FuturesOrderFillTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 整个应用的启动测试。默认不运行：它要连数据库，而 application-dev.yaml 指向开发者本机的 vertex 库
 * （线上数据副本），用它启动会写库，甚至恢复实盘策略。
 *
 * <p>只有显式设置环境变量 {@code VERTEX_TEST_DB_URL}（专用测试库，库名不能是 vertex）时才运行，
 * 账号取 {@code VERTEX_TEST_DB_USERNAME} / {@code VERTEX_TEST_DB_PASSWORD}。
 * 运行时交易、行情源、通知、链上分析、套利、AI 等对外模块一律关闭。
 */
@EnabledIfEnvironmentVariable(named = VertexApplicationTests.DB_URL, matches = ".+")
@SpringBootTest(properties = {
		"vertex.trading.enabled=false",
		"vertex.trading.target-live-enabled=false",
		"vertex.trading.telegram.enabled=false",
		"vertex.trading.telegram.bot-token=",
		"vertex.trading.telegram.chat-id=",
		// vertex.strategy.enabled=false 时应用起不来（原有依赖）；行情源和交易都已关闭，策略拿不到数据也下不了单
		"vertex.strategy.telegram.enabled=false",
		"vertex.strategy.telegram.bot-token=",
		"vertex.strategy.telegram.chat-id=",
		"vertex.chain.enabled=false",
		"vertex.chain.telegram.enabled=false",
		"vertex.chain.telegram.bot-token=",
		"vertex.chain.telegram.chat-id=",
		"vertex.farb.enabled=false",
		"vertex.mm.enabled=false",
		"vertex.ai.enabled=false",
		"vertex.quote.exchange.binance.enabled=false",
		"vertex.quote.exchange.okx.enabled=false",
		"vertex.quote.volume-surge.enabled=false",
		// ws-watchdog 不能关（它的配置类是告警器的依赖），清空凭据即不发消息
		"vertex.quote.ws-watchdog.telegram-bot-token=",
		"vertex.quote.ws-watchdog.telegram-chat-id=",
		"vertex.quote.kline-check.enabled=false",
		"vertex.web-watchdog.enabled=false",
		// 测试专用密钥：解不开任何真实的交易所密钥
		"vertex.crypto.key=dGVzdC1vbmx5LWtleS0wMTIzNDU2Nzg5LWFiY2RlZiE="
})
class VertexApplicationTests {

	static final String DB_URL = "VERTEX_TEST_DB_URL";

	/** OrderController 强依赖它，而交易模块关闭时它不注册 */
	@MockBean
	FuturesOrderFillTask futuresOrderFillTask;

	private static final Pattern MYSQL_URL = Pattern.compile("^jdbc:mysql://[^/?]+/([A-Za-z0-9_]+)(\\?.*)?$");

	@DynamicPropertySource
	static void dedicatedDatabase(DynamicPropertyRegistry registry) throws IOException {
		String url = requireDedicated(System.getenv(DB_URL));
		String rocksDir = Files.createTempDirectory("vertex-context-test").toString();
		registry.add("spring.datasource.url", () -> url);
		registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("VERTEX_TEST_DB_USERNAME", ""));
		registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("VERTEX_TEST_DB_PASSWORD", ""));
		registry.add("vertex.strategy.rocksdb.data-dir", () -> rocksDir + "/strategy");
		registry.add("vertex.quote.rocksdb.data-dir", () -> rocksDir + "/quote");
	}

	/** 库名为 vertex、或认不出库名时拒绝运行。 */
	static String requireDedicated(String url) {
		Matcher m = MYSQL_URL.matcher(url == null ? "" : url.trim());
		if (!m.matches() || "vertex".equalsIgnoreCase(m.group(1))) {
			throw new IllegalStateException(DB_URL + " 必须是专用测试库的 jdbc:mysql 地址，库名不能是 vertex");
		}
		return url.trim();
	}

	@Test
	void contextLoads() {
	}

}
