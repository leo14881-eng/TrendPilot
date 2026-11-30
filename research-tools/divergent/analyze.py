"""Analysis for A1/A2 (announcements), N1/N2 (Bybit new listings), S1 (spread), O1/O2 (options).
Usage: analyze.py OUT_DIR b1d.csv.gz [section...]"""
import sys, os, re, gzip, numpy as np, pandas as pd
OUT, B1D = sys.argv[1], sys.argv[2]
SECS = sys.argv[3:] or ["events", "newlist", "spread", "options"]
rng = np.random.default_rng(5)


def boot(x, n=5000):
    x = np.asarray(x, float); x = x[~np.isnan(x)]
    if len(x) < 2:
        return (np.nan, np.nan, np.nan, len(x))
    m = rng.choice(x, (n, len(x))).mean(1)
    return x.mean(), np.percentile(m, 2.5), np.percentile(m, 97.5), len(x)


def f(t):
    return f"n={t[3]} 均值 {t[0]*100:+.2f}% CI[{t[1]*100:+.2f}%,{t[2]*100:+.2f}%]"


def diffci(x, y, n=5000):
    x = np.asarray(x, float); y = np.asarray(y, float)
    m = ~(np.isnan(x) | np.isnan(y)); d = x[m] - y[m]
    return boot(d, n)


def events():
    meta = pd.read_csv(os.path.join(OUT, "ev_meta.csv.gz"))
    bars = pd.read_csv(os.path.join(OUT, "ev_bars.csv.gz"))
    print("事件（有 Bybit 数据）", len(meta), meta.groupby(["src", "venue"]).size().to_dict())
    print("时间范围", pd.to_datetime(meta.ts_ms.min(), unit="ms").date(), pd.to_datetime(meta.ts_ms.max(), unit="ms").date())
    res = []
    for (eid, sh), g in bars.groupby(["eid", "shift"]):
        g = g.set_index("min").sort_index()
        full = g.reindex(range(-60, 1441))
        c = full.c.ffill()
        if pd.isna(c.get(-1)) or pd.isna(full.o.get(2)):
            # entry needs a trade in the t0+2 bar; otherwise no action
            continue
        pre = c[-1]; ent = full.o[2]
        row = {"eid": eid, "shift": sh, "pre": pre, "ent": ent, "qv_entry_bar": full.qv.get(2)}
        for h in (1, 5, 15, 60, 1440):
            row[f"g{h}"] = c[h] / pre - 1 if not pd.isna(c[h]) else np.nan
            row[f"x{h}"] = c[h] / ent - 1 if not pd.isna(c[h]) else np.nan
        row["max60"] = full.h.loc[0:60].max() / pre - 1
        res.append(row)
    R = pd.DataFrame(res).merge(meta, on="eid")
    R["cost"] = np.where(R.venue == "spot", 0.004, 0.0031)
    R.to_csv("/home/claude/work/events_res.csv", index=False)
    for src in ("upbit", "binance"):
        E = R[(R.src == src) & (R["shift"] == 0)]
        if E.empty:
            print(f"== {src}: 无数据"); continue
        C = R[(R.src == src) & (R["shift"] != 0)]
        print(f"\n== {src}: 公告效应（公告前一分钟价格 → t0+h，毛收益）")
        for h in (1, 5, 15, 60, 1440):
            print(f"  +{h}分", f(boot(E[f'g{h}'])), "| 对照", f(boot(C[f'g{h}'])))
        print("  60 分钟内最高涨幅 中位", round(E.max60.median() * 100, 1), "% 均值", round(E.max60.mean() * 100, 1), "%")
        print(f"== {src}: 延迟 1 分钟进场（t0+2 开盘）后净收益（扣往返成本）")
        for h in (5, 15, 60, 1440):
            net = E[f"x{h}"] - E.cost
            cn = C[f"x{h}"] - C.cost
            # paired: event vs mean of its controls
            cm = C.groupby("eid")[f"x{h}"].mean()
            pe = E.set_index("eid")[f"x{h}"]
            j = pe.index.intersection(cm.index)
            dd = diffci(pe[j].values, cm[j].values)
            print(f"  持有到+{h}分", f(boot(net)), "胜率", round((net > 0).mean() * 100), "% 最差", round(net.min() * 100, 1),
                  "% | 对照净", f(boot(cn)), "| 事件-对照(配对)", f(dd))
        for yr, g in E.assign(y=pd.to_datetime(E.ts_ms, unit="ms").dt.year).groupby("y"):
            print("   ", yr, "n", len(g), "净+15分均值", round((g.x15 - g.cost).mean() * 100, 2), "% 毛+1分", round(g.g1.mean() * 100, 2), "%")
        print("   进场那根 1m 成交额中位(USDT)", round(E.qv_entry_bar.median()))


