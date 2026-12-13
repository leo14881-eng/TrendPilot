package com.trendpilot.shortbook;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.trendpilot.job.DailySummarySection;
import com.trendpilot.shortbook.ShortBookStore.Pos;
import com.trendpilot.shortbook.ShortBookStore.Unlock;

/** 每日汇总里的"影子做空账本"一节：U1、N3 和各自的随机基准（方向：空，不接真钱）。 */
@Component
public class ShortBookReport implements DailySummarySection {

    static final Map<String, String> LABEL = Map.of(
            ShortBookRules.U1, "U1 解锁前 7 天做空",
            ShortBookRules.U1_RANDOM, "U1R 随机基准（同样数量、同样持有期、随机挑币）",
            ShortBookRules.N3, "N3 做空 Bybit 新上线永续（事后补加的假设，只做前向验证）",
            ShortBookRules.N3_RANDOM, "N3R 随机基准（同样数量、同样持有期、随机挑老合约）",
            ShortBookRules.K1, "K1 市场中性：多 BTC / 空高波动山寨（每周一调仓，2026-12-11 起）",
            ShortBookRules.K1_RANDOM, "K1R 随机基准（多 BTC / 空随机山寨，同样数量）",
            ShortBookRules.K1_STOP_ONLY, "K1S 同 K1 但没有山寨季开关（只有 25% 止损，2026-12-13 起并排对比）");

    static String direction(String book) {
        return book.startsWith("K1") ? "多空" : "空";
    }

    private final ShortBookStore store;

    public ShortBookReport(ShortBookStore store) {
        this.store = store;
    }

    /** 一个账本的统计。perTradeMean：已平仓每笔净收益率均值（占名义），没有已平仓时为 NaN。 */
    public record Stats(String book, int open, int closed, int liquidated, double realized, double unrealized, double perTradeMean,
                       String status) {
        public double total() {
            return realized + unrealized;
        }
    }

    public Stats stats(String book) {
        List<Pos> all = store.positions(book);
        int open = 0;
        int closed = 0;
        int liq = 0;
        double sumPct = 0;
        for (Pos p : all) {
            if (p.open()) {
                open++;
                continue;
            }
            closed++;
            if ("LIQUIDATED".equals(p.exitReason())) liq++;
            sumPct += p.pnlUsdt() / p.notional();
        }
        String status = store.state(book).map(ShortBookStore.State::status).orElse("-");
        return new Stats(book, open, closed, liq, store.realized(book), store.unrealized(book),
                closed == 0 ? Double.NaN : sumPct / closed, status);
    }

    static String line(Stats s) {
        return String.format(Locale.ROOT, "%s（方向：%s）：持仓 %d，已平 %d（爆仓 %d），合计 %+.2f U（已实现 %+.2f / 未实现 %+.2f），每笔均值 %s%s",
                LABEL.get(s.book()), direction(s.book()), s.open(), s.closed(), s.liquidated(), s.total(), s.realized(), s.unrealized(),
                Double.isNaN(s.perTradeMean()) ? "-" : String.format(Locale.ROOT, "%+.2f%%", s.perTradeMean() * 100),
                "STOPPED".equals(s.status()) ? "，已停开新仓" : "");
    }

    /** 未来 7 天（含今天）解锁日、且今天抓到的数据里符合 U1 条件（≥ 1%、有 Bybit USDT 永续）的事件。 */
    public List<Unlock> upcomingU1(Instant now) {
        LocalDate today = ShortBookRules.today(now);
        return store.unlocks(today, today.plusDays(7)).stream()
                .filter(u -> u.perp() != null && u.frac() >= ShortBookRules.MIN_UNLOCK_FRAC)
                .collect(Collectors.toMap(u -> u.perp() + ":" + u.unlockDay(), u -> u, (a, b) -> a, java.util.LinkedHashMap::new))
                .values().stream().toList();
    }

