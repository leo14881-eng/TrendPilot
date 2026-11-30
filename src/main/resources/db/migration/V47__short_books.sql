-- 影子做空账本（2026-12-01，依据 docs/策略对比记录/2026-12-01-发散思路.md）：纯影子，不接真钱、不下单。
-- U1 = 代币解锁前 7 天做空；N3 = 做空 Bybit 新上线永续（事后补加的假设，只做前向验证）；
-- U1R / N3R = 同一账本里的随机基准（同样数量、同样持有期、随机挑币）。规则见 docs/规则说明.md 第 19 节。

CREATE TABLE short_book_state (
    book        TEXT PRIMARY KEY,            -- U1 / U1R / N3 / N3R
    status      TEXT NOT NULL,               -- ACTIVE 开新仓 / STOPPED 净值回撤超 25% 停开新仓
    started_at  TEXT NOT NULL,               -- 上线时间（UTC）
    nav_peak    REAL NOT NULL,               -- 净值高点（资金 20,000U + 已实现 + 未实现）
    stopped_at  TEXT,
    note        TEXT
);

CREATE TABLE short_book_position (
    id               INTEGER PRIMARY KEY AUTOINCREMENT,
    book             TEXT    NOT NULL,
    event_key        TEXT    NOT NULL,       -- U1：合约:解锁日；N3：合约:上线日；基准：R:主账本仓位 id
    symbol           TEXT    NOT NULL,       -- Bybit USDT 永续
    pair_id          INTEGER,                -- 随机基准对应的主账本仓位
    entry_day        TEXT    NOT NULL,       -- 用这一天（UTC）的日线收盘价开仓
    exit_day         TEXT    NOT NULL,       -- 计划用这一天的日线收盘价平仓
    entry_price      REAL    NOT NULL,
    notional         REAL    NOT NULL,
    qty              REAL    NOT NULL,
    opened_at        TEXT    NOT NULL,
    funding_usdt     REAL    NOT NULL DEFAULT 0,   -- 已计入的资金费（正 = 空头收到）
    funding_count    INTEGER NOT NULL DEFAULT 0,
    funding_until_ms INTEGER NOT NULL,             -- 资金费已计到这个时刻（不含）
    max_high         REAL,                         -- 持有期间日线最高价（判断爆仓线）
    mark_price       REAL,
    mark_net         REAL    NOT NULL DEFAULT 0,   -- 按最新价、含已计资金费和往返成本的净盈亏（U）
    marked_at        TEXT,
    status           TEXT    NOT NULL,             -- OPEN / CLOSED
    exit_price       REAL,
    exit_reason      TEXT,                         -- PLANNED 按计划平仓 / LIQUIDATED 触及爆仓线
    pnl_usdt         REAL,
    closed_at        TEXT,
    detail           TEXT,
    UNIQUE (book, event_key)
);
CREATE INDEX idx_short_book_position_open ON short_book_position (book, status);

CREATE TABLE short_book_event (
    id      INTEGER PRIMARY KEY AUTOINCREMENT,
    book    TEXT NOT NULL,
    at      TEXT NOT NULL,
    type    TEXT NOT NULL,                    -- OPEN / FUNDING / CLOSE / LIQUIDATION / DD_STOP / NO_DATA / SKIP
    symbol  TEXT,
    amount  REAL,
    detail  TEXT
);
CREATE INDEX idx_short_book_event_at ON short_book_event (at);

CREATE TABLE short_book_equity (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    book        TEXT NOT NULL,
    at          TEXT NOT NULL,
    realized    REAL NOT NULL,
    unrealized  REAL NOT NULL
);
CREATE INDEX idx_short_book_equity ON short_book_equity (book, at);

-- 解锁事件（DefiLlama emissions/<协议> 按登记规则算出的占比），每天刷新一次
CREATE TABLE unlock_event (
    slug          TEXT NOT NULL,
    unlock_day    TEXT NOT NULL,
    symbol        TEXT NOT NULL,             -- 代币符号
    perp          TEXT,                      -- 对应的 Bybit USDT 永续（没有则 NULL）
    tokens        REAL NOT NULL,
    circ_before   REAL NOT NULL,
    frac          REAL NOT NULL,
    fetched_day   TEXT NOT NULL,
    fetched_at    TEXT NOT NULL,
    PRIMARY KEY (slug, unlock_day)
);

-- 解锁总索引里每个币的大额 cliff（占当前流通 ≥ 1%），只给 U1 随机基准排除"附近有解锁"的币用
CREATE TABLE unlock_index_cliff (
    symbol  TEXT NOT NULL,
    day     TEXT NOT NULL,
    frac    REAL NOT NULL,
    PRIMARY KEY (symbol, day)
);

-- Bybit USDT 永续合约列表（每天刷新一次）
CREATE TABLE perp_instrument (
    symbol      TEXT PRIMARY KEY,
    base        TEXT NOT NULL,
    launch_ms   INTEGER NOT NULL,
    status      TEXT NOT NULL,
    fetched_at  TEXT NOT NULL
);

-- 外部数据源每天的抓取状态（成功日、最近尝试、最近错误）
CREATE TABLE short_book_source (
    source        TEXT PRIMARY KEY,          -- EMISSIONS / INSTRUMENTS
    ok_day        TEXT,
    ok_at         TEXT,
    tries_day     TEXT,
    tries         INTEGER NOT NULL DEFAULT 0,
    last_error    TEXT
);
