package com.trendpilot.shortbook;

import static com.trendpilot.shortbook.ShortBookRules.CAPITAL;
import static com.trendpilot.shortbook.ShortBookRules.closeMs;
import static com.trendpilot.shortbook.ShortBookRules.dayOf;
import static com.trendpilot.shortbook.ShortBookRules.startMs;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.trendpilot.market.BybitClient.FundingRate;
import com.trendpilot.market.BybitClient.PerpInstrument;
import com.trendpilot.market.Kline;
import com.trendpilot.shortbook.ShortBookStore.Instrument;
import com.trendpilot.shortbook.ShortBookStore.Pos;
import com.trendpilot.shortbook.ShortBookStore.Unlock;

/**
 * 影子做空账本的一次运行（规则见 {@link ShortBookRules}）。顺序：
 * <ol>
 * <li>每天第一次运行刷新 Bybit USDT 永续合约列表（1 次请求）和 DefiLlama 解锁数据（索引 1 次 + 只抓有候选事件的协议文件）；</li>
 * <li>已开仓位：取日线（每个持仓 1 次）判断爆仓线、按期计入资金费（每个持仓 1 次），到期按计划日收盘平仓，否则按最新价估值；</li>
 * <li>U1、N3 净值回撤超 25% 停开新仓；</li>
 * <li>开新仓：U1（今天数据抓到了才开）、N3，并给每笔开一个随机基准（同样持有期、随机挑一个老合约）。</li>
 * </ol>
 * 任何数据缺失都只导致"不动作"：抓不到解锁数据当天不开 U1；取不到行情的持仓本轮不估值、不平仓，下一轮再试。
 */
@Component
public class ShortBookService {

    private static final Logger log = LoggerFactory.getLogger(ShortBookService.class);

    static final String SRC_EMISSIONS = "EMISSIONS";
    static final String SRC_INSTRUMENTS = "INSTRUMENTS";
    static final String SRC_N3_SCAN = "N3_SCAN";
    /** 每个数据源每天最多尝试次数（任务每 8 小时一次，另有启动后一次）。 */
    static final int MAX_TRIES_PER_DAY = 4;
    /** 索引预筛：当前流通 0.5% 以上才去抓协议文件，正式判断用协议文件按登记规则算（≥ 1%）。 */
    static final double INDEX_PREFILTER = 0.005;
    /** 预筛看未来几天（报告列未来 7 天）。 */
    static final int LOOKAHEAD_DAYS = 8;
    /** 到计划平仓日后资金费仍取不全，最多再等 2 天，之后按已计入的资金费平仓并注明。 */
    static final Duration FUNDING_GRACE = Duration.ofDays(2);
    static final int RANDOM_TRIES = 5;
    /** 随机基准最多补到开仓日后第几天。 */
    static final int BASELINE_CATCHUP_DAYS = 3;

    public record Outcome(List<String> actions, List<String> problems, boolean instrumentsOk, boolean emissionsOk) {
    }

    private final ShortBookStore store;
    private final PerpMarket market;
    private final UnlockSource unlocks;
    private final Alerts alerts;

    /** 只给停开新仓、爆仓发一条通知（由任务层接 Telegram）。 */
    public interface Alerts {
        void send(String key, String text);

        Alerts NONE = (k, t) -> { };
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ShortBookService(ShortBookStore store, PerpMarket market, UnlockSource unlocks) {
        this(store, market, unlocks, Alerts.NONE);
    }

    ShortBookService(ShortBookStore store, PerpMarket market, UnlockSource unlocks, Alerts alerts) {
        this.store = store;
        this.market = market;
        this.unlocks = unlocks;
        this.alerts = alerts;
    }

    /** 用户停用的账本 → 原因：停开新仓，已有持仓按计划平仓，记账保留。 */
    private Map<String, String> retired = Map.of();

