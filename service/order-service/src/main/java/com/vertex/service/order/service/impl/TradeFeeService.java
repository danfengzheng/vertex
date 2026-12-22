package com.vertex.service.order.service.impl;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.trading.MarketType;
import com.vertex.model.entity.trading.Order;
import com.vertex.service.order.client.BinanceFuturesClient;
import com.vertex.service.order.mapper.StrategyRefMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Set;

/**
 * 成交手续费（以报价资产计）与合约实盘的真实成交均价
 * <ul>
 *   <li>模拟盘：成交额 × 策略费率，与回测一致</li>
 *   <li>合约实盘：取币安成交明细的真实手续费和均价；取不到时按策略费率估算</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TradeFeeService {

    /** 每次查询成交明细前的等待（毫秒）：明细通常比下单响应晚几百毫秒出现 */
    private static final long[] FETCH_DELAYS_MS = {0, 300, 700};

    /** 视为与 USDT 等值的资产 */
    private static final Set<String> USD_ASSETS = Set.of("USDT", "USDC", "BUSD", "FDUSD", "USD");

    private final StrategyRefMapper strategyRefMapper;
    private final ExchangeAccountServiceImpl accountService;
    private final BinanceFuturesClient binanceFuturesClient;

    /**
     * @param fee      手续费
     * @param avgPrice 成交明细的加权均价；取不到明细时为 null，调用方应保留原成交价
     */
    public record LiveFill(BigDecimal fee, BigDecimal avgPrice) {}

    /** 按策略费率计算手续费；策略不存在或未配置费率时为 0 */
    public BigDecimal estimate(Long strategyId, BigDecimal price, BigDecimal quantity) {
        if (strategyId == null || price == null || quantity == null) return BigDecimal.ZERO;
        Strategy strategy = strategyRefMapper.selectById(strategyId);
        BigDecimal rate = strategy != null ? strategy.getFeeRate() : null;
        if (rate == null || rate.compareTo(BigDecimal.ZERO) <= 0) return BigDecimal.ZERO;
        return price.multiply(quantity).multiply(rate).setScale(10, RoundingMode.HALF_UP);
    }

    /**
     * 查询合约实盘订单的真实手续费和成交均价。
     * <p>此时交易所已成交，本方法不抛异常，避免手续费查询失败影响持仓结算。</p>
     */
    public LiveFill resolveLiveFuturesFill(Order order) {
        try {
            LiveFill actual = fetchActualFill(order);
            if (actual != null) return actual;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("[Fee] Failed to fetch trades for order {}: {}", order.getId(), e.getMessage());
        }
        BigDecimal estimated = BigDecimal.ZERO;
        try {
            estimated = estimate(order.getStrategyId(), order.getFilledPrice(), order.getFilledQuantity());
        } catch (Exception e) {
            log.warn("[Fee] Failed to estimate fee for order {}: {}", order.getId(), e.getMessage());
        }
        log.warn("[Fee] Using ESTIMATED fee: order={} exchangeOrderId={} symbol={} fee={}",
                order.getId(), order.getExchangeOrderId(), order.getSymbol(), estimated);
        return new LiveFill(estimated, null);
    }

    /** @return 真实成交；成交明细一直不完整时返回 null */
    private LiveFill fetchActualFill(Order order) throws InterruptedException {
        if (order.getExchangeOrderId() == null || order.getFilledQuantity() == null) return null;
        String[] credentials = accountService.getDecryptedCredentials(order.getAccountId());

        BigDecimal previousQty = BigDecimal.ZERO;
        for (long delay : FETCH_DELAYS_MS) {
            if (delay > 0) Thread.sleep(delay);
            JSONArray trades = binanceFuturesClient.getUserTrades(credentials[0], credentials[1],
                    order.getSymbol(), order.getExchangeOrderId(), order.getMarketType());
            BigDecimal qty = sum(trades, "qty");
            if (qty.compareTo(BigDecimal.ZERO) <= 0) continue;
            // 对账得到的 filledQuantity 可能是未按步长截断的本地数量，会略大于真实成交量，
            // 因此连续两次查询数量不变也视为完整
            if (qty.compareTo(order.getFilledQuantity()) >= 0 || qty.compareTo(previousQty) == 0) {
                return new LiveFill(totalFee(trades, order.getMarketType()), averagePrice(trades, qty));
            }
            previousQty = qty;
        }
        return null;
    }

    private BigDecimal totalFee(JSONArray trades, MarketType marketType) {
        BigDecimal total = BigDecimal.ZERO;
        BigDecimal bnbPrice = null;
        for (int i = 0; i < trades.size(); i++) {
            JSONObject t = trades.getJSONObject(i);
            BigDecimal commission = t.getBigDecimal("commission");
            if (commission == null || commission.signum() == 0) continue;
            String asset = t.getString("commissionAsset");
            if (asset == null || USD_ASSETS.contains(asset)) {
                total = total.add(commission);
            } else if ("BNB".equals(asset)) {
                // BNB 抵扣
                if (bnbPrice == null) {
                    bnbPrice = binanceFuturesClient.getBnbPriceForFee();
                }
                total = total.add(commission.multiply(bnbPrice));
            } else if (marketType == MarketType.COINM) {
                // 币本位以标的币收取，按成交价折算
                total = total.add(commission.multiply(t.getBigDecimal("price")));
            } else {
                throw new IllegalStateException("Unsupported commission asset: " + asset);
            }
        }
        return total.setScale(10, RoundingMode.HALF_UP);
    }

    private static BigDecimal averagePrice(JSONArray trades, BigDecimal totalQty) {
        BigDecimal value = BigDecimal.ZERO;
        for (int i = 0; i < trades.size(); i++) {
            JSONObject t = trades.getJSONObject(i);
            value = value.add(t.getBigDecimal("price").multiply(t.getBigDecimal("qty")));
        }
        return value.divide(totalQty, 10, RoundingMode.HALF_UP);
    }

    private static BigDecimal sum(JSONArray trades, String field) {
        BigDecimal total = BigDecimal.ZERO;
        if (trades == null) return total;
        for (int i = 0; i < trades.size(); i++) {
            BigDecimal v = trades.getJSONObject(i).getBigDecimal(field);
            if (v != null) total = total.add(v);
        }
        return total;
    }
}
