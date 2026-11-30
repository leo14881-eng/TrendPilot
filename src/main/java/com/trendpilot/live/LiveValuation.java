package com.trendpilot.live;

import java.math.BigDecimal;
import java.util.Map;

/** 把余额按最新价折成 USDT。 */
final class LiveValuation {

    private LiveValuation() {
    }

    /** 某币种 1 个值多少 USDT；USDT 为 1，取不到为 null。 */
    static BigDecimal price(String asset, Map<String, BigDecimal> prices) {
        if ("USDT".equals(asset)) return BigDecimal.ONE;
        return prices.get(asset + "USDT");
    }

    /** 总值（USDT）；有非零余额的币种取不到价格时返回 null（数据缺失）。 */
    static BigDecimal equity(Map<String, BigDecimal> balances, Map<String, BigDecimal> prices) {
        BigDecimal sum = BigDecimal.ZERO;
        for (var e : balances.entrySet()) {
            if (e.getValue().signum() == 0) continue;
            BigDecimal p = price(e.getKey(), prices);
            if (p == null) return null;
            sum = sum.add(e.getValue().multiply(p));
        }
        return sum;
    }
}