    /** 配置写法："N3=原因"，多个用分号隔开。 */
    @org.springframework.beans.factory.annotation.Autowired
    void setRetired(@org.springframework.beans.factory.annotation.Value("${trendpilot.short-books.retired:}") String config) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String part : config == null ? new String[0] : config.split(";")) {
            if (part.isBlank()) continue;
            int eq = part.indexOf('=');
            String book = (eq < 0 ? part : part.substring(0, eq)).trim();
            if (!ShortBookRules.BOOKS.contains(book)) throw new IllegalArgumentException("没有这个做空账本：" + book);
            m.put(book, eq < 0 ? "" : part.substring(eq + 1).trim());
        }
        retired = Map.copyOf(m);
    }

    private void applyRetired(Instant now, List<String> actions) {
        retired.forEach((book, why) -> {
            if (!active(book)) return;
            String note = "用户停用：停开新仓，持仓按计划平" + (why.isEmpty() ? "" : "（" + why + "）");
            store.stop(book, now, note);
            store.event(book, now, "RETIRED", null, null, note);
            actions.add(book + " " + note);
        });
    }

    public synchronized Outcome run(Instant now) {
        return run(now, Alerts.NONE);
    }

    public synchronized Outcome run(Instant now, Alerts notify) {
        Alerts a = notify == Alerts.NONE ? alerts : notify;
        store.ensureBooks(now);
        LocalDate today = ShortBookRules.today(now);
        List<String> actions = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        applyRetired(now, actions);
        boolean instOk = refreshInstruments(today, now, problems);
        boolean unlockOk = instOk && refreshUnlocks(today, now, problems);
        for (Pos p : store.open()) {
            try {
                update(p, now, actions, problems, a);
            } catch (RuntimeException e) {
                problems.add(p.book() + " " + p.symbol() + " 本轮不估值：" + e.getMessage());
                log.warn("影子做空账本：{} {} 本轮跳过：{}", p.book(), p.symbol(), e.toString());
            }
        }
        checkDrawdown(now, actions, a);
        if (instOk) {
            enterU1(today, now, unlockOk, actions, problems);
            enterN3(today, now, actions, problems);
            fillMissingBaselines(today, now, actions, problems);
            // 开关只在周一（要开新仓）或 K1 / K1R 有持仓时才算，省请求
            boolean needGate = ShortBookRules.k1EntryDayFor(today) != null
                    || store.open().stream().anyMatch(p -> ShortBookRules.gatedBook(p.book()));
            Boolean gate = needGate ? k1Gate(today, now, actions, problems) : null;
            enterK1(today, now, Boolean.FALSE.equals(gate), actions, problems);
        } else {
            noData(ShortBookRules.U1, today, now, "Bybit 永续合约列表今天没取到，不开新仓");
            noData(ShortBookRules.N3, today, now, "Bybit 永续合约列表今天没取到，不开新仓");
        }
        for (String b : ShortBookRules.BOOKS) store.equity(b, now);
        return new Outcome(actions, problems, instOk, unlockOk);
    }

    // ---------- 数据源

    private boolean refreshInstruments(LocalDate today, Instant now, List<String> problems) {
        if (store.okDay(SRC_INSTRUMENTS).filter(today.toString()::equals).isPresent()) return true;
        if (store.triesToday(SRC_INSTRUMENTS, today) >= MAX_TRIES_PER_DAY) return false;
        try {
            List<PerpInstrument> list = market.instruments().stream()
                    .filter(i -> "USDT".equals(i.quoteCoin()) && "LinearPerpetual".equals(i.contractType()))
                    .toList();
            if (list.isEmpty()) throw new ShortBookDataException("Bybit 永续合约列表为空");
            store.replaceInstruments(list, now);
            store.sourceTried(SRC_INSTRUMENTS, today, true, now, null);
            return true;
        } catch (RuntimeException e) {
            store.sourceTried(SRC_INSTRUMENTS, today, false, now, e.getMessage());
            problems.add("Bybit 永续合约列表：" + e.getMessage());
            log.warn("影子做空账本：取不到 Bybit 永续合约列表：{}", e.toString());
            return false;
        }
    }

    /** 代币符号 → Bybit USDT 永续（先找 SYMBOLUSDT，再找 1000SYMBOLUSDT）；没有返回 null。 */
    static String perpFor(String symbol, Map<String, Instrument> bySymbol) {
        if (symbol == null || symbol.isEmpty()) return null;
        for (String s : List.of(symbol + "USDT", "1000" + symbol + "USDT")) {
            if (bySymbol.containsKey(s)) return s;
        }
        return null;
    }

    /** 合约 → 代币符号（去掉 1000 之类的前缀），用来和解锁索引对照。 */
    static String tokenOf(Instrument i) {
        return i.base().replaceFirst("^10+(?=[A-Z])", "");
    }

    private Map<String, Instrument> instrumentMap() {
        Map<String, Instrument> m = new HashMap<>();
        for (Instrument i : store.instruments()) m.put(i.symbol(), i);
        return m;
    }

    private boolean refreshUnlocks(LocalDate today, Instant now, List<String> problems) {
        if (store.okDay(SRC_EMISSIONS).filter(today.toString()::equals).isPresent()) return true;
        if (store.triesToday(SRC_EMISSIONS, today) >= MAX_TRIES_PER_DAY) return false;
        Map<String, Instrument> inst = instrumentMap();
        try {
            List<UnlockSource.IndexEntry> index = unlocks.index(today.minusDays(30), today.plusDays(60));
            if (index.isEmpty()) throw new ShortBookDataException("DefiLlama 解锁索引为空");
            List<String[]> big = new ArrayList<>();
            Map<String, UnlockSource.IndexEntry> candidates = new LinkedHashMap<>();
            for (UnlockSource.IndexEntry e : index) {
                if (e.circSupply() <= 0 || e.symbol().isEmpty()) continue;
                for (UnlockSource.IndexCliff c : e.cliffs()) {
                    double f = c.tokens() / e.circSupply();
                    if (f >= ShortBookRules.MIN_UNLOCK_FRAC) big.add(new String[]{e.symbol(), c.day().toString(), Double.toString(f)});
                    if (f >= INDEX_PREFILTER && !c.day().isBefore(today) && !c.day().isAfter(today.plusDays(LOOKAHEAD_DAYS))
                            && perpFor(e.symbol(), inst) != null) {
                        candidates.putIfAbsent(e.slug(), e);
                    }
                }
            }
            store.replaceIndexCliffs(big);
            boolean allOk = true;
            for (UnlockSource.IndexEntry e : candidates.values()) {
                if (store.protocolFetchedOn(e.slug(), today)) continue;
                try {
                    JsonNode file = unlocks.protocol(e.slug());
                    store.clearFutureUnlocks(e.slug(), today.minusDays(1));
                    String perp = perpFor(e.symbol(), inst);
                    for (ShortBookRules.Cliff c : ShortBookRules.cliffs(file)) {
                        if (c.day().isBefore(today.minusDays(1)) || c.day().isAfter(today.plusDays(60))) continue;
                        store.upsertUnlock(new Unlock(e.slug(), c.day(), e.symbol(), perp, c.tokens(), c.circBefore(), c.frac(),
                                today.toString()), now);
                    }
                    // 没有 cliff 也留一行占位（fetched_day = 今天），重试时不再抓
                    if (!store.protocolFetchedOn(e.slug(), today)) {
                        store.upsertUnlock(new Unlock(e.slug(), LocalDate.EPOCH, e.symbol(), perp, 0, 0, 0, today.toString()), now);
                    }
                } catch (ShortBookDataException ex) {
                    if (ex.notFound()) {
                        problems.add("DefiLlama 没有 emissions/" + e.slug() + "（跳过这个协议）");
                        continue;
                    }
                    allOk = false;
                    problems.add("DefiLlama emissions/" + e.slug() + "：" + ex.getMessage());
                    if (ex.getMessage() != null && ex.getMessage().contains("429")) break;
                }
            }
            store.sourceTried(SRC_EMISSIONS, today, allOk, now, allOk ? null : "部分协议文件没取到");
            return allOk;
        } catch (RuntimeException e) {
            store.sourceTried(SRC_EMISSIONS, today, false, now, e.getMessage());
            problems.add("DefiLlama 解锁数据：" + e.getMessage());
            log.warn("影子做空账本：取不到 DefiLlama 解锁数据，今天不开 U1：{}", e.toString());
            return false;
        }
    }

    // ---------- 持仓

    private void update(Pos p, Instant now, List<String> actions, List<String> problems, Alerts a) {
        LocalDate today = ShortBookRules.today(now);
        long nowMs = now.toEpochMilli();
        long exitCloseMs = closeMs(p.exitDay());
        int limit = (int) Math.min(200, ChronoUnit.DAYS.between(p.entryDay(), today) + 3);
        List<Kline> bars = market.dailyKlines(p.symbol(), limit);
        Double maxHigh = p.maxHigh();
        Kline exitBar = null;
        Kline last = null;
        // K1 / K1R 空单：日线最高价碰到开仓价 × 1.25 按止损平（跳空高开按开盘价），先于爆仓线判断
        double stop = !p.isLong() && ShortBookRules.k1Book(p.book()) ? p.entryPrice() * (1 + ShortBookRules.K1_STOP_PCT) : 0;
        Kline stopBar = null;
        for (Kline k : bars) {
            if (k.openTime() < closeMs(p.entryDay()) || k.openTime() > startMs(p.exitDay())) continue;
            maxHigh = maxHigh == null ? k.high() : Math.max(maxHigh, k.high());
            if (k.openTime() == startMs(p.exitDay())) exitBar = k;
            if (stopBar == null && stop > 0 && k.high() >= stop) stopBar = k;
            last = k;
        }
        if (stopBar == null) stop = 0;
        if (!p.isLong() && stop == 0 && maxHigh != null && ShortBookRules.liquidated(p.entryPrice(), maxHigh)) {
            double px = p.entryPrice() * ShortBookRules.LIQUIDATION_MULT;
            store.mark(p.id(), maxHigh, px, -p.notional(), now);
            store.close(p, px, "LIQUIDATED", -p.notional(), now,
                    String.format(Locale.ROOT, "日线最高 %.8g ≥ 开仓价 2 倍，按爆仓记账（实盘会被强平）", maxHigh));
            actions.add(p.book() + " " + p.symbol() + " 触及爆仓线，亏 " + Math.round(p.notional()) + " U");
            a.send("shortbook:liq:" + p.book() + ":" + p.id(), String.format(Locale.ROOT,
                    "🩳 影子做空 %s：%s 价格翻倍触及 1 倍空单爆仓线，按爆仓记账 −%.0f U（影子，不涉及真钱）", p.book(), p.symbol(),
                    p.notional()));
            return;
        }
        // 资金费：[已计到, min(现在, 计划平仓时刻)) 内的每一期
        double funding = p.fundingUsdt();
        long fundedUntil = p.fundingUntilMs();
        long until = Math.min(nowMs, stopBar != null ? Math.max(stopBar.openTime(), fundedUntil) : exitCloseMs);
        if (until > fundedUntil) {
            try {
                double sum = 0;
                int n = 0;
                for (FundingRate f : market.funding(p.symbol(), fundedUntil, until - 1)) {
                    if (f.timeMs() < fundedUntil || f.timeMs() >= until) continue;
                    sum += (p.isLong() ? -1 : 1) * f.rate() * p.notional();   // 正费率多付空收
                    n++;
                }
                store.addFunding(p, sum, n, until, now);
                funding += sum;
                fundedUntil = until;
            } catch (RuntimeException e) {
                problems.add(p.book() + " " + p.symbol() + " 资金费本轮没取到：" + e.getMessage());
            }
        }
        if (stopBar != null) {
            // 开仓时就挂好的止损单：碰到止损价按止损价成交，跳空高开按开盘价；逐仓 1 倍，最多亏掉这一个币自己的保证金（= 名义），
            // 跳空超过 2 倍时按强平记账，不会动到别的币
            double raw = Math.max(stop, stopBar.open());
            double fill = Math.min(raw, p.entryPrice() * ShortBookRules.LIQUIDATION_MULT);
            double pnl = net(p, fill, funding);
            store.mark(p.id(), maxHigh, fill, pnl, now);
            store.close(p, fill, raw > fill ? "LIQUIDATED" : "STOPPED", pnl, now,
                    String.format(Locale.ROOT, "%s 日线最高 %.8g ≥ 开仓价 × %.2f，止损", dayOf(stopBar.openTime()), stopBar.high(),
                            1 + ShortBookRules.K1_STOP_PCT));
            actions.add(String.format(Locale.ROOT, "%s %s 止损 %+.2f U", p.book(), p.symbol(), pnl));
            return;
        }
        if (nowMs >= exitCloseMs) {
            if (exitBar == null) {
                problems.add(p.book() + " " + p.symbol() + " 缺 " + p.exitDay() + " 日线，暂不平仓");
                return;
            }
            boolean fundingComplete = fundedUntil >= exitCloseMs;
            if (!fundingComplete && now.isBefore(Instant.ofEpochMilli(exitCloseMs).plus(FUNDING_GRACE))) {
                problems.add(p.book() + " " + p.symbol() + " 资金费没取全，暂不平仓");
                return;
            }
            double pnl = net(p, exitBar.close(), funding);
            store.mark(p.id(), maxHigh, exitBar.close(), pnl, now);
            store.close(p, exitBar.close(), "PLANNED", pnl, now, fundingComplete ? null : "资金费只计到 " + Instant.ofEpochMilli(fundedUntil));
            actions.add(String.format(Locale.ROOT, "%s %s 平仓 %+.2f U", p.book(), p.symbol(), pnl));
            return;
        }
        if (last == null) return;   // 开仓后的第一根日线还没出来
        store.mark(p.id(), maxHigh, last.close(), net(p, last.close(), funding), now);
    }

    static double net(Pos p, double price, double funding) {
        double f = funding / p.notional();
        return (p.isLong() ? ShortBookRules.longNet(p.entryPrice(), price, f) : ShortBookRules.shortNet(p.entryPrice(), price, f))
                * p.notional();
    }

    static final String BREAKER = "BREAKER";

    /** K1 / K1S 熔断中（停到记下的恢复时刻）。 */
    boolean k1Paused(String book, Instant now) {
        Double until = store.lastEventAmount(book, BREAKER);
        return until != null && now.toEpochMilli() < until;
    }

    private void checkDrawdown(Instant now, List<String> actions, Alerts a) {
        for (String book : List.of(ShortBookRules.U1, ShortBookRules.N3, ShortBookRules.K1, ShortBookRules.K1_STOP_ONLY)) {
            var st = store.state(book).orElse(null);
            if (st == null) continue;
            double nav = CAPITAL + store.realized(book) + store.unrealized(book);
            double peak = Math.max(st.navPeak(), nav);
            if (peak > st.navPeak()) store.updatePeak(book, peak);
            if (book.equals(ShortBookRules.K1) || book.equals(ShortBookRules.K1_STOP_ONLY)) {
                k1Breaker(book, st, nav, peak, now, actions, a);
                continue;
            }
            double dd = (peak - nav) / peak;
            if (st.active() && dd > ShortBookRules.DD_STOP) {
                String note = String.format(Locale.ROOT, "净值回撤 %.1f%% > 25%%，停开新仓，持仓按规则平", dd * 100);
                store.stop(book, now, note);
                store.event(book, now, "DD_STOP", null, nav, note);
                actions.add(book + " " + note);
                a.send("shortbook:ddstop:" + book, "🩳 影子做空 " + book + "：" + note + "（影子，不涉及真钱）");
            }
        }
    }

    /**
     * K1 / K1S 熔断：账本净值从高点亏到 K1_BREAKER_U 就把这个账本的仓位全部按最新估值平掉、停 4 周；
     * 累计亏到 K1_HARD_STOP_U 就全部平掉并永久停。只动这个账本，不影响其他账本。
     */
    private void k1Breaker(String book, ShortBookStore.State st, double nav, double peak, Instant now, List<String> actions, Alerts a) {
        boolean hard = CAPITAL - nav >= ShortBookRules.K1_HARD_STOP_U;
        boolean trip = peak - nav >= ShortBookRules.K1_BREAKER_U && !k1Paused(book, now);
        if (!st.active() || !(hard || trip)) return;
        List<Pos> open = store.open().stream().filter(p -> p.book().equals(book)).toList();
        if (open.isEmpty() && !hard) return;
        for (Pos p : open) {
            double px = p.markPrice() != null ? p.markPrice() : p.entryPrice();
            store.close(p, px, BREAKER, p.markNet(), now, String.format(Locale.ROOT, "%s：按最新估值平仓", hard ? "账本亏到硬底线" : "账本熔断"));
        }
        double after = CAPITAL + store.realized(book);
        String note;
        if (hard) {
            note = String.format(Locale.ROOT, "累计亏 %.0f U ≥ 本金 40%%，全部平仓并永久停", CAPITAL - after);
            store.stop(book, now, note);
            store.event(book, now, "DD_STOP", null, after, note);
        } else {
            long until = now.plus(ShortBookRules.K1_BREAKER_PAUSE).toEpochMilli();
            note = String.format(Locale.ROOT, "从高点 %.0f 亏到 %.0f（≥ %.0f U），全部平仓，停到 %s", peak, nav, ShortBookRules.K1_BREAKER_U,
                    Instant.ofEpochMilli(until).toString().substring(0, 10));
            store.event(book, now, BREAKER, null, (double) until, note);
        }
        store.updatePeak(book, after);   // 恢复时高点从这里重新算
        actions.add(book + " " + note);
        a.send("shortbook:breaker:" + book + ":" + now.toString().substring(0, 10), "🩳 影子 " + book + "：" + note + "（影子，不涉及真钱）");
    }

    // ---------- 开仓

    private void noData(String book, LocalDate today, Instant now, String why) {
        if (!store.eventToday(book, "NO_DATA", today)) store.event(book, now, "NO_DATA", null, null, why);
    }

    /** 某个合约某天（UTC）的已收盘日线收盘价；还没收盘或取不到时返回 null。 */
    private Double closeOf(String symbol, LocalDate day, Instant now, int limit) {
        if (now.toEpochMilli() < closeMs(day)) return null;
        for (Kline k : market.dailyKlines(symbol, limit)) {
            if (k.openTime() == startMs(day)) return k.close();
        }
        return null;
    }

    private boolean active(String book) {
        return store.state(book).map(ShortBookStore.State::active).orElse(false);
    }

    private void enterU1(LocalDate today, Instant now, boolean unlockOk, List<String> actions, List<String> problems) {
        if (!active(ShortBookRules.U1)) return;
        if (!unlockOk) {
            noData(ShortBookRules.U1, today, now, "今天没取到 DefiLlama 解锁数据，不开新仓（已开仓位照常按规则平）");
            return;
        }
        Map<String, Instrument> inst = instrumentMap();
        LocalDate unlockDay = ShortBookRules.u1UnlockDayEnterableOn(today);
        LocalDate entryDay = ShortBookRules.u1EntryDay(unlockDay);
        Map<String, Unlock> byPerp = new LinkedHashMap<>();
        for (Unlock u : store.unlocks(unlockDay, unlockDay)) {
            if (u.perp() == null || u.frac() < ShortBookRules.MIN_UNLOCK_FRAC || !today.toString().equals(u.fetchedDay())) continue;
            byPerp.putIfAbsent(u.perp(), u);
        }
        for (Unlock u : byPerp.values()) {
            String key = u.perp() + ":" + unlockDay;
            if (store.exists(ShortBookRules.U1, key)) continue;
            Instrument i = inst.get(u.perp());
            if (i == null || !"Trading".equals(i.status())) continue;
            try {
                Double px = closeOf(u.perp(), entryDay, now, 3);
                if (px == null) {
                    problems.add("U1 " + u.perp() + " 缺 " + entryDay + " 收盘价，下一轮再试");
                    continue;
                }
                String detail = String.format(Locale.ROOT, "%s 解锁 %s，占解锁前流通 %.2f%%", u.slug(), unlockDay, u.frac() * 100);
                store.openPosition(ShortBookRules.U1, key, u.perp(), null, entryDay, unlockDay, px, now, detail);
                actions.add("U1 开空 " + u.perp() + "（" + detail + "）");
            } catch (RuntimeException e) {
                problems.add("U1 " + u.perp() + "：" + e.getMessage());
            }
        }
    }

    private void enterN3(LocalDate today, Instant now, List<String> actions, List<String> problems) {
        if (!active(ShortBookRules.N3)) return;
        if (store.okDay(SRC_N3_SCAN).filter(today.toString()::equals).isPresent()) return;
        boolean allOk = true;
        for (Instrument i : store.instruments()) {
            if (!"Trading".equals(i.status()) || ShortBookRules.excludedBase(i.symbol())) continue;
            LocalDate launch = dayOf(i.launchMs());
            if (launch.isBefore(today.minusDays(7)) || launch.isAfter(today.minusDays(ShortBookRules.N3_ENTRY_K + 1))) continue;
            try {
                List<Kline> bars = market.dailyKlines(i.symbol(), 200);
                if (bars.isEmpty() || bars.size() >= 200) continue;
                LocalDate first = dayOf(bars.get(0).openTime());
                if (!first.plusDays(ShortBookRules.N3_ENTRY_K + 1).equals(today)) continue;
                String key = i.symbol() + ":" + first;
                if (store.exists(ShortBookRules.N3, key)) continue;
                LocalDate entryDay = first.plusDays(ShortBookRules.N3_ENTRY_K);
                LocalDate exitDay = first.plusDays(ShortBookRules.N3_EXIT_K);
                Kline eb = bars.stream().filter(k -> k.openTime() == startMs(entryDay)).findFirst().orElse(null);
                if (eb == null || now.toEpochMilli() < closeMs(entryDay)) {
                    allOk = false;
                    problems.add("N3 " + i.symbol() + " 缺 " + entryDay + " 收盘价，下一轮再试");
                    continue;
                }
                String detail = "上线日 " + first + "（事后补加的假设，只做前向验证）";
                store.openPosition(ShortBookRules.N3, key, i.symbol(), null, entryDay, exitDay, eb.close(), now, detail);
                actions.add("N3 开空 " + i.symbol() + "（" + detail + "）");
            } catch (RuntimeException e) {
                allOk = false;
                problems.add("N3 " + i.symbol() + "：" + e.getMessage());
            }
        }
        if (allOk) store.sourceTried(SRC_N3_SCAN, today, true, now, null);
    }

    /** 最近几天开的主账本仓位还没有随机基准的，补开（失败下一轮再试）。 */
    private void fillMissingBaselines(LocalDate today, Instant now, List<String> actions, List<String> problems) {
        for (String main : List.of(ShortBookRules.U1, ShortBookRules.N3)) {
            String rbook = ShortBookRules.RANDOM_OF.get(main);
            for (Pos p : store.positions(main)) {
                // 开仓日后 BASELINE_CATCHUP_DAYS 天内都可以补（那天服务没跑或取不到价格，之后补上，不让基准永久缺一笔）
                if (!p.entryDay().isBefore(today) || p.entryDay().isBefore(today.minusDays(BASELINE_CATCHUP_DAYS))
                        || store.exists(rbook, "R:" + p.id())) continue;
                try {
                    openBaseline(rbook, p, today, now, actions);
                } catch (RuntimeException e) {
                    problems.add(rbook + " 随机基准（对应 " + p.symbol() + "）：" + e.getMessage());
                }
            }
        }
    }

    /** 随机基准的候选：上线满 60 天、在交易、不是 BTC/ETH、不是主账本这个币、基准账本里没有持仓；U1R 再排除前后 14 天内有 ≥1% 解锁的币。 */
    List<String> baselinePool(String rbook, Pos main, LocalDate today) {
        long maxLaunch = startMs(today.minusDays(ShortBookRules.RANDOM_MIN_AGE_DAYS));
        Set<String> held = store.positions(rbook).stream().filter(Pos::open).map(Pos::symbol).collect(Collectors.toSet());
        Set<String> nearUnlock = ShortBookRules.U1_RANDOM.equals(rbook)
                ? store.symbolsWithBigUnlock(main.entryDay().minusDays(ShortBookRules.RANDOM_UNLOCK_GAP_DAYS),
                        main.exitDay().plusDays(ShortBookRules.RANDOM_UNLOCK_GAP_DAYS))
                : Set.of();
        List<String> pool = new ArrayList<>();
        for (Instrument i : store.instruments()) {
            if (!"Trading".equals(i.status()) || i.launchMs() > maxLaunch || ShortBookRules.excludedBase(i.symbol())
                    || i.symbol().equals(main.symbol()) || held.contains(i.symbol()) || nearUnlock.contains(tokenOf(i))) {
                continue;
            }
            pool.add(i.symbol());
        }
        pool.sort(Comparator.naturalOrder());
        Collections.shuffle(pool, new Random(seed(rbook + ":" + main.id() + ":" + main.eventKey())));
        return pool;
    }

    static long seed(String s) {
        long h = 1125899906842597L;
        for (int i = 0; i < s.length(); i++) h = 31 * h + s.charAt(i);
        return h;
    }

    private void openBaseline(String rbook, Pos main, LocalDate today, Instant now, List<String> actions) {
        List<String> pool = baselinePool(rbook, main, today);
        int limit = (int) Math.min(200, ChronoUnit.DAYS.between(main.entryDay(), today) + 3);
        for (String sym : pool.subList(0, Math.min(RANDOM_TRIES, pool.size()))) {
            Double px;
            try {
                px = closeOf(sym, main.entryDay(), now, limit);
            } catch (RuntimeException e) {
                continue;
            }
            if (px == null) continue;
            store.openPosition(rbook, "R:" + main.id(), sym, main.id(), main.entryDay(), main.exitDay(), px, now,
                    "随机基准，对应 " + main.book() + " " + main.symbol());
            actions.add(rbook + " 随机基准开空 " + sym + "（对应 " + main.symbol() + "）");
            return;
        }
        throw new ShortBookDataException("候选 " + pool.size() + " 个，前 " + RANDOM_TRIES + " 个都取不到开仓日收盘价");
    }

    // ---------- K1 市场中性（2026-12-11）

    /** 一个候选合约在开仓时刻（周日收盘）之前的数据：前一天成交额、7 天小时波动、收盘价。 */
    record K1Coin(String symbol, double turnover, double vol, double close) {
    }

    /**
     * 每周一（UTC）用周日收盘之前的小时线选币：Bybit USDT 永续里前一天成交额前 100（≥ 3M U、上线满 30 天、不是 BTC/ETH/稳定币/黄金），
     * 7 天小时收益波动最高的 20% 各开 1 倍空单（合计 10,000U），同时开 BTCUSDT 多单 10,000U，周日收盘开、下周日收盘平。
     * K1R 同一时刻开同样结构，空头篮子换成可做池里随机挑的同样数量（固定种子）。数据不够就这一周不开。
     */
    private void enterK1(LocalDate today, Instant now, boolean gateOff, List<String> actions, List<String> problems) {
        LocalDate entry = ShortBookRules.k1EntryDayFor(today);
        if (entry == null) return;
        String week = "W:" + entry + ":";
        boolean wantGated = gateOff && active(ShortBookRules.K1) && !k1Paused(ShortBookRules.K1, now) && !(store.exists(ShortBookRules.K1, week + ShortBookRules.K1_LONG)
                && store.exists(ShortBookRules.K1_RANDOM, week + ShortBookRules.K1_LONG));
        boolean wantS = active(ShortBookRules.K1_STOP_ONLY) && !k1Paused(ShortBookRules.K1_STOP_ONLY, now) && !store.exists(ShortBookRules.K1_STOP_ONLY, week + ShortBookRules.K1_LONG);
        if (!wantGated && !wantS) return;
        long close = closeMs(entry);
        if (now.toEpochMilli() < close) return;
        try {
            List<K1Coin> el = k1Eligible(entry, problems);
            if (el == null) return;
            Double btc = closeOf(ShortBookRules.K1_LONG, entry, now, 3);
            if (btc == null) {
                problems.add("K1 缺 BTCUSDT " + entry + " 收盘价，下一轮再试");
                return;
            }
            int n = Math.max(1, (int) Math.round(el.size() * ShortBookRules.K1_SHORT_FRAC));
            List<K1Coin> byVol = new ArrayList<>(el);
            byVol.sort(Comparator.comparingDouble(K1Coin::vol).reversed());
            List<K1Coin> shorts = byVol.subList(0, n);
            List<K1Coin> pool = new ArrayList<>(el);
            pool.sort(Comparator.comparing(K1Coin::symbol));
            Collections.shuffle(pool, new Random(seed("K1R:" + entry)));
            List<K1Coin> random = pool.subList(0, n);
            LocalDate exit = entry.plusDays(ShortBookRules.K1_HOLD_DAYS);
            if (wantS) openK1(ShortBookRules.K1_STOP_ONLY, week, shorts, btc, entry, exit, now, el.size(), actions);
            if (wantGated) {
                openK1(ShortBookRules.K1, week, shorts, btc, entry, exit, now, el.size(), actions);
                openK1(ShortBookRules.K1_RANDOM, week, random, btc, entry, exit, now, el.size(), actions);
            }
        } catch (RuntimeException e) {
            problems.add("K1 " + entry + "：" + e.getMessage());
            noData(ShortBookRules.K1, today, now, "K1 本周选币数据没取全：" + e.getMessage());
        }
    }

    private void openK1(String book, String week, List<K1Coin> shorts, double btc, LocalDate entry, LocalDate exit, Instant now,
                        int poolSize, List<String> actions) {
        // 单币上限：每个空头最多 K1_MAX_SHORT_EACH（本金 2.5%）；币少时整条空头腿变小，BTC 多头腿跟着同额，保持中性
        double each = Math.min(ShortBookRules.K1_LEG / shorts.size(), ShortBookRules.K1_MAX_SHORT_EACH);
        double longLeg = each * shorts.size();
        int opened = 0;
        for (K1Coin c : shorts) {
            if (store.exists(book, week + c.symbol())) continue;
            store.openPosition(book, week + c.symbol(), c.symbol(), null, entry, exit, c.close(), each, "SHORT", now,
                    String.format(Locale.ROOT, "%s 空头腿：7 天小时波动 %.2f%%，前一天成交额 %.0f 万 U（可做池 %d 个）", book, c.vol(),
                            c.turnover() / 10_000, poolSize));
            opened++;
        }
        // BTC 多头腿最后开：前面中途失败时下一轮会补齐（已开的跳过）
        if (!store.exists(book, week + ShortBookRules.K1_LONG)) {
            store.openPosition(book, week + ShortBookRules.K1_LONG, ShortBookRules.K1_LONG, null, entry, exit, btc, longLeg,
                    "LONG", now, book + " 多头腿 BTCUSDT");
            opened++;
        }
        if (opened > 0) actions.add(String.format(Locale.ROOT, "%s 开本周仓位：多 BTC %.0f U，空 %d 个山寨各 %.0f U（%s 收盘 → %s 收盘）", book,
                longLeg, shorts.size(), each, entry, exit));
    }

    /** K1 可做池（按前一天成交额排序的前 100，再过滤）；数据不够返回 null 并记 NO_DATA。 */
    List<K1Coin> k1Eligible(LocalDate entry, List<String> problems) {
        long close = closeMs(entry);
        long minLaunch = startMs(entry.minusDays(ShortBookRules.K1_MIN_AGE_DAYS));
        Map<String, Double> t24 = market.turnover24h();
        List<String> pre = store.instruments().stream()
                .filter(i -> "Trading".equals(i.status()) && i.symbol().endsWith("USDT") && !ShortBookRules.excludedBase(i.symbol())
                        && !ShortBookRules.K1_EXCLUDED_BASES.contains(tokenOf(i)) && i.launchMs() <= minLaunch)
                .map(Instrument::symbol)
                .sorted(Comparator.comparingDouble((String x) -> -t24.getOrDefault(x, 0.0)))
                .limit(ShortBookRules.K1_PREFILTER).toList();
        List<K1Coin> coins = new ArrayList<>();
        int fails = 0;
        for (String sym : pre) {
            try {
                List<Kline> bars = market.hourlyKlines(sym, close - Duration.ofHours(1).toMillis(), 200).stream()
                        .filter(k -> k.openTime() < close).toList();
                if (bars.isEmpty() || bars.get(bars.size() - 1).openTime() != close - Duration.ofHours(1).toMillis()) continue;
                double turnover = 0;
                List<Double> closes = new ArrayList<>();
                for (Kline k : bars) {
                    if (k.openTime() >= close - Duration.ofHours(24).toMillis()) turnover += k.quoteVolume();
                    if (k.openTime() >= close - Duration.ofHours(169).toMillis()) closes.add(k.close());
                }
                coins.add(new K1Coin(sym, turnover, ShortBookRules.hourlyVol(closes, 168), bars.get(bars.size() - 1).close()));
            } catch (RuntimeException e) {
                fails++;
            }
        }
        if (fails > pre.size() / 10) {
            problems.add("K1 小时线有 " + fails + " 个没取到，下一轮再试");
            return null;
        }
        coins.sort(Comparator.comparingDouble((K1Coin c) -> -c.turnover()));
        List<K1Coin> el = coins.subList(0, Math.min(ShortBookRules.K1_POOL, coins.size())).stream()
                .filter(c -> c.turnover() >= ShortBookRules.K1_MIN_TURNOVER && !Double.isNaN(c.vol()) && c.close() > 0).toList();
        if (el.size() < ShortBookRules.K1_MIN_ELIGIBLE) {
            problems.add("K1 可做池只有 " + el.size() + " 个（< " + ShortBookRules.K1_MIN_ELIGIBLE + "），本周不开");
            return null;
        }
        return el;
    }

    static final String GATE = "GATE";

    /**
     * K1 山寨季开关 B60，每个 UTC 日算一次（记一条 GATE 事件，金额 = 宽度）：可做池（24h 成交额前 100 的合格永续）里
     * 昨天日收盘在 50 日均线上方的比例 ≥ 60% → 打开：K1 / K1R 全部按昨天收盘平仓，今天不开新仓。
     * 取不到数据返回 null（不开新仓，已有仓位照常按规则处理）。
     */
    Boolean k1Gate(LocalDate today, Instant now, List<String> actions, List<String> problems) {
        Double known = store.eventAmountToday(ShortBookRules.K1, GATE, today);
        double breadth;
        if (known != null) {
            breadth = known;
        } else {
            try {
                breadth = k1Breadth(today);
            } catch (RuntimeException e) {
                problems.add("K1 山寨季开关今天没算出来（不开新仓）：" + e.getMessage());
                return null;
            }
            boolean on = breadth >= ShortBookRules.K1_GATE_BREADTH;
            store.event(ShortBookRules.K1, now, GATE, null, breadth, String.format(Locale.ROOT, "山寨季开关 B60：%.0f%% 的山寨在 50 日线上方，%s",
                    breadth * 100, on ? "打开（全部平仓、不开新仓）" : "关闭"));
        }
        boolean on = breadth >= ShortBookRules.K1_GATE_BREADTH;
        if (on) {
            LocalDate y = today.minusDays(1);
            for (Pos p : store.open()) {
                if (!ShortBookRules.gatedBook(p.book())) continue;
                try {
                    Double px = closeOf(p.symbol(), y, now, 3);
                    if (px == null) {
                        problems.add(p.book() + " " + p.symbol() + " 开关平仓缺 " + y + " 收盘价，下一轮再试");
                        continue;
                    }
                    double funding = p.fundingUsdt();
                    long until = Math.min(now.toEpochMilli(), closeMs(y));
                    if (until > p.fundingUntilMs()) {
                        double sum = 0;
                        int n = 0;
                        for (FundingRate f : market.funding(p.symbol(), p.fundingUntilMs(), until - 1)) {
                            if (f.timeMs() < p.fundingUntilMs() || f.timeMs() >= until) continue;
                            sum += (p.isLong() ? -1 : 1) * f.rate() * p.notional();
                            n++;
                        }
                        store.addFunding(p, sum, n, until, now);
                        funding += sum;
                    }
                    double pnl = net(p, px, funding);
                    store.mark(p.id(), p.maxHigh(), px, pnl, now);
                    store.close(p, px, GATE, pnl, now, String.format(Locale.ROOT, "山寨季开关打开（宽度 %.0f%%），按 %s 收盘平仓", breadth * 100, y));
                    actions.add(String.format(Locale.ROOT, "%s %s 山寨季开关平仓 %+.2f U", p.book(), p.symbol(), pnl));
                } catch (RuntimeException e) {
                    problems.add(p.book() + " " + p.symbol() + " 开关平仓：" + e.getMessage());
                }
            }
        }
        return on;
    }

    /** 可做池（合格永续按 24h 成交额前 100）里昨天收盘在 50 日均线上方的比例；有效币少于 50 个抛异常。 */
    double k1Breadth(LocalDate today) {
        long minLaunch = startMs(today.minusDays(ShortBookRules.K1_MIN_AGE_DAYS));
        Map<String, Double> t24 = market.turnover24h();
        List<String> pool = store.instruments().stream()
                .filter(i -> "Trading".equals(i.status()) && i.symbol().endsWith("USDT") && !ShortBookRules.excludedBase(i.symbol())
                        && !ShortBookRules.K1_EXCLUDED_BASES.contains(tokenOf(i)) && i.launchMs() <= minLaunch
                        && t24.getOrDefault(i.symbol(), 0.0) >= ShortBookRules.K1_MIN_TURNOVER)
                .map(Instrument::symbol)
                .sorted(Comparator.comparingDouble((String x) -> -t24.getOrDefault(x, 0.0)))
                .limit(ShortBookRules.K1_POOL).toList();
        int n = 0, up = 0, fails = 0;
        long todayStart = startMs(today);
        for (String sym : pool) {
            try {
                List<Double> closes = market.dailyKlines(sym, 52).stream().filter(k -> k.openTime() < todayStart).map(Kline::close).toList();
                Boolean a = ShortBookRules.aboveSma50(closes);
                if (a == null) continue;
                n++;
                if (a) up++;
            } catch (RuntimeException e) {
                fails++;
            }
        }
        if (fails > pool.size() / 10 || n < ShortBookRules.K1_MIN_ELIGIBLE) {
            throw new ShortBookDataException("有效 " + n + " 个，失败 " + fails + " 个");
        }
        return (double) up / n;
    }
}
