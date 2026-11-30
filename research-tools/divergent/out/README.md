# 发散思路研究的数据

从研究分支 `research/divergent-2026-12-01` 合并到 main 时只带了小文件。三个大的原始数据（各 2.6–5.7 MB）留在研究分支，需要复现时从那里取：

- `deribit_fri_BTC.csv.gz`（O1 / O2 期权成交）
- `ev_bars.csv.gz`（A1 / A2 公告前后的 1 分钟 K 线）
- `spread_1m.csv.gz`（S1 跨所价差）

数据由研究分支上的 GitHub Actions（`.github/workflows/research-divergent.yml`，只在研究分支、只在 `research-tools/divergent/RUN` 改动时运行）下载；那个 workflow 和触发文件 `RUN` 没有合并到 main，在 main 上不会运行。
