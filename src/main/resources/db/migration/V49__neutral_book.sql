-- K1 市场中性影子账本（2026-12-11，依据 docs/策略对比记录/2026-12-11-山寨多头重设计.md）：纯影子，不接真钱、不下单。
-- 复用影子做空账本的表；K1 的 BTC 多头腿是 LONG，其余仓位都是 SHORT。K1R 是同一账本里的随机基准。
ALTER TABLE short_book_position ADD COLUMN side TEXT NOT NULL DEFAULT 'SHORT';
