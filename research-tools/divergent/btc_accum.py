"""B1 vs B0: BTC accumulation rules, rolling 24-month windows, BTC count at window end.
Usage: btc_accum.py b1d.csv.gz"""
import sys, numpy as np, pandas as pd
d = pd.read_csv(sys.argv[1]); d = d[d.sym == "BTCUSDT"].copy()
d["date"] = pd.to_datetime(d.day, unit="D"); d = d.set_index("date")["c"]
FEE = 0.001 + 0.0005  # taker + slippage per buy
hi30 = d.rolling(30).max()
def run(idx, mode, rng=None, buy_days=None):
    cash = 0.0; btc = 0.0; last = None; buys = []
    for t in idx:
        if t.day == 1 or t == idx[0]:
            cash += 1000
        p = d[t]
        if mode == "B0":
            if t.weekday() == 0 and cash > 0:
                btc += cash * (1 - FEE) / p; cash = 0
        elif mode == "B1":
            if p <= 0.85 * hi30[t] and (last is None or (t - last).days >= 7) and cash > 0:
                amt = cash * 0.5; btc += amt * (1 - FEE) / p; cash -= amt; last = t; buys.append((t, 0.5))
        elif mode == "RND":
            if t in buy_days and cash > 0:
                amt = cash * 0.5; btc += amt * (1 - FEE) / p; cash -= amt
    btc += cash * (1 - FEE) / d[idx[-1]]
    return btc, buys
starts = pd.date_range("2019-02-01", "2024-11-01", freq="MS")
rows = []
rng = np.random.default_rng(11)
for s in starts:
    e = s + pd.DateOffset(months=24) - pd.Timedelta(days=1)
    idx = d.loc[s:e].index
    if len(idx) < 700: continue
    b0, _ = run(idx, "B0"); b1, buys = run(idx, "B1")
    rnd = []
    for _ in range(50):
        k = len(buys)
        bd = set(rng.choice(idx, k, replace=False)) if k else set()
        rnd.append(run(idx, "RND", buy_days=bd)[0])
    rows.append((s.date(), b0, b1, np.mean(rnd), len(buys)))
R = pd.DataFrame(rows, columns=["start", "B0", "B1", "RND", "nbuys"])
R["B1_vs_B0"] = R.B1 / R.B0 - 1; R["B1_vs_RND"] = R.B1 / R.RND - 1
print(R.to_string(index=False, float_format=lambda v: f"{v:.4f}"))
for c in ("B1_vs_B0", "B1_vs_RND"):
    x = R[c].values
    # non-overlapping windows (every 24 months) for honest n
    no = R[c].iloc[::24].values
    print(c, "全部窗口均值", round(x.mean()*100, 2), "% 中位", round(np.median(x)*100, 2), "% 胜率", round((x > 0).mean()*100), "% 最差", round(x.min()*100, 1), "% 最好", round(x.max()*100,1), "% | 不重叠窗口", np.round(no*100, 1))
