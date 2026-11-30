package com.trendpilot.live;

import java.math.BigDecimal;
import java.util.Map;

/** 最新成交价（交易对 → 价格）。取不到的交易对不在结果里，调用方按数据缺失处理。 */
public interface LivePrices {

    Map<String, BigDecimal> last();
}
