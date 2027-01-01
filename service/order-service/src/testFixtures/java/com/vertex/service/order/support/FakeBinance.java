package com.vertex.service.order.support;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 有状态的假币安（USDM）。作为 OkHttp 拦截器，任何请求都不会发到网络；
 * 按 symbol + positionSide 维护仓位，平仓超量时拒单，记录收到的每个请求。
 */
public final class FakeBinance implements Interceptor {

    /** 下一张订单的结果 */
    public enum Kind {
        FILL,
        /** 明确拒单 */
        REJECT,
        /** 成交一部分后过期（终态） */
        EXPIRE_PARTIAL,
        /** 成交一部分，订单仍在挂着（PARTIALLY_FILLED） */
        PARTIAL_WORKING,
        /** 已接收、还没成交（NEW） */
        NEW_WORKING,
        /** 成交了，但响应超时 */
        TIMEOUT_FILLED,
        /** 请求没到交易所 */
        TIMEOUT_LOST
    }

    public record Plan(Kind kind, double fraction) {
        public static Plan of(Kind kind) {
            return new Plan(kind, 0.5);
        }
    }

    public record Call(String method, String path, Map<String, String> params, String rawQuery) {
        public boolean isOrderPost() {
            return method.equals("POST") && path.endsWith("/order");
        }
    }

    public static final class FakeOrder {
        public String orderId;
        public String clientOrderId;
        public String symbol;
        public String side;
        public String positionSide;
        public BigDecimal quantity;
        public BigDecimal executed = BigDecimal.ZERO;
        public BigDecimal price;
        /** 累计成交额 */
        public BigDecimal quote = BigDecimal.ZERO;
        public String status = "NEW";
        /** 止盈挂单（LIMIT + GTX 的只减仓单） */
        public boolean resting;

        public boolean working() {
            return status.equals("NEW") || status.equals("PARTIALLY_FILLED");
        }
    }

    /** 挂着只减仓限价单时，超出剩余额度的市价只减仓单怎么处理 */
    public enum Occupancy {
        /** 拒单 -2022 */
        REJECT,
        /** 接受，并让挂单失效 */
        EXPIRE_RESTING,
        /** 缩量成交 */
        SHRINK
    }

    /** 测试账户的密钥，用来校验每个请求的签名 */
    public static final String API_SECRET = "test-secret";
    public static final BigDecimal STEP = new BigDecimal("0.001");

    /** 现货部分（/api/v3/），状态独立于合约 */
    public final FakeSpot spot = new FakeSpot(this);

    public final List<Call> calls = new ArrayList<>();
    public final List<FakeOrder> orders = new ArrayList<>();
    private final Map<String, BigDecimal> legs = new HashMap<>();
    private final Deque<Plan> plans = new ArrayDeque<>();

    public volatile Plan defaultPlan = Plan.of(Kind.FILL);
    /** 非空时按订单决定结果（随机故障回放用） */
    public volatile Function<Call, Plan> planner;
    public volatile boolean hedge = true;
    public volatile boolean modeQueryFails;
    public volatile boolean lookupFails;
    /** 撤单请求超时且没有生效 */
    public volatile boolean cancelFails;
    public volatile boolean accountFails;
    /** 非 0 时设置杠杆返回该错误码 */
    public volatile int leverageErrorCode;
    /** 非 0 时设置保证金模式返回该错误码 */
    public volatile int marginTypeErrorCode;
    /** positionRisk 返回的保证金模式（小写）；null 表示不带该字段 */
    public volatile String positionMarginType = "isolated";
    /** 非空时第二行起（双向持仓的 SHORT）返回这个模式 */
    public volatile String shortMarginType;
    public volatile boolean positionRiskFails;
    public volatile boolean userTradesFail;
    public volatile BigDecimal price = new BigDecimal("3000");
    public volatile BigDecimal marginBalance = new BigDecimal("10000");
    public volatile BigDecimal availableBalance = new BigDecimal("10000");
    public volatile BigDecimal feeRate = new BigDecimal("0.0005");
    /** 请求到达前 / 处理完返回前的回调，用于中断注入和并发时序 */
    public volatile Consumer<Call> beforeHandle = c -> {};
    public volatile Consumer<Call> afterHandle = c -> {};
    private long nextOrderId = 900_000;

