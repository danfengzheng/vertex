package com.vertex.service.strategy.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.strategy.StrategyUpdateDTO;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.vo.strategy.StrategyVO;
import com.vertex.service.order.support.LiveHarness;
import com.vertex.service.strategy.mapper.StrategyTpMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/** 设计 9.3 #14、#13（模拟盘开关被拒）：策略的止盈挂单开关读写 */
class StrategyTpMakerSwitchTest extends TargetStopUpdateTestBase {

    private static final long FAST = 8L;
    private StrategyTpMapper tpMapper;

    @BeforeEach
    void addFast() throws Exception {
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(h.dataSource);
        factory.setConfiguration(new MybatisConfiguration());
        SqlSessionTemplate template = new SqlSessionTemplate(factory.getObject());
        template.getConfiguration().addMapper(StrategyTpMapper.class);
        tpMapper = template.getMapper(StrategyTpMapper.class);
        ReflectionTestUtils.setField(service, "strategyTpMapper", tpMapper);
        Strategy s = LiveHarness.liveTarget(FAST);
        s.setName("fast");
        s.setStrategyType(StrategyType.SIGNAL);
        s.setTakeProfitPct(new BigDecimal("2"));
        h.insert(s);
    }

    private StrategyUpdateDTO edit(Boolean enabled) {
        Strategy s = strategies.selectById(FAST);
        StrategyUpdateDTO dto = new StrategyUpdateDTO();
        dto.setId(FAST);
        dto.setStopLossPct(s.getStopLossPct());
        dto.setTakeProfitPct(s.getTakeProfitPct());
        dto.setFeeRate(s.getFeeRate());
        dto.setTpMakerEnabled(enabled);
        return dto;
    }

    private StrategyVO read() {
        return service.getById(FAST);
    }

    @Test
    void case14_switchSurvivesLaterEditsAndEnabledAtOnlyMovesOnReEnable() throws Exception {
        assertFalse(read().getTpMakerEnabled());
        service.update(edit(true));
        assertTrue(read().getTpMakerEnabled());
        long first = tpMapper.selectById(FAST).getEnabledAtMs();
        Thread.sleep(5);
        service.update(edit(null));
        service.update(edit(true));
        assertTrue(read().getTpMakerEnabled());
        assertEquals(first, tpMapper.selectById(FAST).getEnabledAtMs());
        assertEquals(0, new BigDecimal("2").compareTo(read().getTakeProfitPct()));
        service.update(edit(false));
        assertFalse(read().getTpMakerEnabled());
        Thread.sleep(5);
        service.update(edit(true));
        assertTrue(tpMapper.selectById(FAST).getEnabledAtMs() > first);
    }

    @Test
    void case13_paperAndStagedAreRejected() {
        h.jdbc.update("UPDATE stg_strategy SET execution_mode = ? WHERE id = ?",
                ExecutionMode.PAPER.name(), FAST);
        assertThrows(BizException.class, () -> service.update(edit(true)));
        h.jdbc.update("UPDATE stg_strategy SET execution_mode = 'LIVE' WHERE id = ?", FAST);
        StrategyUpdateDTO staged = edit(true);
        staged.setTakeProfitPct1(new BigDecimal("1"));
        staged.setTakeProfitSize1(new BigDecimal("50"));
        assertThrows(BizException.class, () -> service.update(staged));
        StrategyUpdateDTO target = edit(true);
        target.setId(SLOW);
        assertThrows(BizException.class, () -> service.update(target));
        assertNull(tpMapper.selectById(FAST));
    }

    @Test
    void case04_withoutV57StrategyStillReadsAndSaves() {
        h.jdbc.execute("DROP TABLE stg_strategy_tp");
        assertFalse(read().getTpMakerEnabled());
        service.update(edit(null));
        service.update(edit(false));
        BizException error = assertThrows(BizException.class, () -> service.update(edit(true)));
        assertTrue(error.getMessage().contains("V57"), error.getMessage());
    }
}
