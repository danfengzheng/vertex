package com.vertex.service.order.support;

import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.vertex.api.usersetting.IUserSettingService;
import com.vertex.common.core.crypto.AesGcmCryptoService;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.cache.ExchangeSymbolCache;
import com.vertex.service.order.client.BinanceFuturesClient;
import com.vertex.service.order.mapper.ExchangeAccountMapper;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.notify.CompositeTradeNotifier;
import com.vertex.service.order.notify.TradeNotifier;
import com.vertex.service.order.service.impl.FuturesCloseService;
import com.vertex.service.order.task.StopLossTakeProfitTask;
import com.vertex.service.order.task.SymbolSyncTask;
import com.vertex.service.quote.store.KLineStore;
import okhttp3.OkHttpClient;
import org.apache.ibatis.reflection.MetaObject;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Primary;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 实盘交易测试底座：order-service 的真实 bean（含定时任务）+ 真实 Spring 事务 + H2 + {@link FakeBinance}。
 * {@link #restart()} 用同一个数据库和交易所换一套全新的服务对象（空缓存），模拟进程重启。
 * <p>
 * 本类放在 com.vertex 包下，不能加 @Configuration（正式应用会扫描整个 com.vertex）。
 */
public final class LiveHarness implements AutoCloseable {

    public static final Long ACCOUNT_ID = 3L;

    public final FakeBinance fake;
    public final CrashOnWrite crash = new CrashOnWrite();
    /** 通知渠道收到的内容："FILLED:订单号" 或 "阶段:说明" */
    public final List<String> notifications = new CopyOnWriteArrayList<>();
    public volatile BigDecimal maxTradeCapital;
    /** 本地 K 线里的现货价；null 表示与假币安的合约价相同 */
    public volatile BigDecimal spotPrice;
    /** true = 本地没有现货行情 */
    public volatile boolean spotMissing;
    /** 本地 K 线历史（新的在前），用于算 ATR；null 表示只有最新一根，ATR 算不出来 */
    public volatile List<KLine> klineHistory;
    /** 交易设置表的覆盖值；默认没有，全部用启动参数。重启后保持 */
    public volatile com.vertex.api.config.TradingOverrides overrides = com.vertex.api.config.TradingOverrides.NONE;
    private boolean slippage;
    private boolean tpMaker;
    public final DataSource dataSource;
    public final JdbcTemplate jdbc;
    private final boolean targetLive;
    private ConfigurableApplicationContext context;

    public LiveHarness() {
        this(new FakeBinance(), true);
    }

    public LiveHarness(FakeBinance fake, boolean targetLive) {
        this.fake = fake;
        this.targetLive = targetLive;
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:live-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", "");
        this.dataSource = ds;
        this.jdbc = new JdbcTemplate(ds);
        new ResourceDatabasePopulator(new ClassPathResource("live-schema.sql")).execute(ds);
        this.context = start();
        ExchangeAccount account = new ExchangeAccount();
        account.setId(ACCOUNT_ID);
        account.setName("futures");
        account.setExchange("binance");
        account.setMarketType(MarketType.USDM);
        account.setApiKey("test-key");
        account.setApiSecret(FakeBinance.API_SECRET);
        account.setStatus(1);
        bean(ExchangeAccountMapper.class).insert(account);
    }

    @EnableAutoConfiguration
    @ComponentScan(basePackages = {
            "com.vertex.service.order.service.impl",
            "com.vertex.service.order.task",
            "com.vertex.service.order.config",
            "com.vertex.service.order.cache",
            "com.vertex.service.order.client",
            "com.vertex.service.order.notify",
    }, excludeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
            classes = {SymbolSyncTask.class, FuturesCloseService.class, ExchangeSymbolCache.class}))
    @MapperScan("com.vertex.service.order.mapper")
    static class App {
        @Bean
        MetaObjectHandler testMetaObjectHandler() {
            // 与 admin-web 的填充器一致：时间按 UTC
            return new MetaObjectHandler() {
                @Override
                public void insertFill(MetaObject metaObject) {
                    LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
                    strictInsertFill(metaObject, "createTime", LocalDateTime.class, now);
                    strictInsertFill(metaObject, "updateTime", LocalDateTime.class, now);
                }

                @Override
                public void updateFill(MetaObject metaObject) {
                    setFieldValByName("updateTime", LocalDateTime.now(ZoneOffset.UTC), metaObject);
                }
            };
        }
    }

    private ConfigurableApplicationContext start() {
        ConfigurableApplicationContext started = run();
        // 止损止盈由测试显式触发：停掉后台线程（会等启动时那一轮跑完），避免与断言并发
        started.getBean(StopLossTakeProfitTask.class).stop();
        if (slippage) started.getBean(com.vertex.service.order.config.TradingProperties.class)
                .getSlippage().setEnabled(true);
        // 挂单对账同样由测试显式触发
        started.getBean(com.vertex.service.order.task.TpMakerTask.class).stop();
        return started;
    }

    private ConfigurableApplicationContext run() {
        return new SpringApplicationBuilder(App.class)
                .web(WebApplicationType.NONE)
                .bannerMode(org.springframework.boot.Banner.Mode.OFF)
                .initializers(c -> register((GenericApplicationContext) c))
                .run("--vertex.trading.enabled=true",
                        "--vertex.trading.target-live-enabled=" + targetLive,
                        "--vertex.trading.tp-maker-live-enabled=" + tpMaker,
                        "--spring.main.allow-circular-references=false",
                        "--logging.level.root=" + System.getProperty("harness.log", "ERROR"));
    }

    private void register(GenericApplicationContext c) {
        c.registerBean(DataSource.class, () -> dataSource);
        c.registerBean(com.vertex.api.config.ITradingConfig.class, () -> () -> overrides);
        c.registerBean(CrashOnWrite.class, () -> crash);
        c.registerBean("fakeHttpClient", OkHttpClient.class,
                () -> new OkHttpClient.Builder().addInterceptor(fake).build(), d -> d.setPrimary(true));
        c.registerBean(KLineStore.class, () -> {
            KLineStore store = mock(KLineStore.class);
            when(store.query(any(), any(), any(), any(), any(), anyInt(), anyBoolean())).thenAnswer(inv -> {
                int limit = inv.getArgument(5);
                if (limit > 1 && klineHistory != null) return klineHistory;
                return spotMissing ? List.of() : List.of(KLine.builder().openTime(System.currentTimeMillis())
                        .close(spotPrice != null ? spotPrice : fake.price).build());
            });
            return store;
        });
        c.registerBean(AesGcmCryptoService.class, () -> {
            AesGcmCryptoService crypto = mock(AesGcmCryptoService.class);
            when(crypto.decrypt(any())).thenAnswer(inv -> inv.getArgument(0));
            return crypto;
        });
        c.registerBean(ExchangeSymbolCache.class, () -> mock(ExchangeSymbolCache.class));
        c.registerBean(IUserSettingService.class, () -> {
            IUserSettingService settings = mock(IUserSettingService.class);
            when(settings.getMaxTradeCapital(any())).thenAnswer(inv -> maxTradeCapital);
            return settings;
        });
        c.registerBean("noSleepCloseService", FuturesCloseService.class,
                () -> com.vertex.service.order.service.impl.NoSleepFuturesCloseService.create(c.getBean(BinanceFuturesClient.class),
                        c.getBean(PositionMapper.class), c.getBean(CompositeTradeNotifier.class)));
        c.registerBean(TradeNotifier.class, () -> new TradeNotifier() {
            @Override
            public String type() {
                return "test";
            }

            @Override
            public void notifyOrderCreated(Order order, Strategy strategy) {
            }

            @Override
            public void notifyOrderFilled(Order order) {
                notifications.add("FILLED:" + order.getClientOrderId());
            }

            @Override
            public void notifyCloseFailure(Order order, String stage, String message) {
                notifications.add(stage + ":" + message);
            }
        });
    }

    /** 打开滑点保护：带信号价的开仓单转成限价单；重启后保持 */
    public void enableSlippage() {
        slippage = true;
        bean(com.vertex.service.order.config.TradingProperties.class).getSlippage().setEnabled(true);
    }

    /** 全局闸门 vertex.trading.tp-maker-live-enabled；重启后保持 */
    public void tpMakerGate(boolean on) {
        tpMaker = on;
        bean(com.vertex.service.order.config.TradingProperties.class).setTpMakerLiveEnabled(on);
    }

    public <T> T bean(Class<T> type) {
        return context.getBean(type);
    }

    public ConfigurableApplicationContext context() {
        return context;
    }

    /** MyBatis-Plus 按配置对象把 GlobalConfig 存在静态表里，不删掉的话反复建上下文会撑满堆 */
    private void closeContext() {
        Object configuration = context.getBean(org.apache.ibatis.session.SqlSessionFactory.class).getConfiguration();
        context.close();
        try {
            java.lang.reflect.Field field = com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils.class
                    .getDeclaredField("GLOBAL_CONFIG");
            field.setAccessible(true);
            ((java.util.Map<?, ?>) field.get(null)).remove(Integer.toHexString(configuration.hashCode()));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    public void restart() {
        closeContext();
        crash.arm(-1, false);
        fake.beforeHandle = c -> {};
        fake.afterHandle = c -> {};
        context = start();
    }

    @Override
    public void close() {
        closeContext();
        jdbc.execute("SHUTDOWN");
    }

    public Strategy insert(Strategy strategy) {
        bean(StrategyRefMapper.class).insert(strategy);
        return strategy;
    }

    /** 默认的实盘慢腿：ETHUSDT，仓位 26%，杠杆 2，止损 8% */
    public static Strategy liveTarget(long id) {
        Strategy s = new Strategy();
        s.setId(id);
        s.setName("slow-" + id);
        s.setExchange("binance");
        s.setSymbol("ETHUSDT");
        s.setInterval(KLineInterval.H4);
        s.setStrategyType(StrategyType.TARGET);
        s.setIndicatorConfigs("[]");
        s.setEnabled(1);
        s.setAutoTrade(1);
        s.setTradeMode(TradeMode.AUTO);
        s.setExecutionMode(ExecutionMode.LIVE);
        s.setAccountId(ACCOUNT_ID);
        s.setPositionSizing(PositionSizing.PERCENT);
        s.setPositionRatio(new BigDecimal("0.26"));
        s.setInitialCapital(new BigDecimal("10000"));
        s.setStopLossPct(new BigDecimal("8"));
        s.setFeeRate(new BigDecimal("0.0005"));
        s.setLeverage(2);
        s.setMarginType(MarginType.ISOLATED);
        s.setCreateBy(1L);
        // 这两列在页面创建时总有值
        s.setPauseOnStopLoss(0);
        s.setEmaTrailingEnabled(0);
        return s;
    }

    /** 把所有订单的创建时间往前拨，越过“10 秒内查不到不算不存在” */
    public void ageOrders() {
        jdbc.update("UPDATE trd_order SET create_time = DATEADD('MINUTE', -5, create_time),"
                + " update_time = DATEADD('MINUTE', -5, update_time)");
    }

    public void clearBackoff() {
        jdbc.update("UPDATE stg_target_state SET next_retry_time = NULL");
    }
}
