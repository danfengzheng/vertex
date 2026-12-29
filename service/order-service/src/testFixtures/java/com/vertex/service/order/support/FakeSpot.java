package com.vertex.service.order.support;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.vertex.service.order.support.FakeBinance.Call;
import com.vertex.service.order.support.FakeBinance.Kind;
import com.vertex.service.order.support.FakeBinance.Plan;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.SocketTimeoutException;
import java.util.*;

/**
 * 有状态的假现货交易所（只做 ETHUSDT 一类的单一标的余额）。由 {@link FakeBinance} 转发 /api/v3/ 请求。
 * <p>
 * IOC / MARKET 单立即到终态：{@link Kind#FILL} 全部成交，{@link Kind#EXPIRE_PARTIAL} 成交 fraction 后过期（0 即零成交）。
 */
public final class FakeSpot {

    public record Result(int code, String body) {}

    public static final class SpotOrder {
        public String orderId;
        public String clientOrderId;
        public String symbol;
        public String side;
        public String type;
        public String timeInForce;
        public BigDecimal quantity;
        public BigDecimal executed = BigDecimal.ZERO;
        public BigDecimal price;
        public String status;
        public final JSONArray trades = new JSONArray();
    }

    private final FakeBinance market;
    public final List<SpotOrder> orders = new ArrayList<>();
    private final Deque<Plan> plans = new ArrayDeque<>();
    /** 账户里的标的币数量 */
    public volatile BigDecimal balance = BigDecimal.ZERO;
    /** 手续费资产："BASE"（买入收标的币、卖出收 USDT）、"USDT"、"BNB" */
    public volatile String feeAsset = "BASE";
    public volatile BigDecimal feeRate = new BigDecimal("0.001");
    public volatile BigDecimal bnbPrice = new BigDecimal("600");
    public volatile boolean lookupFails;
    public volatile boolean tradesFail;
    public volatile boolean tickerFails;
    /** 下单返回 HTTP 503（订单实际已成交） */
    public volatile boolean serverError;
    private long nextOrderId = 500_000;

    FakeSpot(FakeBinance market) {
        this.market = market;
    }

    public synchronized void next(Kind kind) {
        plans.add(Plan.of(kind));
    }

    public synchronized void next(Kind kind, double fraction) {
        plans.add(new Plan(kind, fraction));
    }

    public synchronized SpotOrder last() {
        return orders.get(orders.size() - 1);
    }

    synchronized Result handle(Call call) throws IOException {
        String path = call.path();
        Map<String, String> p = call.params();
        if (path.endsWith("/ticker/price")) {
            if (tickerFails) throw new SocketTimeoutException("ticker");
            BigDecimal price = p.get("symbol").startsWith("BNB") ? bnbPrice : market.price;
            return ok(new JSONObject().fluentPut("price", price.toPlainString()));
        }
        if (path.endsWith("/myTrades")) {
            if (tradesFail) throw new SocketTimeoutException("myTrades");
            for (SpotOrder o : orders) {
                if (o.orderId.equals(p.get("orderId"))) return new Result(200, o.trades.toString());
            }
            return ok(new JSONArray());
        }
        if (path.endsWith("/order") && call.method().equals("GET")) {
            if (lookupFails) throw new SocketTimeoutException("lookup");
            for (SpotOrder o : orders) {
                if (Objects.equals(o.clientOrderId, p.get("origClientOrderId"))) return ok(json(o));
            }
            return error(-2013, "Order does not exist.");
        }
        if (path.endsWith("/order") && call.method().equals("POST")) {
            return place(p);
        }
        throw new AssertionError("假现货没有实现: " + call.method() + " " + path);
    }

    private Result place(Map<String, String> p) throws IOException {
        Plan plan = plans.isEmpty() ? Plan.of(Kind.FILL) : plans.poll();
        if (plan.kind() == Kind.TIMEOUT_LOST) throw new SocketTimeoutException("lost");
        if (plan.kind() == Kind.REJECT) return error(-2010, "Account has insufficient balance for requested action.");
        SpotOrder o = new SpotOrder();
        o.orderId = String.valueOf(++nextOrderId);
        o.clientOrderId = p.get("newClientOrderId");
        o.symbol = p.get("symbol");
        o.side = p.get("side");
        o.type = p.get("type");
        o.timeInForce = p.get("timeInForce");
        o.quantity = new BigDecimal(p.get("quantity"));
        o.price = market.price;
        if ("SELL".equals(o.side) && o.quantity.compareTo(balance) > 0) {
            return error(-2010, "Account has insufficient balance for requested action.");
        }
        orders.add(o);
        BigDecimal fill = plan.kind() == Kind.EXPIRE_PARTIAL
                ? o.quantity.multiply(BigDecimal.valueOf(plan.fraction()))
                        .setScale(FakeBinance.STEP.scale(), RoundingMode.DOWN)
                : o.quantity;
        o.status = plan.kind() == Kind.EXPIRE_PARTIAL ? "EXPIRED" : "FILLED";
        apply(o, fill);
        if (plan.kind() == Kind.TIMEOUT_FILLED) throw new SocketTimeoutException("filled but no response");
        if (serverError) return new Result(503, "{\"code\":-1003,\"msg\":\"Service unavailable\"}");
        JSONObject response = json(o);
        response.put("fills", o.trades);
        return ok(response);
    }

    private void apply(SpotOrder o, BigDecimal quantity) {
        if (quantity.signum() <= 0) return;
        o.executed = quantity;
        boolean buy = "BUY".equals(o.side);
        BigDecimal quote = quantity.multiply(o.price);
        String asset;
        BigDecimal commission;
        if ("BNB".equals(feeAsset)) {
            asset = "BNB";
            commission = quote.multiply(feeRate).divide(bnbPrice, 10, RoundingMode.HALF_UP);
        } else if (buy && "BASE".equals(feeAsset)) {
            asset = "ETH";
            commission = quantity.multiply(feeRate);
        } else {
            asset = "USDT";
            commission = quote.multiply(feeRate);
        }
        balance = buy ? balance.add(quantity) : balance.subtract(quantity);
        if ("ETH".equals(asset)) balance = balance.subtract(commission);
        o.trades.add(new JSONObject().fluentPut("qty", quantity.toPlainString())
                .fluentPut("price", o.price.toPlainString())
                .fluentPut("commission", commission.toPlainString())
                .fluentPut("commissionAsset", asset));
    }

    private static JSONObject json(SpotOrder o) {
        return new JSONObject().fluentPut("orderId", o.orderId).fluentPut("clientOrderId", o.clientOrderId)
                .fluentPut("status", o.status)
                .fluentPut("executedQty", o.executed.toPlainString())
                .fluentPut("cummulativeQuoteQty", o.executed.multiply(o.price).toPlainString());
    }

    private static Result ok(Object json) {
        return new Result(200, json.toString());
    }

    private static Result error(int code, String msg) {
        return new Result(400, new JSONObject().fluentPut("code", code).fluentPut("msg", msg).toString());
    }
}
