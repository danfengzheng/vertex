package com.vertex.service.strategy.target;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.vertex.common.core.GlobalError;
import com.vertex.common.core.context.UserContext;
import com.vertex.common.core.exception.BizException;
import com.vertex.common.core.page.PageResult;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.strategy.TargetRebalance;
import com.vertex.model.entity.strategy.TargetState;
import com.vertex.model.vo.strategy.TargetRebalanceVO;
import com.vertex.model.vo.strategy.TargetStateVO;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.mapper.TargetRebalanceRefMapper;
import com.vertex.service.strategy.mapper.TargetStateRefMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** TARGET 只读查询：权限、非 TARGET、无状态、分页排序 */
class TargetStrategyQueryServiceTest {

    private static final long STRATEGY_ID = 7L;
    private static final long OWNER_ID = 100L;
    private static final long OTHER_ID = 200L;

    private final StrategyMapper strategies = mock(StrategyMapper.class);
    private final TargetStateRefMapper states = mock(TargetStateRefMapper.class);
    private final TargetRebalanceRefMapper rebalances = mock(TargetRebalanceRefMapper.class);
    private final TargetStrategyQueryService service =
            new TargetStrategyQueryService(strategies, states, rebalances);

    @BeforeAll
    static void initTables() {
        for (Class<?> type : List.of(Strategy.class, TargetState.class, TargetRebalance.class)) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), type);
        }
    }

    @BeforeEach
    void setUp() {
        UserContext.clear();
        when(strategies.selectById(STRATEGY_ID)).thenReturn(strategy(StrategyType.TARGET, OWNER_ID));
        Page<TargetRebalance> empty = new Page<>(1, 10);
        empty.setTotal(0);
        empty.setRecords(List.of());
        when(rebalances.selectPage(any(), any())).thenReturn(empty);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private static Strategy strategy(StrategyType type, Long createBy) {
        Strategy s = new Strategy();
        s.setId(STRATEGY_ID);
        s.setName("slow");
        s.setStrategyType(type);
        s.setCreateBy(createBy);
        return s;
    }

    /** 管理员：accountType = 0 */
    private static void loginAdmin() {
        UserContext.set(999L, "admin", 0);
    }

    /** 普通用户：accountType = 1 */
    private static void loginUser(long userId) {
        UserContext.set(userId, "u" + userId, 1);
    }

    // ─── 权限 ─────────────────────────────────────────────────────

    @Test
    void ownerAndAdminCanReadOtherUserIsRejectedLikeGetById() {
        loginUser(OWNER_ID);
        assertNotNull(service.getState(STRATEGY_ID));
        assertEquals(0L, service.pageRebalances(STRATEGY_ID, 1, 10).getTotal());

        clearInvocations(states, rebalances);
        loginUser(OTHER_ID);
        BizException stateDenied = assertThrows(BizException.class, () -> service.getState(STRATEGY_ID));
        assertEquals(GlobalError.STRATEGY_NOT_FOUND.getCode(), stateDenied.getCode());
        BizException pageDenied = assertThrows(BizException.class,
                () -> service.pageRebalances(STRATEGY_ID, 1, 10));
        assertEquals(GlobalError.STRATEGY_NOT_FOUND.getCode(), pageDenied.getCode());
        verifyNoInteractions(states, rebalances);

        loginAdmin();
        assertNotNull(service.getState(STRATEGY_ID));
        assertNotNull(service.pageRebalances(STRATEGY_ID, 1, 10));
    }

    @Test
    void missingStrategyIsRejected() {
        when(strategies.selectById(404L)).thenReturn(null);
        loginAdmin();
        BizException e = assertThrows(BizException.class, () -> service.getState(404L));
        assertEquals(GlobalError.STRATEGY_NOT_FOUND.getCode(), e.getCode());
        assertThrows(BizException.class, () -> service.pageRebalances(404L, 1, 10));
        verifyNoInteractions(states, rebalances);
    }

    // ─── 非 TARGET ────────────────────────────────────────────────

    @Test
    void signalAndLegacyStrategiesAreRejectedWithExplicitError() {
        loginAdmin();
        for (StrategyType type : new StrategyType[]{StrategyType.SIGNAL, null}) {
            when(strategies.selectById(STRATEGY_ID)).thenReturn(strategy(type, OWNER_ID));
            BizException stateError = assertThrows(BizException.class, () -> service.getState(STRATEGY_ID));
            assertTrue(stateError.getMessage().contains("4h 趋势分档"), stateError.getMessage());
            BizException pageError = assertThrows(BizException.class,
                    () -> service.pageRebalances(STRATEGY_ID, 1, 10));
            assertTrue(pageError.getMessage().contains("4h 趋势分档"), pageError.getMessage());
        }
        verifyNoInteractions(states, rebalances);
    }

    // ─── 无状态 ────────────────────────────────────────────────────

    @Test
    void noStateRowReturnsExplicitNotProcessedWithoutThrowing() {
        loginAdmin();
        when(states.selectById(STRATEGY_ID)).thenReturn(null);

        TargetStateVO vo = service.getState(STRATEGY_ID);

        assertEquals(Boolean.FALSE, vo.getProcessed());
        assertEquals("尚未处理", vo.getMessage());
        assertEquals(STRATEGY_ID, vo.getStrategyId());
        assertNull(vo.getExecutedLevel(), "没有状态行时不能显示成 0 档");
        assertNull(vo.getStopLocked(), "没有状态行时不能显示成未锁定");
        assertNull(vo.getLastBarTime());
        assertNull(vo.getUpdateTime());
    }

    @Test
    void stateRowIsMapped() {
        loginAdmin();
        LocalDateTime created = LocalDateTime.of(2026, 12, 20, 0, 0);
        LocalDateTime updated = LocalDateTime.of(2026, 12, 23, 4, 0);
        TargetState state = new TargetState();
        state.setStrategyId(STRATEGY_ID);
        state.setExecutedLevel(3);
        state.setStopLocked(true);
        state.setLastBarTime(1_700_000_000_000L);
        state.setCreateTime(created);
        state.setUpdateTime(updated);
        when(states.selectById(STRATEGY_ID)).thenReturn(state);

        TargetStateVO vo = service.getState(STRATEGY_ID);

        assertEquals(Boolean.TRUE, vo.getProcessed());
        assertNull(vo.getMessage());
        assertEquals(3, vo.getExecutedLevel());
        assertEquals(Boolean.TRUE, vo.getStopLocked());
        assertEquals(1_700_000_000_000L, vo.getLastBarTime());
        assertEquals(updated, vo.getUpdateTime());
    }

    // ─── 分页与排序 ────────────────────────────────────────────────

    @Test
    void rebalancesArePagedAndOrderedByBarTimeDesc() {
        loginAdmin();
        TargetRebalance newer = rebalance(2L, 1_700_001_600_000L, 4, 1, 2, "-0.5");
        TargetRebalance older = rebalance(1L, 1_700_000_000_000L, 0, 2, 2, "1.25");
        Page<TargetRebalance> page = new Page<>(2, 5);
        page.setTotal(12);
        page.setRecords(List.of(newer, older));
        when(rebalances.selectPage(any(), any())).thenReturn(page);

        PageResult<TargetRebalanceVO> result = service.pageRebalances(STRATEGY_ID, 2, 5);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Page<TargetRebalance>> pageCaptor = ArgumentCaptor.forClass(Page.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<TargetRebalance>> wrapperCaptor = ArgumentCaptor.forClass(Wrapper.class);
        verify(rebalances).selectPage(pageCaptor.capture(), wrapperCaptor.capture());
        assertEquals(2, pageCaptor.getValue().getCurrent(), "页码应传给分页插件");
        assertEquals(5, pageCaptor.getValue().getSize(), "每页条数应传给分页插件");

        String sql = wrapperCaptor.getValue().getSqlSegment();
        assertTrue(sql.contains("strategy_id"), "应按策略过滤: " + sql);
        assertTrue(sql.contains("ORDER BY bar_time DESC"), "应按 K 线时间倒序: " + sql);
        assertTrue(sql.indexOf("bar_time DESC") < sql.indexOf("id DESC"), "同一时间再按 id 倒序: " + sql);

        assertEquals(12L, result.getTotal());
        assertEquals(2, result.getRecords().size());
        TargetRebalanceVO first = result.getRecords().get(0);
        assertEquals(2L, first.getId());
        assertEquals(STRATEGY_ID, first.getStrategyId());
        assertEquals(1_700_001_600_000L, first.getBarTime());
        assertEquals("REBALANCE", first.getReason());
        assertEquals(4, first.getFromLevel());
        assertEquals(1, first.getTargetLevel());
        assertEquals(2, first.getToLevel());
        assertEquals(0, new BigDecimal("-0.5").compareTo(first.getQuantity()));
        assertEquals(0, new BigDecimal("3000").compareTo(first.getPrice()));
        assertEquals(0, new BigDecimal("10500.5").compareTo(first.getEquity()));
        assertEquals(99L, first.getOrderId());
        assertEquals("SUCCESS", first.getStatus());
        assertEquals("ok", first.getMessage());
        assertEquals(LocalDateTime.of(2026, 12, 23, 4, 0), first.getCreateTime());
        assertEquals(1L, result.getRecords().get(1).getId());
    }

    private static TargetRebalance rebalance(long id, long barTime, int from, int target, int to, String qty) {
        TargetRebalance r = new TargetRebalance();
        r.setId(id);
        r.setStrategyId(STRATEGY_ID);
        r.setBarTime(barTime);
        r.setReason("REBALANCE");
        r.setFromLevel(from);
        r.setTargetLevel(target);
        r.setToLevel(to);
        r.setQuantity(new BigDecimal(qty));
        r.setPrice(new BigDecimal("3000"));
        r.setEquity(new BigDecimal("10500.5"));
        r.setOrderId(99L);
        r.setStatus("SUCCESS");
        r.setMessage("ok");
        r.setCreateTime(LocalDateTime.of(2026, 12, 23, 4, 0));
        return r;
    }
}