    // ─── 止盈挂单 ─────────────────────────────────────────
    public volatile Occupancy occupancy = Occupancy.EXPIRE_RESTING;
    /** 市价只减仓数量大于实际仓位时缩量成交（默认拒单） */
    public volatile boolean shrinkOversize;
    /** 会吃单的 GTX 返回 EXPIRED（默认 -5022） */
    public volatile boolean gtxExpires;
    public volatile BigDecimal makerFeeRate = new BigDecimal("0.0002");
    /** 请求的处理延迟（毫秒）；null 或 0 表示不延迟 */
    public volatile Function<Call, Long> delayMillis = c -> 0L;
    /** true = 延迟期间不响应取消，模拟卡在 DNS 解析 */
    public volatile boolean delayIgnoresCancel;
    private final Deque<Kind> restingPlans = new ArrayDeque<>();

    /** 下一张止盈挂单的结果：REJECT / TIMEOUT_FILLED（挂上了但没回应）/ TIMEOUT_LOST */
    public synchronized void nextResting(Kind kind) {
        restingPlans.add(kind);
    }

    /** 挂单按限价成交；totalFraction 为累计成交比例 */
    public synchronized void fill(String clientOrderId, double totalFraction) {
        FakeOrder order = byClientId(clientOrderId);
        if (!order.working()) throw new IllegalStateException("order is " + order.status);
        BigDecimal target = portion(order.quantity, totalFraction);
        if (target.compareTo(order.executed) > 0) apply(order, target.subtract(order.executed));
        if (!order.working()) return;
        order.status = order.executed.compareTo(order.quantity) >= 0 ? "FILLED" : "PARTIALLY_FILLED";
    }

    public synchronized List<FakeOrder> restingOrders() {
        return orders.stream().filter(o -> o.resting).toList();
    }

    public synchronized List<FakeOrder> workingResting() {
        return orders.stream().filter(o -> o.resting && o.working()).toList();
    }

    // ─── 测试控制 ─────────────────────────────────────────

    public synchronized void next(Kind kind) {
        plans.add(Plan.of(kind));
    }

    public synchronized void next(Kind kind, double fraction) {
        plans.add(new Plan(kind, fraction));
    }

    public synchronized BigDecimal leg(String symbol, String positionSide) {
        return legs.getOrDefault(symbol + ":" + positionSide, BigDecimal.ZERO);
    }

    public BigDecimal longQty() {
        return leg("ETHUSDT", "LONG");
    }

    public BigDecimal shortQty() {
        return leg("ETHUSDT", "SHORT");
    }

    public synchronized void setLeg(String symbol, String positionSide, BigDecimal quantity) {
        legs.put(symbol + ":" + positionSide, quantity);
    }

    /** 让挂着的订单走到终态；totalFraction 为累计成交比例 */
    public synchronized void finish(String clientOrderId, String status, double totalFraction) {
        FakeOrder order = byClientId(clientOrderId);
        BigDecimal target = portion(order.quantity, totalFraction);
        if (target.compareTo(order.executed) > 0) {
            order.price = price; // 挂单之后的成交按当时价格
            apply(order, target.subtract(order.executed));
        }
        order.status = status;
    }

    public synchronized FakeOrder byClientId(String clientOrderId) {
        for (int i = orders.size() - 1; i >= 0; i--) {
            if (Objects.equals(orders.get(i).clientOrderId, clientOrderId)) return orders.get(i);
        }
        return null;
    }

    public synchronized List<Call> orderPosts() {
        return calls.stream().filter(Call::isOrderPost).toList();
    }

    public synchronized List<Call> callsTo(String pathSuffix) {
        return calls.stream().filter(c -> c.path().endsWith(pathSuffix)).toList();
    }

    public synchronized FakeOrder lastOrder() {
        return orders.get(orders.size() - 1);
    }

    // ─── 处理 ─────────────────────────────────────────────

