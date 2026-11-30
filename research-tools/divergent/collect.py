#!/usr/bin/env python3
"""Divergent-ideas study (2026-12-01): public data collector, run on GitHub Actions.

Research only. Downloads public data, writes compact CSV.gz files to OUT. Steps:
  probe     - reachability of each public source (log only)
  announce  - Binance new-listing + Upbit trade announcements (raw JSON + parsed events)
  events    - Bybit 1m bars (from public trade archives) around each announcement, plus
              two control windows at the same clock time 7 and 14 days earlier
  newlist   - Bybit spot listing dates and daily bars for days 0..90 after listing
  spread    - Binance 1m klines vs Bybit 1m (trades) for a fixed symbol list, fixed dates
  deribit   - DVOL daily + Friday 08:00-10:00 UTC option trades (history.deribit.com)
Usage: collect.py OUT step [step...]
"""
import csv, gzip, io, json, os, re, sys, time, zipfile, datetime as dt
import urllib.request, urllib.error
from concurrent.futures import ThreadPoolExecutor

OUT = sys.argv[1]
STEPS = sys.argv[2:]
UA = {"User-Agent": "research-script/1.0"}
CACHE = "/tmp/dlcache"
os.makedirs(CACHE, exist_ok=True)
os.makedirs(OUT, exist_ok=True)
LOG = open(os.path.join(OUT, "collect-log.txt"), "a")


def log(*a):
    s = " ".join(str(x) for x in a)
    print(s, flush=True)
    LOG.write(s + "\n"); LOG.flush()


def get(url, tries=4, timeout=60, binary=True):
    if "upbit.com" in url:
        tries = 10
    last = None
    for i in range(tries):
        try:
            req = urllib.request.Request(url, headers=UA)
            with urllib.request.urlopen(req, timeout=timeout) as r:
                b = r.read()
                return b if binary else b.decode("utf-8", "replace")
        except urllib.error.HTTPError as e:
            if e.code in (404, 451, 400, 401) or (e.code == 403 and "bybit.com/v5" in url):
                return None
            if e.code == 403 and i >= 2 and "upbit" in url:
                log("403", url); return None
            last = e
            time.sleep(2 * (i + 1) + (45 if e.code == 429 else 0))
        except Exception as e:  # noqa
            last = e
            time.sleep(2 * (i + 1))
    log("GETFAIL", url, last)
    return None


def getjson(url):
    b = get(url)
    if b is None:
        return None
    try:
        return json.loads(b)
    except Exception:
        return None


def day_str(ms):
    return dt.datetime.utcfromtimestamp(ms / 1000).strftime("%Y-%m-%d")


def add_days(d, n):
    return (dt.date.fromisoformat(d) + dt.timedelta(days=n)).isoformat()


def wcsv(name, header, rows):
    with gzip.open(os.path.join(OUT, name), "wt", newline="") as f:
        w = csv.writer(f)
        w.writerow(header)
        for r in rows:
            w.writerow(r)


# ---------------------------------------------------------------- probe
def probe():
    for u in ["https://public.bybit.com/spot/", "https://public.bybit.com/trading/",
              "https://api.bybit.com/v5/market/time",
              "https://www.binance.com/bapi/composite/v1/public/cms/article/list/query?type=1&catalogId=48&pageNo=1&pageSize=5",
              "https://api-manager.upbit.com/api/v1/announcements?os=web&page=1&per_page=5&category=trade",
              "https://data.binance.vision/?prefix=data/spot/daily/klines/",
              "https://www.deribit.com/api/v2/public/get_index_price?index_name=btc_usd",
              "https://history.deribit.com/api/v2/public/get_last_trades_by_currency_and_time?currency=BTC&kind=option&start_timestamp=1700208000000&end_timestamp=1700211600000&count=5"]:
        try:
            req = urllib.request.Request(u, headers=UA)
            with urllib.request.urlopen(req, timeout=30) as r:
                log("PROBE", r.status, u, r.read(300)[:300])
        except urllib.error.HTTPError as e:
            log("PROBE", e.code, u)
        except Exception as e:  # noqa
            log("PROBE ERR", u, e)


# ---------------------------------------------------------------- bybit archive
_dir_cache = {}


def bybit_dir(kind, sym=None):
    """kind: spot|trading. Returns list of href names in the directory listing."""
    key = (kind, sym)
    if key in _dir_cache:
        return _dir_cache[key]
    u = f"https://public.bybit.com/{kind}/" + (f"{sym}/" if sym else "")
    t = None
    for k in range(6):
        t = get(u, binary=False)
        if t and "Directory listing" in t:
            break
        time.sleep(5 * (k + 1))
    if not t:
        log("DIRFAIL", u)
        return []
    names = re.findall(r'href="([^"?/][^"]*)"', t or "")
    names = [n.rstrip("/") for n in names if not n.startswith("http")]
    _dir_cache[key] = names
    return names


