package com.vertex.service.system.config;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.sun.net.httpserver.HttpServer;
import com.vertex.api.config.ITargetLivePositionCounter;
import com.vertex.api.config.TradingConfigDefaults;
import com.vertex.common.core.context.UserContext;
import com.vertex.common.core.crypto.AesGcmCryptoService;
import com.vertex.common.core.crypto.CryptoProperties;
import com.vertex.model.dto.system.TradingConfigSaveDTO;
import com.vertex.model.vo.system.TradingConfigVO;
import com.vertex.service.system.mapper.SysConfigHistoryMapper;
import com.vertex.service.system.mapper.SysConfigMapper;
import com.vertex.service.system.mapper.UserMapper;
import com.vertex.service.system.service.impl.TradingConfigAdminService;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.mockito.Mockito.mock;

/** H2 上的真实 mapper、快照和管理服务；V58 的建表语句原样执行 */
class TradingConfigTestSupport implements AutoCloseable {

    static final String TOKEN = "123456:SECRET-token_abcdWXYZ";

    final DriverManagerDataSource h2 = new DriverManagerDataSource(
            "jdbc:h2:mem:cfg-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    final AtomicInteger connections = new AtomicInteger();
    volatile boolean down;
    final DelegatingDataSource dataSource = new DelegatingDataSource(h2) {
        @Override
        public Connection getConnection() throws SQLException {
            connections.incrementAndGet();
            if (down) throw new SQLException("db down", "08001");
            return super.getConnection();
        }
    };
    final JdbcTemplate jdbc = new JdbcTemplate(h2);
    SysConfigMapper mapper;
    SysConfigHistoryMapper historyMapper;
    AesGcmCryptoService crypto;
    TradingConfigStore store;
    TradingConfigAdminService admin;
    final Map<String, String> yaml = new HashMap<>(Map.of(
            "trading.tp-maker-live-enabled", "false",
            "trading.target-live-enabled", "false",
            "trading.realtime-stop-enabled", "true",
            "trading.realtime-tp-max-pullback-pct", "0.1",
            "trading.slippage.max-slippage-pct", "1.0",
            "trading.slippage.limit-price-pct", "0.5",
            "strategy.min-eval-interval-ms", "5000"));
    volatile TradingConfigDefaults.Telegram yamlTelegram;
    volatile ITargetLivePositionCounter counter = () -> 2;

    /** 假 Telegram */
    final HttpServer telegram;
    final List<String> telegramRequests = new CopyOnWriteArrayList<>();
    volatile int telegramStatus = 200;

    TradingConfigTestSupport(boolean withTables) {
        try {
            telegram = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        telegram.createContext("/", exchange -> {
            telegramRequests.add(exchange.getRequestURI() + " "
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            // 模拟会回显请求地址的代理
            byte[] body = exchange.getRequestURI().toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(telegramStatus, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        telegram.start();
        // H2 对空库的缺表用另一个错误码；真实库里总有别的表，这里也放一张
        jdbc.execute("CREATE TABLE other_table (id INT)");
        if (withTables) createTables();
        build(key());
        UserContext.set(1L, "admin", 0);
    }

    static String key() {
        return Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes());
    }

    String apiUrl() {
        return "http://127.0.0.1:" + telegram.getAddress().getPort();
    }

    void createTables() {
        try {
            String sql = Files.readString(Path.of("../../sql/V58_trading_config.sql"));
            for (String statement : sql.split(";\\s*\\n")) {
                int start = statement.indexOf("CREATE TABLE");
                if (start < 0) continue;
                String create = statement.substring(start);
                jdbc.execute(create.substring(0, create.lastIndexOf(") ENGINE") + 1));
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    void build(String cryptoKey) {
        CryptoProperties properties = new CryptoProperties();
        properties.setKey(cryptoKey);
        crypto = new AesGcmCryptoService(properties);
        try {
            MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(dataSource);
            factory.setTransactionFactory(new SpringManagedTransactionFactory());
            MybatisConfiguration configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            configuration.addMapper(SysConfigMapper.class);
            configuration.addMapper(SysConfigHistoryMapper.class);
            factory.setConfiguration(configuration);
            SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());
            mapper = session.getMapper(SysConfigMapper.class);
            historyMapper = session.getMapper(SysConfigHistoryMapper.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        store = new TradingConfigStore(mapper, crypto);
        TradingConfigDefaults defaults = new TradingConfigDefaults() {
            @Override
            public Map<String, String> values() {
                return yaml;
            }

            @Override
            public Telegram telegram() {
                return yamlTelegram;
            }
        };
        admin = new TradingConfigAdminService(mapper, historyMapper, mock(UserMapper.class), crypto, store,
                provider(() -> defaults), provider(() -> counter), new DataSourceTransactionManager(dataSource));
    }

    private static <T> ObjectProvider<T> provider(java.util.function.Supplier<T> value) {
        return new ObjectProvider<>() {
            @Override
            public T getObject() {
                return value.get();
            }

            @Override
            public T getIfAvailable() {
                return value.get();
            }

            @Override
            public T getObject(Object... args) {
                return value.get();
            }

            @Override
            public T getIfUnique() {
                return value.get();
            }

            @Override
            public Stream<T> orderedStream() {
                return Stream.of(value.get());
            }
        };
    }

    static TradingConfigSaveDTO.Item item(String key, String value, int version) {
        TradingConfigSaveDTO.Item item = new TradingConfigSaveDTO.Item();
        item.setKey(key);
        item.setValue(value);
        item.setVersion(version);
        return item;
    }

    int version(String key) {
        return admin.get().getItems().stream().filter(i -> i.getKey().equals(key))
                .findFirst().orElseThrow().getVersion();
    }

    TradingConfigVO.Item view(String key) {
        return admin.get().getItems().stream().filter(i -> i.getKey().equals(key)).findFirst().orElseThrow();
    }

    TradingConfigVO save(boolean confirm, TradingConfigSaveDTO.Item... items) {
        TradingConfigSaveDTO dto = new TradingConfigSaveDTO();
        dto.setItems(List.of(items));
        dto.setConfirm(confirm);
        return admin.save(dto);
    }

    TradingConfigVO set(String key, String value) {
        return save(true, item(key, value, version(key)));
    }

    TradingConfigVO reset(String key, boolean confirm) {
        TradingConfigSaveDTO.Item item = item(key, null, version(key));
        item.setReset(true);
        return save(confirm, item);
    }

    long historyCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM sys_config_history", Long.class);
    }

    @Override
    public void close() {
        UserContext.clear();
        telegram.stop(0);
        jdbc.execute("SHUTDOWN");
    }
}