    @Override
    public Response intercept(Chain chain) throws IOException {
        okhttp3.Request request = chain.request();
        String raw = request.url().encodedQuery();
        // DELETE 带空请求体，参数在 URL 上
        if (request.body() != null && request.body().contentLength() > 0) {
            Buffer buffer = new Buffer();
            request.body().writeTo(buffer);
            raw = buffer.readUtf8();
        }
        Map<String, String> params = new LinkedHashMap<>();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    params.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
                }
            }
        }
        Call call = new Call(request.method(), request.url().encodedPath(), params, raw);
        delay(chain, call);
        beforeHandle.accept(call);
        synchronized (this) {
            calls.add(call);
        }
        Reply reply;
        try {
            reply = signatureValid(raw) ? handle(call)
                    : Reply.error(-1022, "Signature for this request is not valid.");
        } finally {
            // 超时的请求也算“处理完”：中断注入按请求序号对齐
            afterHandle.accept(call);
        }
        return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(reply.code).message(reply.code == 200 ? "OK" : "ERR")
                .body(ResponseBody.create(reply.body, MediaType.parse("application/json")))
                .build();
    }

    private void delay(Chain chain, Call call) throws IOException {
        long millis = delayMillis.apply(call);
        long deadline = System.nanoTime() + millis * 1_000_000;
        while (millis > 0 && System.nanoTime() < deadline) {
            if (!delayIgnoresCancel && chain.call().isCanceled()) throw new IOException("Canceled");
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }
    }

    /** 与币安一致：签名必须等于 signature 参数之前全部内容的 HMAC；不带签名的公开接口不校验 */
    private static boolean signatureValid(String raw) {
        int at = raw == null ? -1 : raw.lastIndexOf("&signature=");
        if (at < 0) return true;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(API_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String expected = HexFormat.of().formatHex(
                    mac.doFinal(raw.substring(0, at).getBytes(StandardCharsets.UTF_8)));
            return expected.equals(raw.substring(at + "&signature=".length()));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Reply(int code, String body) {
        static Reply ok(Object json) {
            return new Reply(200, json.toString());
        }

        static Reply error(int code, String msg) {
            return new Reply(400, new JSONObject().fluentPut("code", code).fluentPut("msg", msg).toString());
        }
    }

    private synchronized Reply handle(Call call) throws IOException {
        String path = call.path();
        Map<String, String> p = call.params();
        if (path.startsWith("/api/v3/") && !path.endsWith("/exchangeInfo")) {
            FakeSpot.Result result = spot.handle(call);
            return new Reply(result.code(), result.body());
        }
        if (path.endsWith("/positionSide/dual")) {
            if (modeQueryFails) throw new SocketTimeoutException("mode query");
            return Reply.ok(new JSONObject().fluentPut("dualSidePosition", hedge));
        }
        if (path.endsWith("/account")) {
            if (accountFails) throw new SocketTimeoutException("account");
            JSONObject asset = new JSONObject().fluentPut("asset", "USDT")
                    .fluentPut("walletBalance", marginBalance.toPlainString())
                    .fluentPut("availableBalance", availableBalance.toPlainString())
                    .fluentPut("marginBalance", marginBalance.toPlainString());
            return Reply.ok(new JSONObject().fluentPut("assets", JSONArray.of(asset)));
        }
        if (path.endsWith("/leverage")) {
            if (leverageErrorCode != 0) return Reply.error(leverageErrorCode, "leverage rejected");
            return Reply.ok(new JSONObject());
        }
        if (path.endsWith("/marginType")) {
            if (marginTypeErrorCode != 0) return Reply.error(marginTypeErrorCode, "margin type rejected");
            return Reply.ok(new JSONObject());
        }
        if (path.endsWith("/exchangeInfo")) {
            JSONObject lot = new JSONObject().fluentPut("filterType", "LOT_SIZE").fluentPut("stepSize", "0.001");
            JSONObject tick = new JSONObject().fluentPut("filterType", "PRICE_FILTER").fluentPut("tickSize", "0.01");
            JSONObject symbol = new JSONObject().fluentPut("symbol", p.get("symbol"))
                    .fluentPut("filters", JSONArray.of(lot, tick));
            symbol.getJSONArray("filters").add(new JSONObject()
                    .fluentPut("filterType", "MIN_NOTIONAL").fluentPut("notional", "5"));
            return Reply.ok(new JSONObject().fluentPut("symbols", JSONArray.of(symbol)));
        }
        if (path.endsWith("/premiumIndex")) {
            return Reply.ok(new JSONObject().fluentPut("markPrice", price.toPlainString()));
        }
        if (path.endsWith("/positionRisk")) {
            if (positionRiskFails) throw new SocketTimeoutException("positionRisk");
            JSONArray array = new JSONArray();
            for (String side : hedge ? new String[]{"LONG", "SHORT"} : new String[]{"BOTH"}) {
                BigDecimal qty = leg(p.get("symbol"), side);
                array.add(new JSONObject().fluentPut("symbol", p.get("symbol")).fluentPut("positionSide", side)
                        .fluentPut("marginType", "SHORT".equals(side) && shortMarginType != null
                                ? shortMarginType : positionMarginType)
                        .fluentPut("positionAmt", ("SHORT".equals(side) ? qty.negate() : qty).toPlainString()));
            }
            return new Reply(200, array.toString());
        }
        if (path.endsWith("/userTrades")) {
            if (userTradesFail) throw new SocketTimeoutException("userTrades");
            JSONArray trades = new JSONArray();
            for (FakeOrder o : orders) {
                if (o.orderId.equals(p.get("orderId")) && o.executed.signum() > 0) {
                    trades.add(new JSONObject().fluentPut("qty", o.executed.toPlainString())
                            .fluentPut("price", average(o).toPlainString())
                            .fluentPut("commission", o.quote.multiply(o.resting ? makerFeeRate : feeRate).toPlainString())
                            .fluentPut("commissionAsset", "USDT"));
                }
            }
            return new Reply(200, trades.toString());
        }
        if (path.endsWith("/openOrders")) {
            JSONArray open = new JSONArray();
            for (FakeOrder o : orders) {
                if (o.working() && o.symbol.equals(p.get("symbol"))) open.add(json(o));
            }
            return new Reply(200, open.toString());
        }
        if (path.endsWith("/order") && call.method().equals("POST")) {
            return placeOrder(call);
        }
        if (path.endsWith("/order") && call.method().equals("DELETE")) {
            if (cancelFails) throw new SocketTimeoutException("cancel");
            FakeOrder o = byClientId(p.get("origClientOrderId"));
            if (o == null || !(o.status.equals("NEW") || o.status.equals("PARTIALLY_FILLED"))) {
                return Reply.error(-2011, "Unknown order sent.");
            }
            o.status = "CANCELED";
            return Reply.ok(json(o));
        }
        if (path.endsWith("/order") && call.method().equals("GET")) {
            if (lookupFails) throw new SocketTimeoutException("lookup");
            for (int i = orders.size() - 1; i >= 0; i--) {
                FakeOrder o = orders.get(i);
                if (o.orderId.equals(p.get("orderId")) || Objects.equals(o.clientOrderId, p.get("origClientOrderId"))) {
                    return Reply.ok(json(o));
                }
            }
            return Reply.error(-2013, "Order does not exist.");
        }
        throw new AssertionError("假币安没有实现: " + call.method() + " " + path);
    }

    private Reply placeOrder(Call call) throws IOException {
        Map<String, String> p = call.params();
        if ("GTX".equals(p.get("timeInForce"))) return placeResting(call);
        Plan plan = planner != null ? planner.apply(call) : (plans.isEmpty() ? defaultPlan : plans.poll());
        if (plan.kind() == Kind.TIMEOUT_LOST) throw new SocketTimeoutException("lost");
        if (plan.kind() == Kind.REJECT) return Reply.error(-2019, "Margin is insufficient.");

        String positionSide = p.getOrDefault("positionSide", "BOTH");
        if (hedge == "BOTH".equals(positionSide)) {
            return Reply.error(-4061, "Order's position side does not match user's setting.");
        }
        if (hedge && p.containsKey("reduceOnly")) {
            return Reply.error(-1106, "Parameter 'reduceonly' sent when not required.");
        }
        FakeOrder order = new FakeOrder();
        order.orderId = String.valueOf(++nextOrderId);
        order.clientOrderId = p.get("newClientOrderId");
        order.symbol = p.get("symbol");
        order.side = p.get("side");
        order.positionSide = positionSide;
        order.quantity = new BigDecimal(p.get("quantity"));
        order.price = price;

        boolean closing = hedge ? ("LONG".equals(positionSide) == "SELL".equals(order.side))
                : p.containsKey("reduceOnly");
        if (closing) {
            BigDecimal held = hedge ? leg(order.symbol, positionSide) : leg(order.symbol, "BOTH").abs();
            if (order.quantity.compareTo(held) > 0) {
                if (!shrinkOversize || held.signum() <= 0) return Reply.error(-2022, "ReduceOnly Order is rejected.");
                order.quantity = held;
            }
            List<FakeOrder> occupying = orders.stream().filter(o -> o.resting && o.working()
                    && o.symbol.equals(order.symbol) && o.positionSide.equals(order.positionSide)
                    && o.side.equals(order.side)).toList();
            BigDecimal free = occupying.stream().map(o -> o.quantity.subtract(o.executed))
                    .reduce(held, BigDecimal::subtract);
            if (!occupying.isEmpty() && order.quantity.compareTo(free) > 0) {
                switch (occupancy) {
                    case REJECT -> {
                        return Reply.error(-2022, "ReduceOnly Order is rejected.");
                    }
                    case EXPIRE_RESTING -> occupying.forEach(o -> o.status = "EXPIRED");
                    case SHRINK -> {
                        if (free.signum() <= 0) return Reply.error(-2022, "ReduceOnly Order is rejected.");
                        order.quantity = free;
                    }
                }
            }
        }
        orders.add(order);
        switch (plan.kind()) {
            case FILL, TIMEOUT_FILLED -> {
                apply(order, order.quantity);
                order.status = "FILLED";
            }
            case EXPIRE_PARTIAL -> {
                apply(order, portion(order.quantity, plan.fraction()));
                order.status = "EXPIRED";
            }
            case PARTIAL_WORKING -> {
                apply(order, portion(order.quantity, plan.fraction()));
                order.status = "PARTIALLY_FILLED";
            }
            default -> order.status = "NEW";
        }
        if (plan.kind() == Kind.TIMEOUT_FILLED) throw new SocketTimeoutException("filled but no response");
        return Reply.ok(json(order));
    }

    private Reply placeResting(Call call) throws IOException {
        Map<String, String> p = call.params();
        Kind kind = restingPlans.isEmpty() ? null : restingPlans.poll();
        if (kind == Kind.TIMEOUT_LOST) throw new SocketTimeoutException("lost");
        if (kind == Kind.REJECT) return Reply.error(-4164, "Order's notional must be no smaller than 5.");
        FakeOrder order = new FakeOrder();
        order.orderId = String.valueOf(++nextOrderId);
        order.clientOrderId = p.get("newClientOrderId");
        order.symbol = p.get("symbol");
        order.side = p.get("side");
        order.positionSide = p.getOrDefault("positionSide", "BOTH");
        order.quantity = new BigDecimal(p.get("quantity"));
        order.price = new BigDecimal(p.get("price"));
        order.resting = true;
        BigDecimal held = leg(order.symbol, order.positionSide).abs();
        if (order.quantity.compareTo(held) > 0) return Reply.error(-2022, "ReduceOnly Order is rejected.");
        boolean takes = "SELL".equals(order.side)
                ? order.price.compareTo(price) <= 0 : order.price.compareTo(price) >= 0;
        if (takes) {
            if (!gtxExpires) return Reply.error(-5022, "Post Only order will be rejected.");
            order.status = "EXPIRED";
        }
        orders.add(order);
        if (kind == Kind.TIMEOUT_FILLED) throw new SocketTimeoutException("resting but no response");
        return Reply.ok(json(order));
    }

    private static BigDecimal portion(BigDecimal quantity, double fraction) {
        return quantity.multiply(BigDecimal.valueOf(fraction)).setScale(STEP.scale(), RoundingMode.DOWN);
    }

    private void apply(FakeOrder order, BigDecimal quantity) {
        boolean plus = "SHORT".equals(order.positionSide) ? "SELL".equals(order.side) : "BUY".equals(order.side);
        legs.merge(order.symbol + ":" + order.positionSide, plus ? quantity : quantity.negate(), BigDecimal::add);
        order.executed = order.executed.add(quantity);
        order.quote = order.quote.add(quantity.multiply(order.price));
        // 仓位归零后，交易所让挂着的只减仓单失效
        if (!plus && leg(order.symbol, order.positionSide).signum() == 0) {
            orders.stream().filter(o -> o != order && o.resting && o.working() && o.symbol.equals(order.symbol)
                    && o.positionSide.equals(order.positionSide) && o.side.equals(order.side))
                    .forEach(o -> o.status = "EXPIRED");
        }
    }

    private static BigDecimal average(FakeOrder o) {
        return o.executed.signum() > 0 ? o.quote.divide(o.executed, 10, RoundingMode.HALF_UP) : BigDecimal.ZERO;
    }

    private static JSONObject json(FakeOrder o) {
        return new JSONObject().fluentPut("orderId", o.orderId).fluentPut("clientOrderId", o.clientOrderId)
                .fluentPut("status", o.status)
                .fluentPut("executedQty", o.executed.toPlainString())
                .fluentPut("avgPrice", average(o).toPlainString())
                .fluentPut("cumQuote", o.quote.toPlainString());
    }
}
