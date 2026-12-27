package com.vertex.service.order.service.impl;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.vertex.common.core.exception.BizException;
import com.vertex.common.core.GlobalError;
import com.vertex.model.entity.strategy.Signal;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.*;
import com.vertex.service.order.client.BinanceFuturesClient;
import com.vertex.service.order.client.BinanceTradeClient;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.mapper.StrategyRefMapper;
import com.vertex.service.order.notify.CompositeTradeNotifier;
import com.vertex.service.quote.store.KLineStore;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 合约平仓不重复下单、反手中止、按持仓模式平仓 */
class FuturesCloseSafetyTest {

    private final StrategyRefMapper strategies = mock(StrategyRefMapper.class);
    private final ExchangeAccountServiceImpl accounts = mock(ExchangeAccountServiceImpl.class);
    private final BinanceFuturesClient futures = mock(BinanceFuturesClient.class);
    private final PositionMapper positionMapper = mock(PositionMapper.class);
    private final OrderMapper orderMapper = mock(OrderMapper.class);
    private final PaperTradingService paper = spy(new PaperTradingService(mock(KLineStore.class)));
    private final CompositeTradeNotifier notifier = mock(CompositeTradeNotifier.class);
    private TradeExecutionService trades;
    private Position position;
    private Strategy strategy;

