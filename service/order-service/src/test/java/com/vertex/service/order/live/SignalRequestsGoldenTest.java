package com.vertex.service.order.live;

import com.vertex.model.entity.strategy.Signal;
import com.vertex.model.entity.strategy.SignalType;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.trading.PositionSizing;
import com.vertex.model.entity.trading.PositionStatus;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.service.impl.TradeExecutionService;
import com.vertex.service.order.support.FakeBinance;
import com.vertex.service.order.support.LiveHarness;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SIGNAL 实盘开平仓发给交易所的请求，与改动前（提交 b38f7ab）逐字节相同（时间戳、签名、订单号除外）。
 * 基准文件由同一个测试在 b38f7ab 的代码上生成（环境变量 WRITE_GOLDEN=输出路径），因此只使用两个版本都有的接口。
 * 之后的有意改动：合约每次开仓前都设置杠杆和保证金模式（不再缓存），基准里相应多出这两个请求，其余行未变。
 */
class SignalRequestsGoldenTest {

    private static final String GOLDEN = "/signal-requests-b38f7ab.txt";

    @Test
    void signalRequestsAreByteIdenticalToTheBaseline() throws IOException {
        List<String> lines = new ArrayList<>();
        for (boolean hedge : new boolean[]{true, false}) {
            for (PositionSizing sizing : PositionSizing.values()) {
                lines.add("=== hedge=" + hedge + " sizing=" + sizing);
                lines.addAll(run(hedge, sizing));
            }
        }
        String actual = String.join("\n", lines) + "\n";
        String out = System.getenv("WRITE_GOLDEN");
        if (out != null) {
            Files.writeString(Path.of(out), actual);
            return;
        }
        try (InputStream in = getClass().getResourceAsStream(GOLDEN)) {
            assertNotNull(in, "缺少基准文件");
            assertEquals(new String(in.readAllBytes(), StandardCharsets.UTF_8), actual);
        }
    }

    private List<String> run(boolean hedge, PositionSizing sizing) {
        FakeBinance fake = new FakeBinance();
        fake.hedge = hedge;
        fake.availableBalance = new BigDecimal("7000");
        try (LiveHarness h = new LiveHarness(fake, false)) {
            Strategy strategy = LiveHarness.liveTarget(8);
            strategy.setStrategyType(StrategyType.SIGNAL);
            strategy.setPositionSizing(sizing);
            strategy.setTradeQuantity(new BigDecimal("0.4567"));
            h.insert(strategy);
            TradeExecutionService trades = h.bean(TradeExecutionService.class);

            trades.executeSignal(strategy, signal(SignalType.BUY));     // 开多
            trades.executeSignal(strategy, signal(SignalType.SELL));    // 平多开空
            trades.executeSignal(strategy, signal(SignalType.BUY));     // 平空开多
            trades.executePartialClose(open(h), new BigDecimal("0.1"), 1);
            trades.executeClose(open(h));                               // 人工 / 止损全平
            trades.executeSignal(strategy, signal(SignalType.SELL));    // 开空
            trades.executeStopLossClose(open(h));

            assertEquals(0, fake.longQty().signum());
            assertEquals(0, fake.shortQty().signum());
            return fake.calls.stream()
                    .map(c -> c.method() + " " + c.path() + " " + normalize(c.rawQuery()))
                    .toList();
        }
    }

    private static com.vertex.model.entity.trading.Position open(LiveHarness h) {
        return h.bean(PositionMapper.class).selectList(null).stream()
                .filter(p -> p.getStatus() == PositionStatus.OPEN).findFirst().orElseThrow();
    }

    private static Signal signal(SignalType type) {
        Signal signal = new Signal();
        signal.setStrategyId(8L);
        signal.setSignalType(type);
        signal.setExchange("binance");
        signal.setSymbol("ETHUSDT");
        return signal;
    }

    private static String normalize(String query) {
        if (query == null) return "";
        return query.replaceAll("(timestamp|signature)=[^&]*", "$1=*")
                .replaceAll("(newClientOrderId|origClientOrderId)=(vx[a-z])\\d+", "$1=$2*")
                .replaceAll("orderId=\\d+", "orderId=*");
    }
}
