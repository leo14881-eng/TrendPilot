package com.trendpilot.live;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 下单前检查（实盘风控方案 1.5）。纯计算，不读数据库、不调接口；任何一条不满足就拒绝，并列出全部原因。
 * <ol>
 * <li>kill switch 打开时拒绝一切下单；</li>
 * <li>只允许白名单里的 Bybit 现货 USDT 交易对；</li>
 * <li>同一信号 ID 不重复下单；</li>
 * <li>单笔金额不超过上限，同一策略的总持仓不超过它的配置资金；</li>
 * <li>余额不足不下单；</li>
 * <li>行情数据过期（默认超过 30 秒）不下单；价格偏离最新成交价超过阈值不下单；</li>
 * <li>每日下单次数和金额都有上限；</li>
 * <li>新开仓（买入）还要求：净值数据新鲜、账户回撤没到停开新仓线、最近一次余额核对通过。</li>
 * </ol>
 */
public class LiveOrderGuard {

    static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final LiveProperties props;

    public LiveOrderGuard(LiveProperties props) {
        this.props = props;
    }

    public GuardDecision check(OrderIntent o, GuardContext c, Instant now) {
        List<String> r = new ArrayList<>();
        if (c == null) return new GuardDecision(false, List.of("账户数据缺失"));
        if (c.killSwitch()) r.add("kill switch 已打开，停止全部真钱交易");

        // 订单本身
        if (o == null) return new GuardDecision(false, List.of("订单为空"));
        if (blank(o.signalId())) r.add("缺少信号 ID");
        if (blank(o.strategy())) r.add("缺少策略名");
        if (o.side() == null) r.add("缺少买卖方向");
        if (!props.venue().equalsIgnoreCase(String.valueOf(o.venue()))) r.add("交易所不在许可范围：" + o.venue());
        if (o.symbol() == null || !o.symbol().endsWith("USDT") || !props.allowedSymbols().contains(o.symbol())) {
            r.add("交易对不在白名单：" + o.symbol());
        }
        BigDecimal notional = o.notional();
        if (notional == null || o.qty().signum() <= 0 || o.price().signum() <= 0) {
            r.add("数量或价格缺失");
            notional = null;
        }

        if (c.alreadyAccepted()) r.add("同一信号已经下过单：" + o.signalId());

        // 金额上限
        if (notional != null && notional.compareTo(props.maxOrderUsdt()) > 0) {
            r.add("单笔金额 " + money(notional) + " U 超过上限 " + money(props.maxOrderUsdt()) + " U");
        }
        if (o.side() == Side.BUY && notional != null && !blank(o.strategy())) {
            BigDecimal capital = props.strategyCapitalUsdt().get(o.strategy());
            if (capital == null) {
                r.add("策略没有配置真钱资金：" + o.strategy());
            } else if (c.strategyExposure() == null) {
                r.add("策略持仓数据缺失");
            } else if (c.strategyExposure().add(notional).compareTo(capital) > 0) {
                r.add("策略总持仓将达 " + money(c.strategyExposure().add(notional)) + " U，超过配置资金 " + money(capital) + " U");
            }
        }

        // 余额
        if (c.balances() == null) {
            r.add("余额数据缺失");
        } else if (notional != null && o.side() != null) {
            if (o.side() == Side.BUY) {
                BigDecimal need = notional.multiply(BigDecimal.ONE.add(props.feeRate()));
                BigDecimal have = c.balances().getOrDefault("USDT", BigDecimal.ZERO);
                if (have.compareTo(need) < 0) r.add("USDT 余额不足：需要 " + money(need) + "，可用 " + money(have));
            } else {
                String base = o.baseAsset();
                BigDecimal have = base == null ? BigDecimal.ZERO : c.balances().getOrDefault(base, BigDecimal.ZERO);
                if (have.compareTo(o.qty()) < 0) r.add(base + " 余额不足：需要 " + o.qty().toPlainString() + "，可用 " + have.toPlainString());
            }
        }

        // 行情
        if (o.marketLast() == null || o.marketLast().signum() <= 0 || o.marketAt() == null) {
            r.add("行情数据缺失");
        } else {
            Duration age = Duration.between(o.marketAt(), now);
            if (age.compareTo(Duration.ofSeconds(props.maxQuoteAgeSeconds())) > 0) {
                r.add("行情数据已过期 " + age.toSeconds() + " 秒（上限 " + props.maxQuoteAgeSeconds() + " 秒）");
            } else if (age.compareTo(Duration.ofSeconds(-5)) < 0) {
                r.add("行情时间晚于当前时间，时钟或数据异常");
            }
            if (o.price() != null && o.price().signum() > 0) {
                BigDecimal devPct = o.price().subtract(o.marketLast()).abs()
                        .divide(o.marketLast(), MathContext.DECIMAL64).multiply(HUNDRED);
                if (devPct.compareTo(props.maxPriceDeviationPct()) > 0) {
                    r.add("价格偏离最新成交价 " + devPct.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()
                            + "%，超过 " + props.maxPriceDeviationPct().toPlainString() + "%");
                }
            }
        }

        // 每日上限
        if (c.dailyOrders() == null || c.dailyUsdt() == null) {
            r.add("今日下单统计缺失");
        } else {
            if (c.dailyOrders() + 1 > props.maxDailyOrders()) r.add("今日下单次数已达上限 " + props.maxDailyOrders());
            if (notional != null && c.dailyUsdt().add(notional).compareTo(props.maxDailyUsdt()) > 0) {
                r.add("今日下单金额将达 " + money(c.dailyUsdt().add(notional)) + " U，超过上限 " + money(props.maxDailyUsdt()) + " U");
            }
        }

        // 新开仓：账户回撤刹车、余额核对
        if (o.side() == Side.BUY) {
            if (c.drawdownPct() == null || c.equityAt() == null
                    || Duration.between(c.equityAt(), now).compareTo(Duration.ofMinutes(props.equityMaxAgeMinutes())) > 0) {
                r.add("账户净值数据缺失或过期，不开新仓");
            } else if (c.drawdownPct().compareTo(props.drawdownHaltPct()) >= 0) {
                r.add("账户从净值高点回撤 " + c.drawdownPct().setScale(1, java.math.RoundingMode.HALF_UP).toPlainString()
                        + "%，达到 " + props.drawdownHaltPct().toPlainString() + "% 停开新仓线");
            }
            if (c.lastReconcileOkAt() == null
                    || Duration.between(c.lastReconcileOkAt(), now).compareTo(Duration.ofHours(props.reconcileMaxAgeHours())) > 0) {
                r.add("最近 " + props.reconcileMaxAgeHours() + " 小时没有通过的余额核对，不开新仓");
            }
        }
        return new GuardDecision(r.isEmpty(), r);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    static String money(BigDecimal v) {
        return v.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }
}
