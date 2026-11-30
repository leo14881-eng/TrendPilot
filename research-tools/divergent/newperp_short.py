"""N3 (added after seeing N1, flagged post-hoc): short new Binance USDT-M perps 1x from day-1 close to day-30 close,
with funding, BTC-hedged variant. Usage: newperp_short.py um1d.csv.gz funding.csv.gz b1d.csv.gz"""
import sys, numpy as np, pandas as pd
um = pd.read_csv(sys.argv[1]); fr = pd.read_csv(sys.argv[2]); b = pd.read_csv(sys.argv[3])
btc = b[b.sym == "BTCUSDT"].set_index("day").c
first = um.groupby("sym").day.min()
start = um.day.min()
px = um.pivot_table(index="day", columns="sym", values="c")
fp = fr.pivot_table(index="day", columns="sym", values="rate", aggfunc="sum")
COST = 2 * (0.00055 + 0.001)
rows = []
for s, fd in first.items():
    if fd <= start + 30 or s.startswith("BTC") or s.startswith("ETH"):
        continue  # listed before the data start
    a, e = fd + 1, fd + 30
    if a not in px.index or e not in px.index or pd.isna(px.at[a, s]) or pd.isna(px.at[e, s]):
        continue
    r = px.at[e, s] / px.at[a, s] - 1
    fund = float(fp.loc[(fp.index > a) & (fp.index <= e), s].fillna(0).sum()) if s in fp.columns else 0.0
    net = max(-r + fund - COST, -1.0)  # 1x isolated short: loss capped at margin
    rb = btc[e] / btc[a] - 1 if a in btc.index and e in btc.index else np.nan
    rows.append((s, fd, r, fund, net, net + rb))
R = pd.DataFrame(rows, columns=["sym", "fd", "ret", "fund", "short_net", "short_plus_btc_long"])
rng = np.random.default_rng(2)
def boot(x):
    x = np.asarray(x, float); x = x[~np.isnan(x)]; m = rng.choice(x, (5000, len(x))).mean(1)
    return f"n={len(x)} 均值 {x.mean()*100:+.2f}% CI[{np.percentile(m,2.5)*100:+.2f}%,{np.percentile(m,97.5)*100:+.2f}%] 中位 {np.median(x)*100:+.2f}% 胜率 {(x>0).mean()*100:.0f}% 最差 {x.min()*100:.1f}%"
print("期间", pd.to_datetime(R.fd.min(), unit="D").date(), pd.to_datetime(R.fd.max(), unit="D").date())
print("N3 做空新永续 k1→k30 净", boot(R.short_net))
print("   资金费合计均值(空头收到为正)", round(R.fund.mean() * 100, 2), "%")
R["m"] = pd.to_datetime(R.fd, unit="D").dt.to_period("M")
mm = R.groupby("m").short_net.mean().values
m = rng.choice(mm, (5000, len(mm))).mean(1)
print("   按月聚类 月均", round(mm.mean() * 100, 2), "% CI", np.round(np.percentile(m, [2.5, 97.5]) * 100, 2))
print(R.groupby(pd.to_datetime(R.fd, unit="D").dt.year).short_net.agg(["count", "mean", "median"]).round(3).to_string())
# portfolio: 3% notional per new listing, non-compounding monthly
mon = R.groupby("m").short_net.sum() * 0.03
mon = mon.reindex(pd.period_range(mon.index.min(), mon.index.max(), freq="M"), fill_value=0)
eq = 1 + mon.cumsum()
print("   组合(每个新币 3% 名义，不复利) 累计", round(mon.sum() * 100, 1), "% 最大回撤", round((eq - eq.cummax()).min() * 100, 1), "% 年化夏普", round(mon.mean() / mon.std() * 12 ** .5, 2))
