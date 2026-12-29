package com.vertex.service.order.service.impl;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Set;
import java.util.function.Function;

/** 现货成交明细（下单响应的 fills 与 /api/v3/myTrades 字段相同）的解析 */
final class SpotFills {

    private static final Set<String> USD_ASSETS = Set.of("USDT", "USDC", "BUSD", "FDUSD", "USD");
    private static final String[] QUOTES = {"USDT", "FDUSD", "USDC", "BUSD", "BTC", "ETH", "BNB"};

    private SpotFills() {}

    record Pair(String base, String quote) {}

    static Pair pair(String symbol) {
        int dash = symbol.indexOf('-');
        if (dash > 0) {
            return new Pair(symbol.substring(0, dash).toUpperCase(), symbol.substring(dash + 1).toUpperCase());
        }
        String upper = symbol.toUpperCase();
        for (String quote : QUOTES) {
            if (upper.endsWith(quote) && upper.length() > quote.length()) {
                return new Pair(upper.substring(0, upper.length() - quote.length()), quote);
            }
        }
        return new Pair(upper, "USDT");
    }

    /** 明细是否覆盖了全部成交量 */
    static boolean covers(JSONArray trades, BigDecimal executed) {
        if (trades == null || trades.isEmpty()) return false;
        BigDecimal total = BigDecimal.ZERO;
        for (int i = 0; i < trades.size(); i++) {
            BigDecimal qty = trades.getJSONObject(i).getBigDecimal("qty");
            if (qty != null) total = total.add(qty);
        }
        return total.compareTo(executed) >= 0;
    }

    /** 以标的币收取的手续费数量 */
    static BigDecimal baseCommission(JSONArray trades, String base) {
        BigDecimal total = BigDecimal.ZERO;
        for (int i = 0; i < trades.size(); i++) {
            JSONObject t = trades.getJSONObject(i);
            BigDecimal commission = t.getBigDecimal("commission");
            if (commission != null && base.equals(t.getString("commissionAsset"))) total = total.add(commission);
        }
        return total;
    }

    /**
     * 不是以标的币收取的手续费，折成计价资产。
     *
     * @param price    交易对最新价（BNB 抵扣时用）
     * @param estimate 无法识别的手续费资产按这笔成交额估算
     */
    static BigDecimal quoteCommission(JSONArray trades, Pair pair, Function<String, BigDecimal> price,
                                      Function<BigDecimal, BigDecimal> estimate) {
        BigDecimal total = BigDecimal.ZERO;
        BigDecimal bnbPrice = null;
        for (int i = 0; i < trades.size(); i++) {
            JSONObject t = trades.getJSONObject(i);
            BigDecimal commission = t.getBigDecimal("commission");
            String asset = t.getString("commissionAsset");
            if (commission == null || commission.signum() == 0 || pair.base().equals(asset)) continue;
            if (pair.quote().equals(asset)
                    || (USD_ASSETS.contains(asset) && USD_ASSETS.contains(pair.quote()))) {
                total = total.add(commission);
            } else if ("BNB".equals(asset)) {
                if (bnbPrice == null) bnbPrice = price.apply("BNB" + pair.quote());
                total = total.add(commission.multiply(bnbPrice));
            } else {
                total = total.add(estimate.apply(t.getBigDecimal("price").multiply(t.getBigDecimal("qty"))));
            }
        }
        return total.setScale(10, RoundingMode.HALF_UP);
    }
}
