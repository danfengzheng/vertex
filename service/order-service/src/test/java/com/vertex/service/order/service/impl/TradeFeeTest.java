package com.vertex.service.order.service.impl;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.client.BinanceFuturesClient;
import com.vertex.service.order.client.BinanceTradeClient;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.notify.CompositeTradeNotifier;
import com.vertex.service.order.support.InMemoryDb;
import com.vertex.service.quote.store.KLineStore;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TradeFeeTest {

    private final StrategyRefMapper strategies = mock(StrategyRefMapper.class);
    private final ExchangeAccountServiceImpl accounts = mock(ExchangeAccountServiceImpl.class);
    private final BinanceFuturesClient futures = mock(BinanceFuturesClient.class);
    private final PositionMapper positionMapper = mock(PositionMapper.class);
    private final OrderMapper orderMapper = mock(OrderMapper.class);
    private final PaperTradingService paper = spy(new PaperTradingService(mock(KLineStore.class)));
    private final TradeFeeService fees = new TradeFeeService(strategies, accounts, futures);
    private TradeExecutionService trades;
    private Position position;

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), Position.class);
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), Order.class);
    }

    @BeforeEach
    void setUp() {
        PositionManagementService pm = new PositionManagementService(positionMapper, orderMapper, strategies);
        trades = new TradeExecutionService(orderMapper, strategies, accounts, paper, pm, fees,
                new OrderSettlementService(orderMapper, pm, fees, strategies),
                new FuturesCloseService(futures, positionMapper, mock(CompositeTradeNotifier.class)) {
                    @Override void sleep(long millis) {}
                },
                mock(BinanceTradeClient.class), futures, mock(CompositeTradeNotifier.class),
                new TradingProperties(), mock(KLineStore.class));

        Strategy strategy = new Strategy();
        strategy.setId(7L);
        strategy.setFeeRate(new BigDecimal("0.0005"));
        strategy.setExecutionMode(ExecutionMode.PAPER);
        when(strategies.selectById(7L)).thenReturn(strategy);
        when(accounts.getDecryptedCredentials(any())).thenReturn(new String[]{"k", "s"});

        position = new Position();
        position.setId(1L);
        position.setStrategyId(7L);
        position.setAccountId(3L);
        position.setExchange("binance");
        position.setSymbol("ETHUSDT");
        position.setSide(PositionSide.SHORT);
        position.setQuantity(new BigDecimal("10"));
        position.setInitialQuantity(new BigDecimal("10"));
        position.setEntryPrice(new BigDecimal("1500"));
        position.setRealizedPnl(new BigDecimal("-7.5")); // 开仓手续费
        position.setTakeProfitStage(0);
        position.setMarketType(MarketType.USDM);
        position.setTradeMode(ExecutionMode.PAPER);
        position.setStatus(PositionStatus.OPEN);
        when(positionMapper.selectById(1L)).thenReturn(position);
        when(positionMapper.selectOne(any())).thenReturn(position);
        // 手续费是数据库列级自增，让替身真的执行它
        when(positionMapper.update(isNull(), any())).thenAnswer(i ->
                InMemoryDb.applySet(Position.class, position, i.getArgument(1)));
        // 订单终态靠条件更新抢占
        when(orderMapper.update(any(), any())).thenReturn(1);
        doReturn(new BigDecimal("1400")).when(paper).getCurrentPrice(any(), any());
    }

    @Test
    void paperFullCloseDeductsFee() {
        trades.executeClose(position);
        // 毛利 1000 - 开仓 7.5 - 平仓 1400×10×0.0005=7
        assertPnl("985.5");
    }

    @Test
    void paperPartialCloseDeductsFeeOnClosedQuantity() {
        trades.executePartialClose(position, new BigDecimal("4"), 1);
        // 毛利 400 - 7.5 - 2.8
        assertPnl("389.7");
    }

    @Test
    void paperSignalReversalCloseDeductsFee() {
        when(accounts.getAccountEntity(3L)).thenReturn(usdmAccount());
        Strategy s = strategies.selectById(7L);
        s.setAccountId(3L);
        s.setExchange("binance");
        s.setSymbol("ETHUSDT");
        com.vertex.model.entity.strategy.Signal signal = new com.vertex.model.entity.strategy.Signal();
        signal.setSignalType(com.vertex.model.entity.strategy.SignalType.BUY);
        trades.executeSignal(s, signal);
        assertPnl("985.5");
    }

    @Test
    void liveFuturesCloseUsesActualCommission() {
        position.setTradeMode(ExecutionMode.LIVE);
        when(futures.placeOrder(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(JSONObject.of("orderId", "99", "status", "FILLED",
                        "executedQty", "10", "avgPrice", "1400"));
        when(futures.getUserTrades("k", "s", "ETHUSDT", "99", MarketType.USDM))
                .thenReturn(new JSONArray())
                .thenReturn(JSONArray.of(trade("6", "3.1", "USDT"), trade("4", "2.1", "USDT")));
        trades.executeClose(position);
        assertPnl("987.3"); // 1000 - 7.5 - 5.2
    }

    @Test
    void reconciledCloseUsesAveragePriceFromTrades() {
        position.setTradeMode(ExecutionMode.LIVE);
        when(futures.placeOrder(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(JSONObject.of("orderId", "99", "status", "NEW"));
        when(futures.findOrderByClientId(any(), any(), any(), any(), any()))
                .thenReturn(JSONObject.of("orderId", "99", "status", "FILLED",
                        "executedQty", "10", "avgPrice", "1390"));
        when(futures.getUserTrades(any(), any(), any(), any(), any()))
                .thenReturn(JSONArray.of(trade("10", "7", "USDT")));
        trades.executeClose(position);
        assertPnl("985.5");
        assertEquals(0, new BigDecimal("1400").compareTo(position.getClosePrice()));
    }

    @Test
    void liveOpenFeeIsBookedAfterStopLossIsSet() {
        Strategy s = strategies.selectById(7L);
        s.setStopLossPct(new BigDecimal("4"));
        Order o = new Order();
        o.setId(5L);
        o.setStrategyId(7L);
        o.setAccountId(3L);
        o.setExchange("binance");
        o.setSymbol("ETHUSDT");
        o.setSide(OrderSide.SELL);
        o.setOrderType(OrderType.MARKET);
        o.setQuantity(new BigDecimal("10"));
        o.setTradeMode(ExecutionMode.LIVE);
        o.setMarketType(MarketType.USDM);
        o.setStatus(OrderStatus.PENDING);
        when(orderMapper.selectById(5L)).thenReturn(o);
        when(positionMapper.selectOne(any())).thenReturn(null, null, position);   // 人工确认多查一次已有持仓
        when(futures.placeOrder(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(JSONObject.of("orderId", "99", "status", "FILLED",
                        "executedQty", "10", "avgPrice", "1500"));
        when(futures.getUserTrades(any(), any(), any(), any(), any()))
                .thenReturn(JSONArray.of(trade("10", "7.5", "USDT")));

        trades.confirmOrder(5L, s);

        org.mockito.InOrder order = inOrder(positionMapper, futures);
        order.verify(positionMapper).insert(any(Position.class));
        order.verify(positionMapper).update(isNull(), argThat(w -> w.getSqlSet().contains("stop_loss")));
        order.verify(futures).getUserTrades(any(), any(), any(), any(), any());
        order.verify(positionMapper).update(isNull(), argThat(w -> w.getSqlSet().contains("realized_pnl = COALESCE")));
        assertEquals(OrderStatus.FILLED, o.getStatus());
        assertEquals(0, new BigDecimal("7.5").compareTo(o.getFee()));
    }

    @Test
    void bnbCommissionIsConverted() {
        when(futures.getUserTrades(any(), any(), any(), any(), any()))
                .thenReturn(JSONArray.of(trade("10", "0.01", "BNB")));
        when(futures.getBnbPriceForFee()).thenReturn(new BigDecimal("600"));
        assertFee("6");
    }

    @Test
    void unalignedLocalQuantityStillUsesActualFee() {
        when(futures.getUserTrades(any(), any(), any(), any(), any()))
                .thenReturn(JSONArray.of(trade("9.999", "5", "USDT")));
        assertFee("5");
    }

    @Test
    void fallsBackToEstimateWhenTradesUnavailable() {
        when(futures.getUserTrades(any(), any(), any(), any(), any())).thenThrow(new RuntimeException("timeout"));
        assertFee("7");
    }

    private void assertFee(String expected) {
        Order o = new Order();
        o.setStrategyId(7L);
        o.setSymbol("ETHUSDT");
        o.setExchangeOrderId("99");
        o.setMarketType(MarketType.USDM);
        o.setFilledPrice(new BigDecimal("1400"));
        o.setFilledQuantity(new BigDecimal("10"));
        assertEquals(0, new BigDecimal(expected).compareTo(fees.resolveLiveFuturesFill(o).fee()));
    }

    private void assertPnl(String expected) {
        assertEquals(0, new BigDecimal(expected).compareTo(position.getRealizedPnl()),
                "realizedPnl=" + position.getRealizedPnl());
    }

    private static ExchangeAccount usdmAccount() {
        ExchangeAccount a = new ExchangeAccount();
        a.setMarketType(MarketType.USDM);
        return a;
    }

    private static JSONObject trade(String qty, String commission, String asset) {
        return JSONObject.of("qty", qty, "price", "1400", "commission", commission, "commissionAsset", asset);
    }
}