    static String unlockText(Unlock u) {
        return String.format(Locale.ROOT, "%s %s %.1f%%", u.perp(), u.unlockDay().toString().substring(5), u.frac() * 100);
    }

    static String shortLine(Stats s) {
        return String.format(Locale.ROOT, "%s 持仓 %d 已平 %d（爆仓 %d）合计 %+.0f U 每笔 %s%s", s.book(), s.open(), s.closed(),
                s.liquidated(), s.total(), Double.isNaN(s.perTradeMean()) ? "-" : String.format(Locale.ROOT, "%+.2f%%", s.perTradeMean() * 100),
                "STOPPED".equals(s.status()) ? " 已停开新仓" : "");
    }

    @Override
    public List<String> brief(Instant now) {
        List<String> b = new ArrayList<>();
        b.add("🩳 影子做空账本（U1/N3 方向：空；K1 多空中性；不接真钱）");
        b.add("解锁前做空 " + shortLine(stats(ShortBookRules.U1)) + "｜随机基准 " + shortLine(stats(ShortBookRules.U1_RANDOM)));
        b.add("新永续做空（事后补加的假设，只做前向验证）" + shortLine(stats(ShortBookRules.N3)) + "｜随机基准 "
                + shortLine(stats(ShortBookRules.N3_RANDOM)));
        b.add("市场中性（多 BTC / 空高波动山寨）" + shortLine(stats(ShortBookRules.K1)) + "｜随机基准 " + shortLine(stats(ShortBookRules.K1_RANDOM))
                + "｜无开关版 " + shortLine(stats(ShortBookRules.K1_STOP_ONLY)));
        List<Unlock> up = upcomingU1(now);
        b.add("未来 7 天符合 U1 条件的解锁：" + (up.isEmpty() ? "无" : up.stream().map(ShortBookReport::unlockText).collect(Collectors.joining("，"))));
        return b;
    }

    @Override
    public List<String> full(Instant now) {
        List<String> f = new ArrayList<>();
        f.add("## 影子做空账本（U1/N3 方向：空；K1 多空中性；不接真钱）");
        f.add("");
        f.add("规则见 docs/规则说明.md 第 19 节：每笔名义 1,000U、1 倍，资金费逐期计入，往返成本 0.31%，价格翻倍按爆仓记账；"
                + "净值回撤 > 25% 停开新仓。评估到约 2027-03-01，和同一账本里的随机基准比每笔均值。"
                + "K1（2026-12-11 起）：每周一多 BTC 10,000U / 空 7 天波动最高的 20% 山寨合计 10,000U，周日收盘开、下周日收盘平；和 K1R 比每周合计。");
        f.add("");
        for (String book : ShortBookRules.BOOKS) {
            f.add("- " + line(stats(book)));
        }
        f.add("");
        f.add("### 持仓");
        for (String book : ShortBookRules.BOOKS) {
            for (Pos p : store.positions(book)) {
                if (!p.open()) continue;
                f.add(String.format(Locale.ROOT, "- %s %s%s 开 %s 收盘 %.8g → 计划 %s 收盘平；现价 %s，资金费 %+.2f U（%d 期），浮动 %+.2f U",
                        book, p.isLong() ? "多 " : "", p.symbol(), p.entryDay(), p.entryPrice(), p.exitDay(),
                        p.markPrice() == null ? "-" : String.format(Locale.ROOT, "%.8g", p.markPrice()), p.fundingUsdt(),
                        p.fundingCount(), p.markNet()));
            }
        }
        f.add("");
        List<Unlock> up = upcomingU1(now);
        f.add("### 未来 7 天符合 U1 条件的解锁（" + up.size() + " 个）");
        up.forEach(u -> f.add(String.format(Locale.ROOT, "- %s（%s）%s 解锁，占解锁前流通 %.2f%%", u.perp(), u.slug(), u.unlockDay(),
                u.frac() * 100)));
        return f;
    }
}
