-- 真钱单的交易所回报（2026-12-06 审查修复）：按实际成交记账，不按计划数量。
-- fill_status：NULL = 演练 / 没发出；PENDING = 已发出、成交结果未确认；其余为交易所的最终状态
-- （Filled、PartiallyFilledCanceled、Cancelled、Rejected…）或 NOT_FOUND（交易所查不到这笔单，按没成交）。
ALTER TABLE live_dry_run_order ADD COLUMN fill_status TEXT;
ALTER TABLE live_dry_run_order ADD COLUMN filled_qty REAL;
ALTER TABLE live_dry_run_order ADD COLUMN filled_usdt REAL;
ALTER TABLE live_dry_run_order ADD COLUMN fees TEXT;          -- 手续费明细：币种=数量;币种=数量
ALTER TABLE live_dry_run_order ADD COLUMN send_error TEXT;
