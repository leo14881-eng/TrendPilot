package com.trendpilot.live;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/**
 * 做下单前检查需要的账户情况。任何一项为 null 都表示"数据缺失"，检查会拒绝下单（数据缺失只能导致不动作）。
 *
 * @param killSwitch        kill switch 是否打开（读不到时按打开处理）
 * @param alreadyAccepted   同一信号是否已经接受过
 * @param strategyExposure  该策略当前持仓金额（USDT，按成本）
 * @param dailyOrders       今天已接受的单数
 * @param dailyUsdt         今天已接受的金额
 * @param balances          可用余额（币种 → 数量）
 * @param drawdownPct       真钱账户从净值高点的回撤（%）
 * @param equityAt          净值数据的时间
 * @param lastReconcileOkAt 最近一次余额核对通过的时间
 */
public record GuardContext(boolean killSwitch, boolean alreadyAccepted, BigDecimal strategyExposure, Integer dailyOrders,
                           BigDecimal dailyUsdt, Map<String, BigDecimal> balances, BigDecimal drawdownPct, Instant equityAt,
                           Instant lastReconcileOkAt) {
}
