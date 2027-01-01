package com.vertex.service.order.service.impl;

import com.vertex.model.entity.strategy.StrategyTp;
import com.vertex.model.entity.trading.*;
import com.vertex.model.entity.trading.TpOrder.State;
import com.vertex.service.order.config.TradingProperties;
import com.vertex.service.order.mapper.StrategyTpRefMapper;
import com.vertex.service.order.mapper.TpOrderMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TpOrderStatusServiceTest {

    private final TpOrderMapper orders = mock(TpOrderMapper.class);
    private final StrategyTpRefMapper switches = mock(StrategyTpRefMapper.class);
    private final TradingProperties properties = new TradingProperties();
    private final TpOrderStatusService service = new TpOrderStatusService();
    private final StrategyTp config = new StrategyTp();
    private final List<TpOrder> rows = new ArrayList<>();
    private Position position;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "tpOrderMapper", orders);
        ReflectionTestUtils.setField(service, "strategyTpMapper", switches);
        ReflectionTestUtils.setField(service, "properties", properties);
        properties.setTpMakerLiveEnabled(true);
        long now = System.currentTimeMillis();
        position = new Position();
        position.setId((now - 1288834974657L) << 22);
        position.setCreateTime(LocalDateTime.now(ZoneOffset.UTC));
        position.setStrategyId(7L);
        position.setStatus(PositionStatus.OPEN);
        position.setTradeMode(ExecutionMode.LIVE);
        position.setMarketType(MarketType.USDM);
        position.setQuantity(new BigDecimal("1.2345"));
        config.setStrategyId(7L);
        config.setEnabled(1);
        config.setEnabledAtMs(now - 60_000);
        when(switches.selectBatchIds(any())).thenAnswer(i -> List.of(config));
        when(orders.selectList(any())).thenReturn(rows);
    }

    private TpOrder row(State state, boolean active, int ageSeconds) {
        TpOrder row = new TpOrder();
        row.setPositionId(position.getId());
        row.setState(state);
        row.setActiveFlag(active ? 1 : null);
        row.setQuantity(new BigDecimal("1.234"));
        row.setBookedQty(BigDecimal.ZERO);
        row.setStepSize(new BigDecimal("0.001"));
        row.setUpdateTime(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(ageSeconds));
        rows.add(row);
        return row;
    }

    private String status() {
        TpOrderStatusService.Status s = service.statuses(List.of(position)).get(position.getId());
        return s == null ? "-" : s.status() + (s.reason() == null ? "" : ":" + s.reason());
    }

    @Test
    void restingOrder() {
        row(State.RESTING, true, 600);
        assertEquals("RESTING", status());
        properties.setTpMakerLiveEnabled(false);
        assertEquals("MARKET:GATE_OFF", status());
    }

    @Test
    void switchOnButNothingResting() {
        assertEquals("MARKET:NOT_RESTING", status());
        properties.setTpMakerLiveEnabled(false);
        assertEquals("MARKET:GATE_OFF", status());
    }

    @Test
    void notApplicable() {
        config.setEnabled(0);
        assertEquals("-", status());
        config.setEnabled(1);
        config.setEnabledAtMs(System.currentTimeMillis() + 60_000);   // 持仓早于开关打开
        assertEquals("-", status());
    }

    @Test
    void unknownAndMismatchOnlyAfterOneMinute() {
        TpOrder row = row(State.UNKNOWN, true, 30);
        assertEquals("MARKET:NOT_RESTING", status());
        row.setUpdateTime(row.getUpdateTime().minusMinutes(1));
        assertEquals("ABNORMAL:UNKNOWN", status());
        row.setState(State.RESTING);
        row.setQuantity(new BigDecimal("2"));
        assertEquals("ABNORMAL:QUANTITY_MISMATCH", status());
    }

    @Test
    void threeRejectionsInARow() {
        row(State.REJECTED, false, 10);
        row(State.REJECTED, false, 40);
        assertEquals("MARKET:NOT_RESTING", status());
        row(State.REJECTED, false, 80);
        assertEquals("ABNORMAL:REJECTED", status());
    }

    @Test
    void paperAndSpotPositionsCostNoQueries() {
        position.setTradeMode(ExecutionMode.PAPER);
        assertEquals("-", status());
        verifyNoInteractions(orders, switches);
    }

    @Test
    void missingTableYieldsNothing() {
        when(switches.selectBatchIds(any())).thenThrow(new BadSqlGrammarException("q", "select",
                new SQLException("Table 'x.stg_strategy_tp' doesn't exist", "42S02", 1146)));
        assertEquals("-", status());
    }
}