def newlist():
    d = pd.read_csv(os.path.join(OUT, "nl_daily.csv.gz"))
    # Bybit spot archive starts 2022-11-10: symbols whose first file is in Nov 2022 were already listed
    d = d[d.first_day > "2022-11-30"]
    b = pd.read_csv(B1D)
    btc = b[b.sym == "BTCUSDT"].set_index("day").c
    alts = b.pivot_table(index="day", columns="sym", values="c")
    syms = d.sym.unique()
    print("Bybit 现货新币（2022-12 ~ 2026-09 上线）", len(syms))
    piv = d.pivot_table(index="sym", columns="k", values="c")
    first = d.groupby("sym").first_day.first()
    o0 = d[d.k == 0].set_index("sym").o
    rows = []
    for s in piv.index:
        fd = (pd.Timestamp(first[s]) - pd.Timestamp("1970-01-01")).days
        r = {"sym": s, "fd": fd}
        for k in (1, 7, 14, 30, 60, 90):
            if k in piv.columns and not pd.isna(piv.at[s, k]):
                r[f"r0_{k}"] = piv.at[s, k] / piv.at[s, 0] - 1 if 0 in piv.columns and not pd.isna(piv.at[s, 0]) else np.nan
                r[f"r1_{k}"] = piv.at[s, k] / piv.at[s, 1] - 1 if not pd.isna(piv.at[s, 1]) else np.nan
                if fd + 1 in btc.index and fd + k in btc.index:
                    r[f"btc1_{k}"] = btc[fd + k] / btc[fd + 1] - 1
                # random existing alt (listed >= 180 days on Binance)
                ok = alts.columns[(alts.loc[:fd + 1 - 180].notna().any()) & alts.loc[fd + 1].notna() if fd + 1 in alts.index else []] if fd + 1 in alts.index else []
                ok = [x for x in ok if x != "BTCUSDT" and fd + k in alts.index and not pd.isna(alts.at[fd + k, x])]
                if ok:
                    pick = rng.choice(ok, min(10, len(ok)), replace=False)
                    r[f"rnd1_{k}"] = float(np.mean([alts.at[fd + k, x] / alts.at[fd + 1, x] - 1 for x in pick]))
        r["first_hour"] = np.nan
        rows.append(r)
    R = pd.DataFrame(rows)
    R.to_csv("/home/claude/work/newlist_res.csv", index=False)
    for k in (7, 14, 30, 60, 90):
        if f"r1_{k}" not in R: continue
        net = R[f"r1_{k}"] - 0.004
        print(f"  k=1 收盘买入持有到 k={k}: 净", f(boot(net)), "中位", round(net.median() * 100, 1), "% 胜率", round((net > 0).mean() * 100),
              "% | 同期BTC", f(boot(R.get(f'btc1_{k}'))), "| 同期随机老山寨", f(boot(R.get(f'rnd1_{k}'))))
        print("     对BTC超额", f(diffci(net + 0.004 - 0.004, R.get(f'btc1_{k}'))), " 对随机老山寨", f(diffci(net, R.get(f'rnd1_{k}') - 0.004)))
    for k in (1, 7, 30, 90):
        if f"r0_{k}" in R:
            print(f"  首日收盘买入 → k={k}:", f(boot(R[f'r0_{k}'] - 0.004)), "中位", round(R[f'r0_{k}'].median() * 100, 1), "%")
    R["y"] = pd.to_datetime(R.fd, unit="D").dt.year
    print(R.groupby("y")[["r1_30", "btc1_30", "rnd1_30"]].agg(["count", "mean"]).round(3).to_string())
    d0 = d[d.k == 0].copy()
    d0["first_hour_ret"] = [float(e.split("|")[1]) / o - 1 if isinstance(e, str) and "|" in e else np.nan for e, o in zip(d0.extra, d0.o)]
    print("  首日：第一笔价格 → 1 小时后", f(boot(d0.first_hour_ret)), " 首日开盘→收盘", f(boot(d0.c / d0.o - 1)))


