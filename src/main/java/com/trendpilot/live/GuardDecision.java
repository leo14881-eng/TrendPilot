package com.trendpilot.live;

import java.util.List;

/** 下单前检查的结果：任何一条不满足就拒绝，reasons 列出全部原因。 */
public record GuardDecision(boolean accepted, List<String> reasons) {

    public GuardDecision {
        reasons = List.copyOf(reasons);
    }

    public String reasonText() {
        return String.join("；", reasons);
    }
}
