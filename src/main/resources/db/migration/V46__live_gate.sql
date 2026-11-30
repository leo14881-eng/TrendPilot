-- 真钱安全门槛（2026-12-01，未启用：不接 Key、不下单）。和影子盘的表完全分开。

-- 演练日志：每一笔"本来要下的单"和下单前检查的结果，以后和影子盘对账用
CREATE TABLE live_dry_run_order (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    signal_id      TEXT NOT NULL,           -- 信号 ID（幂等键：同一信号只接受一次）
    strategy       TEXT NOT NULL,
    venue          TEXT NOT NULL,
    symbol         TEXT NOT NULL,
    side           TEXT NOT NULL,           -- BUY / SELL
    qty            REAL,                    -- 基础币数量
    price          REAL,                    -- 计划限价
    notional_usdt  REAL,                    -- qty × price
    market_last    REAL,                    -- 下单时的最新成交价
    market_at      TEXT,                    -- 最新成交价的时间
    mode           TEXT NOT NULL,           -- DRY_RUN（只记录）/ LIVE（以后真下单时）
    decision       TEXT NOT NULL,           -- ACCEPTED / REJECTED
    reasons        TEXT,                    -- 拒绝原因（多条用"；"分隔）
    created_at     TEXT NOT NULL
);
CREATE UNIQUE INDEX ux_live_dry_run_accepted_signal ON live_dry_run_order(signal_id) WHERE decision = 'ACCEPTED';
CREATE INDEX ix_live_dry_run_created ON live_dry_run_order(created_at);

-- 门槛状态：kill switch、恢复请求、净值高点、余额核对结果、记账基准
CREATE TABLE live_state (
    key         TEXT PRIMARY KEY,
    value       TEXT NOT NULL,
    updated_at  TEXT NOT NULL
);

-- 门槛事件记录（打开 / 恢复 kill switch、回撤刹车、余额核对、API Key 自检）
CREATE TABLE live_event (
    id      INTEGER PRIMARY KEY AUTOINCREMENT,
    at      TEXT NOT NULL,
    kind    TEXT NOT NULL,
    detail  TEXT
);
