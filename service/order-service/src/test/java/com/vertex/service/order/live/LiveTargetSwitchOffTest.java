package com.vertex.service.order.live;

import com.vertex.api.trading.TargetBarLevel;
import com.vertex.service.order.mapper.OrderMapper;
import com.vertex.service.order.service.impl.TradeExecutionService;
import com.vertex.service.order.support.FakeBinance;
import com.vertex.service.order.support.LiveHarness;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 开关关闭时执行处独立拒绝，不依赖创建 / 启用时的校验 */
class LiveTargetSwitchOffTest {

    @Test
    void executionRefusesLiveTargetWhenTheSwitchIsOff() {
        try (LiveHarness h = new LiveHarness(new FakeBinance(), false)) {
            var strategy = h.insert(LiveHarness.liveTarget(7));
            h.bean(TradeExecutionService.class)
                    .executeTargetLevels(strategy, List.of(new TargetBarLevel(LiveTestBase.bar(1), 3)));
            // 启动时现货客户端会预取交易规则（假币安应答），合约接口一次都不能碰
            assertEquals(List.of(), h.fake.calls.stream().filter(c -> c.path().startsWith("/fapi/")).toList());
            assertEquals(0, h.bean(OrderMapper.class).selectCount(null));
        }
    }
}
