"""U1/U2: cliff unlocks (DefiLlama emissions datasets) vs Binance USDT-M perp daily closes.
Usage: unlocks.py EMIS_DIR um1d.csv.gz funding.csv.gz b1d.csv.gz"""
import json, sys, os, glob, gzip, random, math
import numpy as np, pandas as pd
emis, um, fund, b1d = sys.argv[1:5]
prot = {str(p.get("id")): p.get("symbol") for p in json.load(open(os.path.join(emis, "protocols.json")))}
px = pd.read_csv(um)
px = px.pivot_table(index="day", columns="sym", values="c")
fr = pd.read_csv(fund).pivot_table(index="day", columns="sym", values="rate", aggfunc="sum")  # daily summed funding
btc = pd.read_csv(b1d); btc = btc[btc.sym == "BTCUSDT"].set_index("day")["c"]
events = []
for f in glob.glob(os.path.join(emis, "p_*.json")):
    try:
        d = json.load(open(f))
    except Exception:
        continue
    md = d.get("metadata") or {}
    sym = None
    for i in (d.get("defillamaIds") or []) + [str(d.get("pId"))]:
        if prot.get(str(i)) and prot.get(str(i)) != "-":
            sym = prot[str(i)].upper(); break
    if not sym:
        continue
    # circulating (unlocked) series: sum across categories
    series = {}
    for cat in (d.get("documentedData") or {}).get("data") or []:
        for pt in cat.get("data") or []:
            day = int(float(pt["timestamp"]) // 86400)
            series.setdefault(day, 0.0)
            series[day] += pt.get("unlocked") or 0
    if not series:
        continue
    sdays = np.array(sorted(series)); svals = np.array([series[x] for x in sdays])
    cl = {}
    for ev in md.get("events") or []:
        if ev.get("unlockType") != "cliff":
            continue
        day = int(float(ev["timestamp"]) // 86400)
        cl[day] = cl.get(day, 0) + sum(float(x) for x in ev.get("noOfTokens") or [] if x)
    for day, amt in cl.items():
        j = np.searchsorted(sdays, day - 1, side="right") - 1
        if j < 0 or svals[j] <= 0:
            continue
        frac = amt / svals[j]
        events.append((sym, day, frac, d.get("name")))
ev = pd.DataFrame(events, columns=["sym", "day", "frac", "name"]).drop_duplicates(["sym", "day"])
ev["psym"] = ev.sym + "USDT"
big = ev[(ev.frac >= 0.01) & ev.psym.isin(px.columns)].copy()
print("cliff events total", len(ev), "with >=1% and perp data:", len(big))

def ret(s, a, b):
    if a not in px.index or b not in px.index: return None
    p0, p1 = px.at[a, s], px.at[b, s]
    if not (p0 > 0 and p1 > 0): return None
    return p1 / p0 - 1

def fsum(s, a, b):
    if s not in fr.columns: return 0.0
    return float(fr.loc[(fr.index > a) & (fr.index <= b), s].fillna(0).sum())

COST = 2 * (0.00055 + 0.001)
def btcr(a, b):
    try: return btc[b] / btc[a] - 1
    except KeyError: return None
rows = []
for _, e in big.iterrows():
    T = e.day
    for name, a, b in (("U1", T - 7, T), ("U2", T, T + 7)):
        r = ret(e.psym, a, b)
        if r is None: continue
        # short 1x: pnl = -r, funding received by shorts = +sum(rate)
        net = max(-r + fsum(e.psym, a, b) - COST, -1.0)
        rb = btcr(a, b)
        rows.append((name, e.sym, T, e.frac, r, net, (r - rb) if rb is not None else np.nan))
R = pd.DataFrame(rows, columns=["rule", "sym", "day", "frac", "ret", "short_net", "ret_vs_btc"])
# baseline: random 7-day windows, same tokens, away from any >=1% unlock by 14 days
rng = random.Random(7)
excl = {}
for _, e in ev[ev.frac >= 0.01].iterrows():
    excl.setdefault(e.psym, set()).update(range(e.day - 14, e.day + 15))
base = []
for s in big.psym.unique():
    days = [d for d in px.index[px[s].notna()] if d not in excl.get(s, ())]
    days = [d for d in days if d + 7 in px.index and px.at[d + 7, s] > 0 and d - 7 in px.index]
    for d in rng.sample(days, min(40, len(days))):
        r = ret(s, d - 7, d)
        if r is None: continue
        base.append((s, max(-r + fsum(s, d - 7, d) - COST, -1.0), r))
B = pd.DataFrame(base, columns=["sym", "short_net", "ret"])

def boot(x, n=5000, seed=1):
    x = np.asarray(x); x = x[~np.isnan(x)]
    r = np.random.default_rng(seed)
    m = [r.choice(x, len(x)).mean() for _ in range(n)]
    return x.mean(), np.percentile(m, 2.5), np.percentile(m, 97.5), len(x)

def fmt(t): return f"n={t[3]} 均值 {t[0]*100:+.2f}% 95%CI [{t[1]*100:+.2f}%, {t[2]*100:+.2f}%]"
for rule in ("U1", "U2"):
    x = R[R.rule == rule]
    print(rule, "币价收益", fmt(boot(x.ret)), "| 对BTC", fmt(boot(x.ret_vs_btc)), "| 做空净", fmt(boot(x.short_net)))
    print("   胜率(做空净>0)", round((x.short_net > 0).mean() * 100, 1), "% 最差", round(x.short_net.min() * 100, 1), "%  中位", round(x.short_net.median()*100,2))
print("基准(随机7天做空)", fmt(boot(B.short_net)), " 币价", fmt(boot(B.ret)))
# difference CI (bootstrap of means independently)
x = R[R.rule == "U1"].short_net.values; y = B.short_net.values
r = np.random.default_rng(3)
d = [r.choice(x, len(x)).mean() - r.choice(y, len(y)).mean() for _ in range(5000)]
print("U1 - 基准", f"{(x.mean()-y.mean())*100:+.2f}% CI [{np.percentile(d,2.5)*100:+.2f}%, {np.percentile(d,97.5)*100:+.2f}%]")
# large unlocks >=5%
for rule in ("U1",):
    x = R[(R.rule == rule) & (R.frac >= 0.05)]
    print("U1 子集 解锁>=5%(描述，不算新试验)", fmt(boot(x.short_net)))
# equity: sequential, equal weight per event chronologically, overlapping ignored -> per-month aggregation
x = R[R.rule == "U1"].sort_values("day")
x["m"] = pd.to_datetime(x.day, unit="D").dt.to_period("M")
mon = x.groupby("m").short_net.mean()
eq = (1 + mon * 0.2).cumprod()  # 20% of capital per month spread over that month's events
dd = (eq / eq.cummax() - 1).min()
print("按月均摊(每月20%资金)的累计", round((eq.iloc[-1]-1)*100,1), "% 最大回撤", round(dd*100,1), "% 月数", len(mon), "期间", x.day.min(), x.day.max())
print(pd.to_datetime(x.day.min(),unit='D').date(), pd.to_datetime(x.day.max(),unit='D').date())
print(x.groupby(x.m.dt.year).short_net.agg(['count','mean']))
R.to_csv("/home/claude/work/unlocks_events.csv", index=False)