def bybit_files(kind, sym):
    """date -> filename"""
    out = {}
    for n in bybit_dir(kind, sym):
        m = re.search(r"(\d{4}-\d{2}-\d{2})\.csv\.gz$", n)
        if m:
            out[m.group(1)] = n
    return out


def bybit_minutes(kind, sym, date, fname=None):
    """Minute bars dict: minute_ms -> [open, high, low, close, qvol, base_vol] from the trade archive."""
    cp = os.path.join(CACHE, f"by_{kind}_{sym}_{date}.json.gz")
    if os.path.exists(cp):
        with gzip.open(cp, "rt") as f:
            return {int(k): v for k, v in json.load(f).items()}
    if fname is None:
        fname = bybit_files(kind, sym).get(date)
    if not fname:
        return None
    b = get(f"https://public.bybit.com/{kind}/{sym}/{fname}", timeout=300)
    if b is None:
        return None
    bars = {}
    try:
        txt = gzip.decompress(b).decode("utf-8", "replace")
    except Exception:
        return None
    rd = csv.reader(io.StringIO(txt))
    hdr = [h.strip().lower() for h in next(rd)]
    it = hdr.index("timestamp")
    ip = hdr.index("price")
    iv = hdr.index("volume") if "volume" in hdr else hdr.index("size")
    rows = []
    for r in rd:
        try:
            ts = float(r[it]); p = float(r[ip]); v = float(r[iv])
        except Exception:
            continue
        if ts < 1e11:
            ts *= 1000.0
        rows.append((ts, p, v))
    rows.sort()
    for ts, p, v in rows:
        m = int(ts // 60000) * 60000
        x = bars.get(m)
        if x is None:
            bars[m] = [p, p, p, p, p * v, v]
        else:
            if p > x[1]: x[1] = p
            if p < x[2]: x[2] = p
            x[3] = p; x[4] += p * v; x[5] += v
    with gzip.open(cp, "wt") as f:
        json.dump(bars, f)
    return bars


# ---------------------------------------------------------------- announcements
def fetch_binance_ann():
    arts = []
    for page in range(1, 60):
        j = getjson("https://www.binance.com/bapi/composite/v1/public/cms/article/list/query"
                    f"?type=1&catalogId=48&pageNo={page}&pageSize=50")
        if not j or not j.get("data"):
            log("binance ann stop page", page, str(j)[:200]); break
        cats = j["data"].get("catalogs") or []
        got = []
        for c in cats:
            got += c.get("articles") or []
        if not got:
            break
        arts += got
        time.sleep(0.5)
    log("binance articles", len(arts))
    return arts


def fetch_upbit_ann():
    notes = []
    for page in range(1, 200):
        j = getjson(f"https://api-manager.upbit.com/api/v1/announcements?os=web&page={page}&per_page=20&category=trade")
        if not j or not j.get("data"):
            j = getjson(f"https://api-manager.upbit.com/api/v1/notices?page={page}&per_page=20&thread_name=general")
            if j and j.get("data") and j["data"].get("list"):
                j["data"]["notices"] = [{"title": x.get("title"), "listed_at": x.get("created_at"), "id": x.get("id")} for x in j["data"]["list"]]
        if not j or not j.get("data"):
            log("upbit stop page", page, str(j)[:200]); break
        n = j["data"].get("notices") or []
        if not n:
            break
        notes += n
        time.sleep(3)
    log("upbit notices", len(notes))
    return notes


def parse_events(bin_arts, upbit_notes):
    ev = []
    for a in bin_arts:
        t = a.get("title", "")
        ts = a.get("releaseDate")
        if not ts or not re.search(r"\bWill (List|Add)\b", t, re.I):
            continue
        if re.search(r"Futures|Perpetual|Margin|Options|Earn|Convert|Alpha|Pre-Market|Monitoring|Delist|Collateral|bStocks|Tokenized", t, re.I):
            continue
        for tk in re.findall(r"\(([A-Z0-9]{2,12})\)", t):
            ev.append(("binance", tk, int(ts), t))
    for n in upbit_notes:
        t = n.get("title", "")
        ts = n.get("first_listed_at") or n.get("listed_at")
        if not ts or "KRW" not in t or not ("추가" in t or "신규 거래지원" in t):
            continue
        if re.search(r"유의|종료|폐지|입출금", t):
            continue
        try:
            ms = int(dt.datetime.fromisoformat(ts).timestamp() * 1000)
        except Exception:
            continue
        for tk in re.findall(r"\(([A-Z0-9]{2,12})\)", t):
            ev.append(("upbit", tk, ms, t))
    ev.sort(key=lambda x: x[2])
    return ev


def announce():
    b = fetch_binance_ann()
    u = fetch_upbit_ann()
    with gzip.open(os.path.join(OUT, "ann_binance_raw.json.gz"), "wt") as f:
        json.dump(b, f)
    with gzip.open(os.path.join(OUT, "ann_upbit_raw.json.gz"), "wt") as f:
        json.dump(u, f)
    ev = parse_events(b, u)
    wcsv("ann_events.csv.gz", ["src", "ticker", "ts_ms", "title"], ev)
    log("events parsed", len(ev))
    return ev


# ---------------------------------------------------------------- events
SPOT_SYMS = None
PERP_SYMS = None


def venue_for(tk, d):
    global SPOT_SYMS, PERP_SYMS
    if SPOT_SYMS is None:
        SPOT_SYMS = set(bybit_dir("spot")); PERP_SYMS = set(bybit_dir("trading"))
        log("bybit spot dirs", len(SPOT_SYMS), "perp dirs", len(PERP_SYMS))
    prev = add_days(d, -1)
    for kind, cands in (("spot", [tk + "USDT"]), ("trading", [tk + "USDT", "1000" + tk + "USDT", "10000" + tk + "USDT"])):
        pool = SPOT_SYMS if kind == "spot" else PERP_SYMS
        for s in cands:
            if s in pool:
                fs = bybit_files(kind, s)
                if prev in fs and d in fs:
                    return kind, s
    return None, None


def event_rows(i, e):
    src, tk, ts, _ = e
    d = day_str(ts)
    kind, sym = venue_for(tk, d)
    if not kind:
        return i, None, []
    t0 = ts // 60000 * 60000
    rows = []
    for shift in (0, -7, -14):
        tt = t0 + shift * 86400000
        days = sorted({day_str(tt - 3600000), day_str(tt), day_str(tt + 1440 * 60000)})
        bars = {}
        for dd in days:
            b = bybit_minutes(kind, sym, dd)
            if b:
                bars.update(b)
        for m in range(-60, 1441):
            x = bars.get(tt + m * 60000)
            if x:
                rows.append((i, shift, m, x[0], x[1], x[2], x[3], round(x[4], 2)))
    return i, (i, src, tk, ts, kind, sym), rows


def events_step():
    p = os.path.join(OUT, "ann_events.csv.gz")
    if not os.path.exists(p):
        announce()
    with gzip.open(p, "rt") as f:
        rd = csv.reader(f); next(rd)
        ev = [(r[0], r[1], int(r[2]), r[3]) for r in rd]
    ev = [e for e in ev if e[2] >= int(dt.datetime(2020, 1, 1).timestamp() * 1000)]
    # one event per (src, ticker): first announcement only
    seen = set(); ev2 = []
    for e in ev:
        if (e[0], e[1]) not in seen:
            seen.add((e[0], e[1])); ev2.append(e)
    log("events to process", len(ev2))
    meta, rows = [], []
    with ThreadPoolExecutor(6) as ex:
        for i, m, r in ex.map(lambda a: event_rows(*a), list(enumerate(ev2))):
            if m:
                meta.append(m); rows += r
    wcsv("ev_meta.csv.gz", ["eid", "src", "ticker", "ts_ms", "venue", "sym"], meta)
    wcsv("ev_bars.csv.gz", ["eid", "shift", "min", "o", "h", "l", "c", "qv"], rows)
    log("events with bybit data", len(meta))


# ---------------------------------------------------------------- new listings
NL_DAYS = list(range(0, 8)) + [10, 14, 21, 30, 45, 60, 90]


def newlist_one(sym):
    fs = bybit_files("spot", sym)
    if not fs:
        return sym, None, []
    first = min(fs)
    if first < "2022-06-01" or first > "2026-09-30":
        return sym, first, []
    rows = []
    for k in NL_DAYS:
        d = add_days(first, k)
        if d not in fs:
            continue
        b = bybit_minutes("spot", sym, d, fs[d])
        if not b:
            continue
        ks = sorted(b)
        o = b[ks[0]][0]; c = b[ks[-1]][3]
        h = max(b[x][1] for x in ks); l = min(b[x][2] for x in ks)
        qv = sum(b[x][4] for x in ks)
        extra = ""
        if k == 0:
            t1 = ks[0]
            c60 = [b[x][3] for x in ks if x < t1 + 3600000][-1]
            extra = f"{t1}|{c60}"
        rows.append((sym, first, k, o, h, l, c, round(qv, 2), extra))
    return sym, first, rows


def newlist():
    syms = [s for s in bybit_dir("spot") if s.endswith("USDT")]
    log("spot usdt syms", len(syms))
    firsts, rows = [], []
    with ThreadPoolExecutor(6) as ex:
        for sym, first, r in ex.map(newlist_one, syms):
            firsts.append((sym, first)); rows += r
    wcsv("nl_first.csv.gz", ["sym", "first_day"], firsts)
    wcsv("nl_daily.csv.gz", ["sym", "first_day", "k", "o", "h", "l", "c", "qv", "extra"], rows)


# ---------------------------------------------------------------- spread
SPREAD_SYMS = ["SOLUSDT", "XRPUSDT", "DOGEUSDT", "ADAUSDT", "AVAXUSDT", "LINKUSDT", "DOTUSDT", "LTCUSDT",
               "NEARUSDT", "APTUSDT", "ARBUSDT", "OPUSDT", "SUIUSDT", "INJUSDT", "TIAUSDT", "SEIUSDT",
               "WLDUSDT", "PEPEUSDT", "ORDIUSDT", "FETUSDT"]
SPREAD_DAYS = [add_days("2026-10-01", k) for k in range(14)]


def binance_1m(sym, d):
    b = get(f"https://data.binance.vision/data/spot/daily/klines/{sym}/1m/{sym}-1m-{d}.zip", timeout=120)
    if not b:
        return {}
    z = zipfile.ZipFile(io.BytesIO(b))
    out = {}
    for r in csv.reader(io.TextIOWrapper(z.open(z.namelist()[0]))):
        try:
            t = int(r[0])
        except Exception:
            continue
        if t > 1e14:
            t //= 1000
        out[t] = (float(r[4]), float(r[7]))
    return out


def spread_one(a):
    sym, d = a
    bn = binance_1m(sym, d)
    by = bybit_minutes("spot", sym, d)
    rows = []
    if bn and by:
        for m in sorted(bn):
            x = by.get(m)
            rows.append((sym, m, bn[m][0], round(bn[m][1], 2), x[3] if x else "", round(x[4], 2) if x else 0))
    return rows


def spread():
    rows = []
    with ThreadPoolExecutor(4) as ex:
        for r in ex.map(spread_one, [(s, d) for s in SPREAD_SYMS for d in SPREAD_DAYS]):
            rows += r
    wcsv("spread_1m.csv.gz", ["sym", "min", "bn_c", "bn_qv", "by_c", "by_qv"], rows)
    log("spread rows", len(rows))


# ---------------------------------------------------------------- deribit
def deribit():
    for cur in ("BTC", "ETH"):
        rows = []
        end = int(time.time() * 1000)
        start0 = int(dt.datetime(2021, 3, 1).timestamp() * 1000)
        while end > start0:
            j = getjson("https://www.deribit.com/api/v2/public/get_volatility_index_data"
                        f"?currency={cur}&start_timestamp={start0}&end_timestamp={end}&resolution=1D")
            if not j or "result" not in j or not j["result"].get("data"):
                log("dvol stop", cur, str(j)[:200]); break
            d = j["result"]["data"]
            rows += d
            cont = j["result"].get("continuation")
            if not cont or cont >= end:
                break
            end = cont
            time.sleep(0.3)
        wcsv(f"dvol_{cur}.csv.gz", ["ts", "o", "h", "l", "c"], sorted({tuple(r) for r in rows}))
        log("dvol", cur, len(rows))
    # Friday option trades
    fr = dt.datetime(2021, 4, 2, 8, 0)
    fridays = []
    while fr < dt.datetime.utcnow() - dt.timedelta(days=1):
        fridays.append(fr); fr += dt.timedelta(days=7)
    for cur in ("BTC",):
        def one(f):
            s = int(f.replace(tzinfo=dt.timezone.utc).timestamp() * 1000)
            j = getjson("https://history.deribit.com/api/v2/public/get_last_trades_by_currency_and_time"
                        f"?currency={cur}&kind=option&start_timestamp={s}&end_timestamp={s + 2 * 3600000}"
                        "&count=1000&sorting=asc")
            out = []
            for t in ((j or {}).get("result") or {}).get("trades") or []:
                out.append((t.get("timestamp"), t.get("instrument_name"), t.get("price"), t.get("iv"),
                            t.get("index_price"), t.get("mark_price"), t.get("direction"), t.get("amount")))
            return out
        rows = []
        with ThreadPoolExecutor(4) as ex:
            for r in ex.map(one, fridays):
                rows += r
        wcsv(f"deribit_fri_{cur}.csv.gz", ["ts", "inst", "price", "iv", "index", "mark", "dir", "amt"], rows)
        log("deribit option trades", cur, len(rows))


STEP_FN = {"probe": probe, "announce": announce, "events": events_step, "newlist": newlist,
           "spread": spread, "deribit": deribit}

for st in STEPS:
    t = time.time()
    log("=== step", st)
    try:
        STEP_FN[st]()
    except Exception as e:  # noqa
        import traceback
        log("STEP ERROR", st, e, traceback.format_exc())
    log("=== done", st, round(time.time() - t), "s")
