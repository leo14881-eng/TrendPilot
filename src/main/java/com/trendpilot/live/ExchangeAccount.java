package com.trendpilot.live;

import java.math.BigDecimal;
import java.util.Map;

/** 交易所账户的只读查询（余额）。取不到时抛异常，调用方按"数据缺失、不动作"处理。 */
public interface ExchangeAccount {

    /** 钱包余额：币种 → 数量（含冻结）。 */
    Map<String, BigDecimal> balances();

    /** 名字（日志和通知用）。 */
    String name();
}