def spread():
    s = pd.read_csv(os.path.join(OUT, "spread_1m.csv.gz"))
    s = s[s.by_c.notna() & (s.by_c > 0)]
    s["sp"] = s.by_c / s.bn_c - 1
    print("价差样本分钟数", len(s), "币数", s.sym.nunique())
    TH = 0.003
    out = []
    for sym, g in s.groupby("sym"):
        g = g.sort_values("min")
        hit = (g.sp.abs() > TH)
        # runs of consecutive minutes
        runs = (hit != hit.shift()).cumsum()[hit]
        lens = runs.value_counts()
        out.append((sym, len(g), hit.mean() * 100, (lens >= 5).sum(), g.sp.abs().median() * 100, g.sp.abs().quantile(.99) * 100, g.by_qv.median()))
    O = pd.DataFrame(out, columns=["sym", "分钟", "超0.3%占比%", "持续>=5分钟次数", "|价差|中位%", "|价差|99分位%", "Bybit每分钟成交额中位"])
    print(O.round(4).to_string(index=False))
    # convergence trade (inventory on both): enter when |sp|>0.3% using next minute prices, exit when |sp|<0.05% or 60 min
    pnl = []
    for sym, g in s.groupby("sym"):
        g = g.sort_values("min").reset_index(drop=True)
        i = 0
        while i < len(g) - 2:
            if abs(g.sp[i]) > TH:
                e = g.sp[i + 1]  # 1-minute latency
                j = i + 1
                while j < len(g) - 1 and j < i + 61 and abs(g.sp[j]) > 0.0005:
                    j += 1
                pnl.append(abs(e) - abs(g.sp[j]) * np.sign(e * g.sp[j]) - 4 * 0.0015)
                i = j + 1
            else:
                i += 1
    print("  收敛交易（两边都有库存，1 分钟延迟，4 笔 taker+滑点 0.6%）", f(boot(pnl)))


def options():
    t = pd.read_csv(os.path.join(OUT, "deribit_fri_BTC.csv.gz"))
    t["dt"] = pd.to_datetime(t.ts, unit="ms")
    m = t.inst.str.extract(r"BTC-(\d+[A-Z]{3}\d{2})-(\d+)-([CP])")
    t["exp"] = pd.to_datetime(m[0], format="%d%b%y") + pd.Timedelta(hours=8)
    t["K"] = m[1].astype(float); t["cp"] = m[2]
    t["fri"] = t.dt.dt.floor("D")
    t["dte"] = (t.exp - t.fri).dt.days
    wk = t[t.dte.between(7, 7)]
    # settlement price: index at first trade of the expiry Friday window
    settle = t.groupby("fri")["index"].first()
    res = {"C": [], "P": []}
    for fri, g in wk.groupby("fri"):
        S = g["index"].median()
        exp = fri + pd.Timedelta(days=7)
        if exp not in settle.index:
            continue
        ST = settle[exp]
        for cp, mult in (("C", 1.10), ("P", 0.90)):
            h = g[g.cp == cp]
            if h.empty: continue
            ks = h.K.unique(); K = ks[np.argmin(abs(ks - mult * S))]
            if abs(K / S - mult) > 0.04: continue
            prem_btc = h[h.K == K].price.median() * 0.9 - 0.0003  # in BTC per 1 BTC notional, haircut + fee
            if cp == "C":
                # covered call, BTC terms: +premium - max(ST-K,0)/ST
                r = prem_btc - max(ST - K, 0) / ST
            else:
                # cash-secured put, USDT terms on K collateral
                r = (prem_btc * S - max(K - ST, 0)) / K
            res[cp].append((fri, S, ST, K, prem_btc, r))
    for cp, name in (("C", "O1 备兑看涨（以 BTC 计，对照=持有 BTC 收益 0）"), ("P", "O2 现金担保看跌（以 USDT 计）")):
        R = pd.DataFrame(res[cp], columns=["fri", "S", "ST", "K", "prem", "r"]).sort_values("fri")
        R.to_csv(f"/home/claude/work/opt_{cp}.csv", index=False)
        eq = (1 + R.r).cumprod(); dd = (eq / eq.cummax() - 1).min()
        yrs = (R.fri.iloc[-1] - R.fri.iloc[0]).days / 365
        print(name, f(boot(R.r)), "周数", len(R), "期末倍数", round(eq.iloc[-1], 3), "年化", round((eq.iloc[-1] ** (1 / yrs) - 1) * 100, 1), "% 最大回撤", round(dd * 100, 1),
              "% 最差一周", round(R.r.min() * 100, 1), "% 被行权周占比", round(((R.ST > R.K) if cp == 'C' else (R.ST < R.K)).mean() * 100), "% 期权费均值", round(R.prem.mean() * 100, 3), "%")
        R["y"] = R.fri.dt.year
        print(R.groupby("y").r.agg(["count", "sum"]).round(3).T.to_string())
        if cp == "P":
            hold = R.ST.iloc[-1] / R.S.iloc[0] - 1
            print("   同期持有 BTC（USDT 计）", round(hold * 100, 1), "%；同期持 USDT 0%")


for s in SECS:
    print("\n########", s)
    try:
        globals()[s]()
    except Exception as e:  # noqa
        import traceback; traceback.print_exc()
