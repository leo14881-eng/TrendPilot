package com.trendpilot.backtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import com.trendpilot.btcdaily.BtcDailyProperties;
import com.trendpilot.btcdaily.BtcGridStudy;
import com.trendpilot.market.Kline;

/**
 * BTC 每日短线方案 B：加仓后跟踪最高价要不要重置（研究，审查清单第 4 条）。
 * A = 现行（最高价从第一笔买入价起记，加仓不重置）；B = 加仓后重置为加仓价，等新均价 +3% 才启动跟踪。
 * 其余参数全部取 application.yml 的线上值，调用线上同一套 BtcDailyRules，15m K 线撮合，不止损、不卖亏。
 * 参数：数据目录 输出目录 [起始月 结束月 最后一天 回测开始日 验证期开始日 随机次数]
 */
public final class BtcTrailResetStudyMain {

    private BtcTrailResetStudyMain() {
    }

    static final String[] CATS = {"上涨", "震荡", "下跌", "暴跌", "暴跌后反弹"};

    public static void main(String[] args) throws Exception {
        Path dataDir = Path.of(args.length > 0 ? args[0] : "backtest-data");
        Path outDir = Path.of(args.length > 1 ? args[1] : "backtest-out");
        YearMonth from = YearMonth.parse(args.length > 2 ? args[2] : "2019-08");
        YearMonth to = YearMonth.parse(args.length > 3 ? args[3] : "2026-11");
        LocalDate lastDay = args.length > 4 ? LocalDate.parse(args[4]) : LocalDate.of(2026, 12, 5);
        LocalDate tradeFrom = LocalDate.parse(args.length > 5 ? args[5] : "2020-01-01");
        LocalDate validFrom = LocalDate.parse(args.length > 6 ? args[6] : "2024-06-01");
        int seeds = args.length > 7 ? Integer.parseInt(args[7]) : 200;
        Files.createDirectories(outDir);

        List<Kline> daily = BtcGridStudyMain.load(new Archive(dataDir.resolve("btc-1d"), "1d"), "1d", from, to, lastDay, 86_400_000L);
        List<Kline> bars = BtcGridStudyMain.load(new Archive(dataDir.resolve("btc-15m"), "15m"), "15m", from, to, lastDay, 15 * 60_000L);
        System.out.println("日线 " + daily.size() + " 根，15m " + bars.size() + " 根");

        List<PropertySource<?>> sources = new ArrayList<>(new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml")));
        BtcDailyProperties live = new Binder(ConfigurationPropertySources.from(sources)).bind("trendpilot.btc-daily", BtcDailyProperties.class).get();
        BtcDailyProperties a = live.withResetPeakOnAdd(false);
        BtcDailyProperties b = live.withResetPeakOnAdd(true);
        var ctx = BtcGridStudy.filterContext(live);

        StringBuilder md = new StringBuilder();
        md.append("# BTC 每日短线方案 B：加仓后最高价是否重置（A 现行 / B 重置）\n\n");
        md.append(String.format(Locale.ROOT, "数据：data.binance.vision BTCUSDT 日线 + 15m，%s ～ %s；验证期从 %s 起。参数：线上 %s（%s，档位 %s，激活 +%.1f%%，回落 %.1f×ATR，保底 +%.1f%%，%d 天降到 +%.1f%%），"
                        + "手续费 %.2f%%，滑点 %.0f bp，下跌趋势 + 议息日过滤开。不止损、不卖亏。\n\n",
                tradeFrom, lastDay, validFrom, live.version(), live.exit().mode(), live.tranches(), live.exit().activatePct(),
                live.exit().giveAtr(), live.exit().floorPct(), live.exit().timeoutDays(), live.exit().timeoutTargetPct(),
                live.feeRate() * 100, live.slippageBps()));

        md.append("| 区间 | 方案 | 轮数 | 胜率 | 已实现 U | 期末浮动 U | 合计 U | 每轮平均 U | 最大回撤 U | 最大浮亏 U | 最长持仓天 | 持仓天数 |\n");
        md.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");
        BtcGridStudy.Run fa = BtcGridStudy.run("A", daily, bars, tradeFrom, a, ctx);
        BtcGridStudy.Run fb = BtcGridStudy.run("B", daily, bars, tradeFrom, b, ctx);
        BtcGridStudy.Run va = BtcGridStudy.run("A", daily, bars, validFrom, a, ctx);
        BtcGridStudy.Run vb = BtcGridStudy.run("B", daily, bars, validFrom, b, ctx);
        LocalDate oneYear = lastDay.minusDays(365);
        BtcGridStudy.Run ra = BtcGridStudy.run("A", daily, bars, oneYear, a, ctx);
        BtcGridStudy.Run rb = BtcGridStudy.run("B", daily, bars, oneYear, b, ctx);
        row(md, "全期", fa);
        row(md, "全期", fb);
        row(md, "验证期", va);
        row(md, "验证期", vb);
        row(md, "近 1 年", ra);
        row(md, "近 1 年", rb);

        md.append("\n## 五类行情（全期，按开仓那天归类：轮数 / 盈亏 U）\n\n| 行情 | A | B |\n|---|---|---|\n");
        for (String c : CATS) {
            double[] x = fa.cat().get(c), y = fb.cat().get(c);
            md.append(String.format(Locale.ROOT, "| %s | %.0f / %.0f | %.0f / %.0f |\n", c, x[0], x[1], y[0], y[1]));
        }
        md.append("\n## 按年（合计盈亏 U）\n\n| 年 | A | B |\n|---|---:|---:|\n");
        for (Integer y : new java.util.TreeSet<>(fa.byYear().keySet())) {
            double[] x = fa.byYear().get(y), z = fb.byYear().getOrDefault(y, new double[]{0, 0});
            md.append(String.format(Locale.ROOT, "| %d | %.0f | %.0f |\n", y, x[x.length > 1 ? 1 : 0], z[z.length > 1 ? 1 : 0]));
        }

        // 随机基准：同一组随机"允许开新一轮"的日子（约一半），A、B 各跑一次，看 B 赢的比例
        int bWins = 0;
        double sumDiff = 0;
        for (int s = 0; s < seeds; s++) {
            long seed = 1000L + s;
            java.util.Map<LocalDate, Boolean> allow = new java.util.HashMap<>();
            Random rnd = new Random(seed);
            for (LocalDate d = tradeFrom; !d.isAfter(lastDay); d = d.plusDays(1)) allow.put(d, rnd.nextBoolean());
            var xa = BtcGridStudy.run("A", daily, bars, tradeFrom, a, ctx, d -> allow.getOrDefault(d, false));
            var xb = BtcGridStudy.run("B", daily, bars, tradeFrom, b, ctx, d -> allow.getOrDefault(d, false));
            if (xb.total() > xa.total()) bWins++;
            sumDiff += xb.total() - xa.total();
        }
        md.append(String.format(Locale.ROOT, "\n## 随机基准\n\n%d 组随机开仓日（每天 50%% 概率允许开新一轮，A、B 用同一组日子）：B 合计高于 A 的 %d 组（%.0f%%），平均差 %+.0f U。\n",
                seeds, bWins, bWins * 100.0 / seeds, sumDiff / seeds));

        Files.writeString(outDir.resolve("report.md"), md.toString());
        System.out.println(md);
    }

    private static void row(StringBuilder md, String period, BtcGridStudy.Run r) {
        double mean = r.rounds() == 0 ? 0 : r.realized() / r.rounds();
        md.append(String.format(Locale.ROOT, "| %s | %s | %d | %.0f%% | %.0f | %.0f | %.0f | %.1f | %.0f | %.0f | %d | %d |\n", period, r.name(),
                r.rounds(), r.rounds() == 0 ? 0 : r.wins() * 100.0 / r.rounds(), r.realized(), r.endUnrealized(), r.total(), mean,
                r.maxDd(), r.maxFloatLoss(), r.maxHoldDays(), r.heldDays()));
    }
}