    @BeforeAll
    static void initTables() {
        for (Class<?> c : List.of(Position.class, Order.class)) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), c);
        }
    }

    @BeforeEach
    void setUp() {
        PositionManagementService pm = new PositionManagementService(positionMapper, orderMapper, strategies);
        FuturesCloseService closes = new FuturesCloseService(futures, positionMapper, notifier) {
            @Override void sleep(long millis) {}
        };
        TradeFeeService fees = new TradeFeeService(strategies, accounts, futures);
        trades = new TradeExecutionService(orderMapper, strategies, accounts, paper, pm,
                fees, new OrderSettlementService(orderMapper, pm, fees, strategies), closes,
                mock(BinanceTradeClient.class),
                futures, notifier, new TradingProperties(), mock(KLineStore.class));

        strategy = new Strategy();
        strategy.setId(7L);
        strategy.setName("s");
        strategy.setAccountId(3L);
        strategy.setExchange("binance");
        strategy.setSymbol("ETHUSDT");
        strategy.setTradeQuantity(new BigDecimal("10"));
        strategy.setExecutionMode(ExecutionMode.LIVE);
        when(strategies.selectById(7L)).thenReturn(strategy);
        when(accounts.getDecryptedCredentials(any())).thenReturn(new String[]{"k", "s"});
        ExchangeAccount account = new ExchangeAccount();
        account.setMarketType(MarketType.USDM);
        when(accounts.getAccountEntity(3L)).thenReturn(account);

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
        position.setRealizedPnl(BigDecimal.ZERO);
        position.setTakeProfitStage(0);
        position.setMarketType(MarketType.USDM);
        position.setTradeMode(ExecutionMode.LIVE);
        position.setStatus(PositionStatus.OPEN);
        when(positionMapper.selectById(1L)).thenReturn(position);
        when(positionMapper.selectOne(any())).thenAnswer(i ->
                position.getStatus() == PositionStatus.OPEN ? position : null);
        when(positionMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(any(), any())).thenReturn(1);
        when(orderMapper.insert(any(Order.class))).thenAnswer(i -> {
            i.getArgument(0, Order.class).setId(50L);
            return 1;
        });
        doReturn(new BigDecimal("1400")).when(paper).getCurrentPrice(any(), any());
        // 成交明细不是本测试重点：直接失败走估算，跳过重试等待
        when(futures.getUserTrades(any(), any(), any(), any(), any())).thenThrow(new RuntimeException("n/a"));
        when(futures.getMarkPrice(any(), any())).thenReturn(JSONObject.of("markPrice", "1390"));
    }

    @Test
    void newResponseIsResolvedByQueryAndSentOnce() {
        whenPlaced().thenReturn(result("NEW", "0"));
        whenQueried().thenReturn(result("FILLED", "10"));
        trades.executeClose(position);
        assertEquals(PositionStatus.CLOSED, position.getStatus());
        verifyPlaced(1);
        verify(futures, never()).getPositionRisk(any(), any(), any(), any());
    }

    @Test
    void timeoutButFilledIsSentOnce() {
        whenPlaced().thenThrow(new BizException(GlobalError.TRADE_API_ERROR));
        whenQueried().thenReturn(null).thenReturn(result("FILLED", "10"));
        trades.executeClose(position);
        assertEquals(PositionStatus.CLOSED, position.getStatus());
        verifyPlaced(1);
    }

    @Test
    void timeoutAndConfirmedMissingIsRetriedWithSameId() {
        whenPlaced().thenThrow(new BizException(GlobalError.TRADE_API_ERROR)).thenReturn(result("FILLED", "10"));
        whenQueried().thenReturn(null);
        when(futures.getPositionRisk(any(), any(), any(), any())).thenReturn(remoteShort("10"));
        trades.executeClose(position);
        assertEquals(PositionStatus.CLOSED, position.getStatus());
        ArgumentCaptor<String> ids = ArgumentCaptor.forClass(String.class);
        verify(futures, times(2)).placeOrder(any(), any(), any(), any(), any(), any(), any(), eq(true), any(),
                ids.capture());
        assertEquals(List.of("vxc50", "vxc50"), ids.getAllValues());
    }

    @Test
    void unknownResultIsNeverResentWhilePending() {
        whenPlaced().thenThrow(new BizException(GlobalError.TRADE_API_ERROR));
        whenQueried().thenThrow(new BizException(GlobalError.TRADE_API_ERROR));
        trades.executeClose(position);
        Order pending = insertedOrder();
        assertEquals(OrderStatus.SUBMITTED, pending.getStatus());

        when(orderMapper.selectList(any())).thenReturn(List.of(pending));
        trades.executeClose(position);
        trades.executePartialClose(position, new BigDecimal("4"), 1);
        verifyPlaced(1);
        assertEquals(PositionStatus.OPEN, position.getStatus());
    }

    @Test
    void pendingCloseFromEarlierIsBookedBeforePlacingAnother() {
        Order pending = pendingClose();
        when(orderMapper.selectList(any())).thenReturn(List.of(pending));
        whenQueried().thenReturn(result("FILLED", "10"));
        trades.executeClose(position);
        assertEquals(PositionStatus.CLOSED, position.getStatus());
        verifyPlaced(0);
    }

    @Test
    void orderSettledByAnotherThreadIsNotBookedAgain() {
        whenQueried().thenReturn(result("FILLED", "10"));
        when(orderMapper.update(any(), any())).thenReturn(0);
        assertTrue(trades.reconcileCloseOrder(pendingClose()));
        assertEquals(PositionStatus.OPEN, position.getStatus());
        assertEquals(0, BigDecimal.ZERO.compareTo(position.getRealizedPnl()));
    }

    @Test
    void bookingFailureReturnsOrderToSubmitted() {
        whenPlaced().thenReturn(result("FILLED", "10"));
        when(positionMapper.updateById(any(Position.class))).thenThrow(new RuntimeException("db"));
        trades.executeClose(position);
        assertEquals(OrderStatus.SUBMITTED, insertedOrder().getStatus());
    }

    @Test
    void partialTakeProfitReducesOnlyItsQuantity() {
        whenPlaced().thenReturn(result("NEW", "0"));
        whenQueried().thenReturn(result("FILLED", "4"));
        trades.executePartialClose(position, new BigDecimal("4"), 1);
        assertEquals(0, new BigDecimal("6").compareTo(position.getQuantity()));
        assertEquals(PositionStatus.OPEN, position.getStatus());
        verifyPlaced(1);
    }

    @Test
    void expiredWithPartialFillBooksExecutedQuantity() {
        whenPlaced().thenReturn(result("EXPIRED", "3"));
        trades.executeClose(position);
        assertEquals(0, new BigDecimal("7").compareTo(position.getQuantity()));
        assertEquals(PositionStatus.OPEN, position.getStatus());
    }

    @Test
    void positionGoneFromExchangeIsClosedLocally() {
        whenPlaced().thenThrow(new BizException(GlobalError.TRADE_API_ERROR, "[-2022] ReduceOnly Order is rejected."));
        when(futures.getPositionRisk(any(), any(), any(), any())).thenReturn(new JSONArray());
        when(positionMapper.selectCount(any())).thenReturn(0L);
        trades.executeClose(position);
        assertEquals(PositionStatus.CLOSED, position.getStatus());
        verifyPlaced(1);
        verify(futures, never()).findOrderByClientId(any(), any(), any(), any(), any()); // 明确拒单无需查单
    }

    @Test
    void zeroNetPositionIsNotTrustedWhenOtherStrategiesHoldTheSymbol() {
        whenPlaced().thenThrow(new BizException(GlobalError.TRADE_API_ERROR, "[-2022] ReduceOnly Order is rejected."));
        when(futures.getPositionRisk(any(), any(), any(), any())).thenReturn(new JSONArray());
        when(positionMapper.selectCount(any())).thenReturn(1L);
        trades.executeClose(position);
        assertEquals(PositionStatus.OPEN, position.getStatus());
        assertEquals(OrderStatus.REJECTED, insertedOrder().getStatus());
    }

    @Test
    void reversalIsAbortedWhenOldPositionIsNotClosed() {
        whenPlaced().thenThrow(new BizException(GlobalError.TRADE_API_ERROR));
        whenQueried().thenThrow(new BizException(GlobalError.TRADE_API_ERROR));
        trades.executeSignal(strategy, buy());
        verifyPlaced(1); // 只有平仓单
        verify(orderMapper, times(1)).insert(any(Order.class));
    }

    @Test
    void reversalOpensAfterOldPositionIsClosed() {
        whenPlaced().thenReturn(result("FILLED", "10"));
        trades.executeSignal(strategy, buy());
        ArgumentCaptor<Boolean> reduceOnly = ArgumentCaptor.forClass(Boolean.class);
        verify(futures, times(2)).placeOrder(any(), any(), any(), any(), any(), any(), any(),
                reduceOnly.capture(), any(), any());
        assertEquals(List.of(true, false), reduceOnly.getAllValues());
    }

    @Test
    void paperPositionIsClosedOnPaperEvenIfStrategyIsNowLive() {
        position.setTradeMode(ExecutionMode.PAPER);
        whenPlaced().thenReturn(result("FILLED", "10"));
        trades.executeSignal(strategy, buy());
        assertEquals(PositionStatus.CLOSED, position.getStatus());
        verify(futures, never()).placeOrder(any(), any(), any(), any(), any(), any(), any(), eq(true), any(), any());
    }

    @Test
    void livePositionIsClosedLiveEvenIfStrategyIsNowPaper() {
        strategy.setExecutionMode(ExecutionMode.PAPER);
        whenPlaced().thenReturn(result("FILLED", "10"));
        trades.executeSignal(strategy, buy());
        assertEquals(PositionStatus.CLOSED, position.getStatus());
        verify(futures).placeOrder(any(), any(), any(), eq("BUY"), any(), any(), any(), eq(true), any(), any());
        verifyPlaced(1); // 新开仓走模拟盘
    }

    private org.mockito.stubbing.OngoingStubbing<JSONObject> whenPlaced() {
        return when(futures.placeOrder(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any(), any()));
    }

    private org.mockito.stubbing.OngoingStubbing<JSONObject> whenQueried() {
        return when(futures.findOrderByClientId(any(), any(), any(), any(), any()));
    }

    private void verifyPlaced(int times) {
        verify(futures, times(times)).placeOrder(any(), any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any());
    }

    private Order insertedOrder() {
        ArgumentCaptor<Order> c = ArgumentCaptor.forClass(Order.class);
        verify(orderMapper).insert(c.capture());
        return c.getValue();
    }

    private static Order pendingClose() {
        Order o = new Order();
        o.setId(40L);
        o.setClientOrderId("vxc40");
        o.setStrategyId(7L);
        o.setAccountId(3L);
        o.setExchange("binance");
        o.setSymbol("ETHUSDT");
        o.setSide(OrderSide.BUY);
        o.setQuantity(new BigDecimal("10"));
        o.setTradeMode(ExecutionMode.LIVE);
        o.setMarketType(MarketType.USDM);
        o.setReduceOnly(true);
        o.setStatus(OrderStatus.SUBMITTED);
        return o;
    }

    private static Signal buy() {
        Signal s = new Signal();
        s.setSignalType(SignalType.BUY);
        return s;
    }

    private static JSONObject result(String status, String qty) {
        return JSONObject.of("orderId", "99", "status", status, "executedQty", qty, "avgPrice", "1400");
    }

    private static JSONArray remoteShort(String qty) {
        return JSONArray.of(JSONObject.of("symbol", "ETHUSDT", "positionSide", "BOTH", "positionAmt", "-" + qty));
    }
}
