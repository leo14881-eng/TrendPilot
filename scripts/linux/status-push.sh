#!/usr/bin/env bash
# 每 5 分钟（systemd 定时器 trendpilot-status.timer）把固定格式的状态摘要推到公开仓库的 server-status 分支
# （用户 2026-10-22 同意公开，并选定"只推摘要"）。摘要字段事先固定，只有数字、时间和状态词：
# 不含日志原文、配置、进程列表或任何密钥。用服务器自己生成的 deploy key（ssh/status_ed25519，私钥不离开服务器）。
# server-status 分支只保留最新一次提交（强制推送）；另外每天一份快照推到 server-status-history 分支（保留 14 天，普通推送）。
# 推送失败只记日志，不影响服务。
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=common.sh
. "$HERE/common.sh"

KEY="$APP_DIR/ssh/status_ed25519"
REPO_DIR="$APP_DIR/status-repo"
[ -f "$KEY" ] || exit 0

q() { sqlite3 -readonly -separator ' ' "$DB" "$1" 2>/dev/null || echo "?"; }
num() { case "$1" in ''|*[!0-9.-]*) echo "?" ;; *) echo "$1" ;; esac; }

health=$(curl -fsS -m 10 "$BASE/api/health" 2>/dev/null)
hv() { echo "$health" | jq -r ".$1 // \"?\"" 2>/dev/null | head -c 40; }
# "今天" = 越南时间 0 点起（与 V2 日报同一日界），换算成 UTC 再和库里的 UTC 时间比较；不依赖服务器时区
day_start=$(date -u -d "$(TZ=Asia/Ho_Chi_Minh date +%F) 00:00 +07:00" +%Y-%m-%dT%H:%M:%S)
utc_start_ms=$(( $(date -u -d "$(date -u +%F) 00:00" +%s) * 1000 ))
since_1h=$(date -d '-1 hour' '+%Y-%m-%dT%H')

# 净值最大回撤%：和线上"净值回撤 > 25% 停开新仓"同一口径（AutoPromoter.perf / VariantTracker.checkDrawdown）：
# 资金 = 硬顶 20,000 U（application.yml capital.hard-cap），净值 = 资金 + 权益（已实现 + 浮动，equity_curve 每 5 分钟一点，再加当前值）
# − 起点权益；峰值从资金起算；取起点以来 (峰值 − 净值) / 峰值 的最大值。起点 = 变体登记的上线时间，V2 / V2D15 / V3 = 账本第一条记录。
# __BOOK__ / __TABLE__ / __START__ / __CAP__ 由 nav_dd 替换（ScriptsTest 用同一段 SQL 和 Java 口径对照）。
NAV_CAP=20000
# nav-dd-sql-begin
NAV_DD_SQL="WITH b AS (SELECT IFNULL((SELECT realized + unrealized FROM equity_curve WHERE book = '__BOOK__' AND at <= '__START__' ORDER BY at DESC, id DESC LIMIT 1), 0) AS base),
pts AS (SELECT at, id, realized + unrealized AS v FROM equity_curve WHERE book = '__BOOK__' AND at > '__START__'
    UNION ALL SELECT '9999', 0, (SELECT IFNULL(SUM(CAST(pnl_usdt AS REAL)), 0) FROM shadow_event WHERE book = '__BOOK__' AND type = 'SELL' AND pnl_usdt IS NOT NULL)
        + (SELECT IFNULL(SUM(CAST(mark_net AS REAL)), 0) FROM __TABLE__)),
nav AS (SELECT at, id, __CAP__ + v - (SELECT base FROM b) AS nav FROM pts),
run AS (SELECT nav, MAX(__CAP__, MAX(nav) OVER (ORDER BY at, id ROWS UNBOUNDED PRECEDING)) AS pk FROM nav)
SELECT printf('%.1f', 100.0 * MAX(0, MAX((pk - nav) / pk))) FROM run;"
# nav-dd-sql-end
nav_dd() {  # nav_dd <账本> <持仓表> [起点 UTC]
    local s=${NAV_DD_SQL//__BOOK__/$1}
    s=${s//__TABLE__/$2}
    s=${s//__START__/${3:-}}
    s=${s//__CAP__/$NAV_CAP}
    num "$(q "$s")"
}

# book_vals <账本> <持仓表>：持仓 今天开仓 今天平仓 累计已实现 未实现 合计（空格分隔）
book_vals() {
    local name=$1 table=$2
    local realized unreal
    realized=$(num "$(q "SELECT ROUND(IFNULL(SUM(CAST(pnl_usdt AS REAL)),0),2) FROM shadow_event WHERE book='$name' AND type='SELL' AND pnl_usdt IS NOT NULL;")")
    unreal=$(num "$(q "SELECT ROUND(IFNULL(SUM(CAST(mark_net AS REAL)),0),2) FROM $table;")")
    echo "$(num "$(q "SELECT COUNT(*) FROM $table;")") $(num "$(q "SELECT COUNT(*) FROM shadow_event WHERE book='$name' AND type='BUY' AND created_at >= '$day_start';")") $(num "$(q "SELECT COUNT(*) FROM shadow_event WHERE book='$name' AND type='SELL' AND created_at >= '$day_start';")") $realized $unreal $(awk -v a="$realized" -v b="$unreal" 'BEGIN{if (a=="?"||b=="?") print "?"; else printf "%.2f", a+b}')"
}

# book <账本> <持仓表> [起点 UTC]：账本表一行（方向：多 = 现货买入）
book() {
    local n o c r u t
    read -r n o c r u t <<< "$(book_vals "$1" "$2")"
    echo "| $1 | 多 | $n | $o | $c | $r | $u | $t | $(nav_dd "$1" "$2" "${3:-}") |"
}

# 影子做空账本（U1 / U1R / N3 / N3R，规则说明第 19 节）：自己的表 short_book_position / short_book_equity，同一套列
# 净值最大回撤% = 资金 20,000U + 已实现 + 未实现（short_book_equity 每次运行一点），峰值从资金起算
# short-dd-sql-begin
SHORT_DD_SQL="WITH nav AS (SELECT at, id, $NAV_CAP + realized + unrealized AS nav FROM short_book_equity WHERE book = '__BOOK__'),
run AS (SELECT nav, MAX($NAV_CAP, MAX(nav) OVER (ORDER BY at, id ROWS UNBOUNDED PRECEDING)) AS pk FROM nav)
SELECT printf('%.1f', IFNULL(100.0 * MAX(0, MAX((pk - nav) / pk)), 0)) FROM run;"
# short-dd-sql-end
short_book() {  # short_book <账本>
    local b=$1 n o c r u t d
    n=$(num "$(q "SELECT COUNT(*) FROM short_book_position WHERE book = '$b' AND status = 'OPEN';")")
    o=$(num "$(q "SELECT COUNT(*) FROM short_book_position WHERE book = '$b' AND opened_at >= '$day_start';")")
    c=$(num "$(q "SELECT COUNT(*) FROM short_book_position WHERE book = '$b' AND status = 'CLOSED' AND closed_at >= '$day_start';")")
    r=$(num "$(q "SELECT ROUND(IFNULL(SUM(pnl_usdt), 0), 2) FROM short_book_position WHERE book = '$b' AND status = 'CLOSED';")")
    u=$(num "$(q "SELECT ROUND(IFNULL(SUM(mark_net), 0), 2) FROM short_book_position WHERE book = '$b' AND status = 'OPEN';")")
    t=$(awk -v a="$r" -v b="$u" 'BEGIN{if (a=="?"||b=="?") print "?"; else printf "%.2f", a+b}')
    d=$(num "$(q "${SHORT_DD_SQL//__BOOK__/$b}")")
    local dir=空
    case "$b" in K1*) dir=多空 ;; esac
    echo "| $b | $dir | $n | $o | $c | $r | $u | $t | $d |"
}

# V1 是不可执行的观察样本（规则说明第 11 节：没有数量上限，每笔名义 1,000U），不放进账本表，单独一行
v1_line() {
    local n o c r u t
    read -r n o c r u t <<< "$(book_vals V1 v1_position)"
    echo "- V1 观察样本（不可执行，不计入策略比较）：持仓 $n，今天（越南时间）进 $o / 出 $c，合计 $t U"
}

plan=$(q "SELECT day, ROUND(open,2), skip_new, multiplier FROM btc_daily_plan ORDER BY day DESC LIMIT 1;")
level0=$(q "SELECT levels FROM btc_daily_plan ORDER BY day DESC LIMIT 1;" | sed -E 's/^0:([0-9.]+):.*/\1/; t; s/.*/-/')
# Telegram 通知送达情况（最近 24 小时，Outbox 计数）；失败原因只取 HTTP 状态码和 Telegram 描述里的字母部分，不含 token、chat id 或消息正文
since_24h=$(date -u -d '-24 hours' +%Y-%m-%dT%H:%M:%S)
tg_counts=$(q "SELECT status || ' ' || COUNT(*) FROM notification_outbox WHERE channel LIKE 'TELEGRAM%' AND created_at >= '$since_24h' GROUP BY status ORDER BY status;" | grep -E '^[A-Z_]+ [0-9]+$' | paste -sd, - | sed 's/,/，/g')
tg_last=$(q "SELECT last_error FROM notification_outbox WHERE channel LIKE 'TELEGRAM%' AND status = 'FAILED' AND created_at >= '$since_24h' ORDER BY id DESC LIMIT 1;")
tg_code=$(echo "$tg_last" | grep -oE '\b[45][0-9]{2}\b' | head -1)
tg_desc=$(echo "$tg_last" | grep -oE '"description":"[^"]*"' | head -1 | sed -E 's/"description":"//; s/"$//; s/[^A-Za-z :]//g' | cut -c1-80)
errors=$(awk -v s="$since_1h" '$1 >= s && /( WARN | ERROR )/' "$APP_DIR/logs/trendpilot.log" 2>/dev/null | wc -l)

summary() {
    echo "# TrendPilot 服务器状态摘要"
    echo
    echo "- 生成时间：$(date '+%F %T %Z')"
    echo "- 版本：$(cut -c1-7 "$VERSION_FILE" 2>/dev/null)"
    echo "- 服务：$(systemctl is-active trendpilot.service)，自动更新：$(systemctl is-active trendpilot-update.timer)"
    echo "- 健康：ok=$(hv ok)，最近成功 Monitor $(hv lastMonitorOk)，最近 Discovery $(hv lastDiscovery)，运行 $(hv uptimeMinutes) 分钟"
    echo "- 内存：$(free -m | awk 'NR==2{print $3"M / "$2"M"}')，硬盘：$(df -h / | awk 'NR==2{print $3" / "$2" ("$5")"}')"
    echo "- 最近 1 小时 WARN/ERROR 条数：$(num "$errors")"
    echo "- Telegram 通知（最近 24 小时，状态 条数）：${tg_counts:--}；最近一次失败：${tg_code:--} ${tg_desc:--}"
    echo
    echo "| 账本 | 方向 | 持仓 | 今天（越南时间）开仓 | 今天平仓 | 累计已实现 U | 未实现 U | 合计 U | 净值最大回撤% |"
    echo "|---|---|---:|---:|---:|---:|---:|---:|---:|"
    book V2 position
    book V2D15 v2d_position
    # 配置化影子变体（V5、V6…）从登记表自动列出（起点 = 登记的上线时间）；旧数据库没有登记表时只列 V5
    variants=$(sqlite3 -readonly -separator ' ' "$DB" "SELECT name, position_table, started_at FROM variant_registry WHERE status != 'ARCHIVED' ORDER BY LENGTH(name), name;" 2>/dev/null | grep -E '^V[0-9A-Z]+ [a-z0-9_]+ [0-9TZ:.-]+$')
    [ -n "$variants" ] || variants="V5 v5_position"
    while read -r vname vtable vstart; do
        [ -n "$vname" ] && book "$vname" "$vtable" "$vstart"
    done <<< "$variants"
    book V3 v3_position
    for sb in U1 U1R N3 N3R K1 K1R K1S; do short_book "$sb"; done
    echo
    echo "- 方向：多 = 现货买入；空 = 影子做空账本（U1 解锁前做空、N3 做空新上线永续，U1R / N3R 是各自的随机基准；多空 = K1 市场中性，多 BTC / 空高波动山寨，K1R 是随机基准，K1S 同 K1 但没有山寨季开关；纯影子，不接真钱）"
    echo "- 净值最大回撤%：按 20,000U 资金、含浮亏，从各账本自己的起点（变体 = 上线时间）算，和线上 25% 停开新仓同一口径；V2 和影子变体回撤超过 25% 都停开新仓"
    v1_line
    echo
    echo "- 影子变体风控（各自的亏损冻结 / 减半 / 恢复期）：$(q "SELECT GROUP_CONCAT(r.name || ' ' || IFNULL((SELECT value FROM app_state WHERE key = 'risk:' || r.name || ':status'), 'NORMAL'), ', ') FROM variant_registry r WHERE r.status != 'ARCHIVED';" | tr -cd 'A-Z0-9_ ,' | head -c 300)"
    echo "- 影子变体状态（ACTIVE 开新仓 / STOPPED 停开新仓、持仓卖完归档 / ARCHIVED 已归档；名字 状态 上线时间）：$(q "SELECT GROUP_CONCAT(name || ' ' || status || ' ' || substr(started_at, 1, 16), ', ') FROM variant_registry;" | tr -cd 'A-Z0-9_ ,:T-' | head -c 400)"
    echo "- 山寨季指标（日期 状态 宽度50% 宽度200% 山寨30日% 比BTC点 连续跑赢天数 ETH/BTC比50日线%）：$(q "SELECT day, state, ROUND(breadth50_pct), ROUND(breadth200_pct), ROUND(alt30_median_pct,1), ROUND(alt_vs_btc30_pct,1), outperform_days, ROUND(ethbtc_vs50_pct,1) FROM alt_season_daily ORDER BY day DESC LIMIT 1;" | tr -cd 'A-Z_0-9 .-' | head -c 120)"
    echo "- V2 参数集（自动转正）：$(q "SELECT IFNULL((SELECT value FROM app_state WHERE key = 'params:V2'), '基准');" | tr -cd 'a-z0-9=.,_-' | head -c 200 | sed 's/^$/基准/')"
    echo "- V2 开新仓：$(q "SELECT CASE WHEN IFNULL((SELECT value FROM app_state WHERE key = 'v2:entry-stop'), '') = '' THEN '正常' ELSE '已停，持仓按原规则卖出（' || (SELECT value FROM app_state WHERE key = 'v2:entry-stop') || '）' END;" | tr -d '\000-\037|<>' | head -c 400)"
    echo "- BTC 短线计划（日期 开盘 不开新一轮 金额倍数）：$plan；第 1 档挂单价：$level0"
    echo "- BTC 短线持仓数量（BTC）：$(num "$(q "SELECT qty FROM btc_daily_state WHERE id = 1;")")，成本 U：$(num "$(q "SELECT ROUND(cost,2) FROM btc_daily_state WHERE id = 1;")")，未实现 U：$(num "$(q "SELECT ROUND(s.qty * (SELECT close FROM kline_15m WHERE venue='BINANCE' AND symbol='BTCUSDT' ORDER BY open_time DESC LIMIT 1) - s.cost, 2) FROM btc_daily_state s WHERE s.id = 1;")")，累计已实现 U：$(num "$(q "SELECT ROUND(realized,2) FROM btc_daily_state WHERE id = 1;")")，今天（越南时间）成交笔数：$(num "$(q "SELECT COUNT(*) FROM btc_daily_trade WHERE voided = 0 AND created_at >= '$day_start';")")"
    echo "- 今天（UTC 日）BTCUSDT 最低 / 最高：$(q "SELECT MIN(low), MAX(high) FROM kline_15m WHERE venue='BINANCE' AND symbol='BTCUSDT' AND open_time >= $utc_start_ms;")"
    echo "- V2D15（深度门槛放宽到 1.5 万的对照账本）：$(q "SELECT CASE WHEN IFNULL((SELECT value FROM app_state WHERE key = 'depth-variant:retired'), 'false') != 'true' THEN '运行中' WHEN (SELECT COUNT(*) FROM v2d_position) = 0 THEN '已停用（结论：深度门槛维持 3 万）' ELSE '停开新仓，剩余 ' || (SELECT COUNT(*) FROM v2d_position) || ' 个持仓按原规则卖完后停用（结论：深度门槛维持 3 万）' END;" | head -c 300)"
    echo "- 稳定币参考偏离（交易对 偏离% 状态 价差bps 24h成交额U，时间 UTC；状态 OK 才参与判断，USDCUSDT 必需，FDUSDUSDT 不可信时只记录）：$(q "SELECT IFNULL((SELECT value FROM app_state WHERE key = 'stable:refs'), '-') || ' @ ' || IFNULL((SELECT value FROM app_state WHERE key = 'stable:at'), '-');" | tr -cd 'A-Za-z0-9_ .,%=:@+-' | head -c 400)"
    echo "- 最近一轮扫描（时间 数据状态 批准 实际买入）：$(q "SELECT j.started_at, j.data_status,
        (SELECT COUNT(*) FROM decision_log d WHERE d.generation = j.generation AND d.decision = 'BUY'),
        (SELECT COUNT(*) FROM decision_log d WHERE d.generation = j.generation AND d.funded = 1)
        FROM job_run j WHERE j.job = 'DISCOVERY' ORDER BY j.id DESC LIMIT 1;")"
    echo
    echo "## BTC 均线趋势（单独账本，影子）"
    echo
    echo "- 各份（均线 状态 USDT BTC 最近信号日）：$(q "SELECT GROUP_CONCAT('SMA' || sma || ' ' || state || ' ' || ROUND(usdt,2) || ' ' || ROUND(btc,6) || ' ' || IFNULL(last_signal_day,'-'), '；') FROM btc_trend_slot;")"
    echo "- 总价值 U（按最新价）：$(q "SELECT ROUND(SUM(CASE WHEN state = 'BTC' THEN btc * (SELECT CAST(value AS REAL) FROM btc_trend_meta WHERE key = 'last_price') ELSE usdt END), 2) FROM btc_trend_slot;")"
    echo "- 信号日 / 收盘 / SMA75 / SMA100 / SMA125 / SMA150：$(q "SELECT GROUP_CONCAT(value, ' / ') FROM (SELECT value FROM btc_trend_meta WHERE key IN ('signal_day','signal_close','sma75','sma100','sma125','sma150') ORDER BY CASE key WHEN 'signal_day' THEN 0 WHEN 'signal_close' THEN 1 WHEN 'sma75' THEN 2 WHEN 'sma100' THEN 3 WHEN 'sma125' THEN 4 ELSE 5 END);")"
    echo "- 影子成交笔数：$(num "$(q "SELECT COUNT(*) FROM btc_trend_trade;")")"
    echo
    echo "## 影子做空账本（方向：空，纯影子，不接真钱）"
    echo
    echo "- 账本状态（账本 状态 上线时间 UTC）：$(q "SELECT IFNULL(GROUP_CONCAT(book || ' ' || status || ' ' || substr(started_at, 1, 16), '，'), '-') FROM (SELECT * FROM short_book_state ORDER BY book);" | tr -cd 'A-Z0-9 :T，-' | head -c 300)"
    echo "- 已平仓（账本 笔数 每笔均值% 爆仓笔数）：$(q "SELECT IFNULL(GROUP_CONCAT(book || ' ' || n || ' ' || m || ' ' || l, '，'), '-') FROM (SELECT book, COUNT(*) AS n, printf('%+.2f', 100.0 * AVG(pnl_usdt / notional)) AS m, SUM(exit_reason = 'LIQUIDATED') AS l FROM short_book_position WHERE status = 'CLOSED' GROUP BY book ORDER BY book);" | tr -cd 'A-Z0-9 .+，-' | head -c 300)"
    echo "- 未来 7 天符合 U1 条件的解锁（合约 解锁日 占解锁前流通%）：$(q "SELECT IFNULL(GROUP_CONCAT(perp || ' ' || unlock_day || ' ' || printf('%.1f', frac * 100), '，'), '无') FROM (SELECT perp, unlock_day, MAX(frac) AS frac FROM unlock_event WHERE perp IS NOT NULL AND frac >= 0.01 AND unlock_day >= date('now') AND unlock_day <= date('now', '+7 days') GROUP BY perp, unlock_day ORDER BY unlock_day, perp);" | tr -cd 'A-Z0-9 .，-' | head -c 600)"
    echo "- 数据源（来源 最近成功日 今天尝试次数）：$(q "SELECT IFNULL(GROUP_CONCAT(source || ' ' || IFNULL(ok_day, '-') || ' ' || CASE WHEN tries_day = date('now') THEN tries ELSE 0 END, '，'), '-') FROM (SELECT * FROM short_book_source ORDER BY source);" | tr -cd 'A-Z0-9_ ，-' | head -c 200)"
    echo "- 最近一次尝试没成功的数据源（详情见 export 的 short_book_source）：$(q "SELECT IFNULL(GROUP_CONCAT(source, '，'), '无') FROM short_book_source WHERE last_error IS NOT NULL;" | tr -cd 'A-Z0-9_，无' | head -c 120)"
    echo "- 最近一次运行（UTC 开始时间 结果 数据状态）：$(q "SELECT started_at || ' ' || program_status || ' ' || data_status FROM job_run WHERE job = 'SHORT_BOOKS' ORDER BY id DESC LIMIT 1;" | tr -cd 'A-Z0-9 :.T_-' | head -c 80)"
    echo
    echo "## LP 影子盘（只读影子）"
    echo
    lp_since=$(( $(date -u +%s) - 86400 ))
    echo "- 池子状态（池子 资产 状态 上线检查时的 TVL万U 24h成交万U，原有 ETH 池没做检查记 -）：$(q "SELECT GROUP_CONCAT(pool || ' ' || IFNULL(asset, 'ETH') || ' ' || status || ' ' || CASE WHEN tvl_usd IS NULL THEN '-' ELSE printf('%.1f', tvl_usd / 10000) END || ' ' || CASE WHEN volume24h_usd IS NULL THEN '-' ELSE printf('%.1f', volume24h_usd / 10000) END, '，') FROM (SELECT * FROM lp_pool ORDER BY pool);" | tr -cd 'a-zA-Z0-9_ .，-' | head -c 400)"
    # 停用 / 暂不运行的原因（程序生成的固定说明文字，不含密钥；去掉控制字符和表格符号）
    echo "- 未运行池子的原因：$(q "SELECT IFNULL(GROUP_CONCAT(pool || ' ' || status || '：' || IFNULL(note, '-'), '；'), '无') FROM lp_pool WHERE status IN ('INACTIVE', 'REJECTED', 'PENDING', 'RETIRED');" | tr -d '\000-\037|<>' | head -c 600)"
    echo "- 池子地址：$(q "SELECT IFNULL(GROUP_CONCAT(pool || ' ' || address, '，'), '-') FROM (SELECT pool, address FROM lp_pool WHERE address IS NOT NULL ORDER BY pool);" | tr -cd 'a-zA-Z0-9_ ，-' | head -c 600)"
    echo "- 最近 24 小时覆盖率（池子 有效分钟占比% 有效分钟数 其中有永续报价的分钟数；当天才上线的池子按上线后的分钟数算）：$(q "SELECT GROUP_CONCAT(pool || ' ' || ROUND(100.0 * n / exp, 1) || '% ' || n || ' ' || pn, '，') FROM (SELECT pool, SUM(status = 'OK') AS n, SUM(status = 'OK' AND perp_mark IS NOT NULL) AS pn, MAX(1, MIN(1440, (CAST(strftime('%s', 'now') AS INTEGER) - MIN(ts)) / 60 + 1)) AS exp FROM lp_pool_snapshot WHERE ts >= $lp_since GROUP BY pool ORDER BY pool);" | tr -cd 'a-z0-9_ .%，-' | head -c 400)"
    lp_lp="FROM lp_state s LEFT JOIN lp_pool p ON p.pool = s.pool WHERE s.strategy NOT LIKE '%-hold5050' AND s.strategy NOT LIKE '%-usdc' AND s.strategy NOT LIKE '%-eth' AND s.strategy NOT LIKE '%-btc'"
    for lp_asset in ETH BTC STABLE; do
        lp_best="SELECT s.strategy || ' ' || printf('%+.2f', (json_extract(s.state_json, '\$.lastValue') / 10000.0 - 1) * 100) || '%' $lp_lp AND IFNULL(p.asset, 'ETH') = '$lp_asset' ORDER BY json_extract(s.state_json, '\$.lastValue')"
        lp_bench=$([ "$lp_asset" = STABLE ] && echo usdc || echo hold5050)
        echo "- $lp_asset 组做市策略累计收益最好 / 最差：$(q "$lp_best DESC LIMIT 1;" | tr -cd 'a-zA-Z0-9_ .%+-' | head -c 60) / $(q "$lp_best ASC LIMIT 1;" | tr -cd 'a-zA-Z0-9_ .%+-' | head -c 60)；基准 $lp_bench 平均：$(q "SELECT IFNULL(printf('%+.2f', AVG(json_extract(s.state_json, '\$.lastValue') / 10000.0 - 1) * 100) || '%', '-') FROM lp_state s LEFT JOIN lp_pool p ON p.pool = s.pool WHERE s.strategy LIKE '%-$lp_bench' AND IFNULL(p.asset, 'ETH') = '$lp_asset';" | tr -cd '0-9 .%+-' | head -c 20)"
    done
    echo "- 一次调仓链上成本 U（最新一分钟：60 万 gas × gasPrice + L1 数据费，按 ETH 价格换算）：$(q "SELECT GROUP_CONCAT(pool || ' ' || c || ' ' || src, '，') FROM (SELECT s.pool AS pool, printf('%.4f', (CAST(s.gas_price_wei AS REAL) * 600000 + CAST(s.l1_fee_wei AS REAL)) / 1e18 * COALESCE(s.gas_token_usd, s.perp_mark)) AS c, IFNULL(s.l1_source, 'noL1') AS src FROM lp_pool_snapshot s WHERE s.ts = (SELECT MAX(ts) FROM lp_pool_snapshot t WHERE t.pool = s.pool AND t.status = 'OK') AND s.status = 'OK' ORDER BY s.pool);" | tr -cd 'a-zA-Z0-9_ .，-' | head -c 400)"
    echo "- 各池 60 天起点（UTC）：$(q "SELECT IFNULL(GROUP_CONCAT(pool || ' ' || st, '，'), '-') FROM (SELECT pool, datetime(MIN(json_extract(state_json, '\$.startTs')), 'unixepoch') AS st FROM lp_state GROUP BY pool ORDER BY pool);" | tr -cd 'a-z0-9_ :，-' | head -c 400)"
    echo "- 稳定币脱钩事件（最近 24 小时 DEPEG 条数）：$(num "$(q "SELECT COUNT(*) FROM lp_event WHERE type = 'DEPEG' AND ts >= $lp_since;")")"
    echo "- 第一条 / 最新快照（UTC）：$(q "SELECT IFNULL(datetime(MIN(ts), 'unixepoch'), '-') || ' / ' || IFNULL(datetime(MAX(ts), 'unixepoch'), '-') FROM lp_pool_snapshot;" | tr -cd '0-9 :/-' | head -c 60)"
    echo
    echo "## 私有数据仓库（trendpilot-data）"
    echo
    # 只显示公钥（公开无妨）和最近一次推送的固定格式结果；私钥不读
    echo "- 数据仓库公钥：$(head -c 200 "$APP_DIR/ssh/data_ed25519.pub" 2>/dev/null | tr -cd 'a-zA-Z0-9 +/=@._-' || echo '-')"
    echo "- 数据仓库最近推送：$(head -c 120 "$APP_DIR/logs/data-push.status" 2>/dev/null | tr -cd 'a-zA-Z0-9 :+./_-' || echo '-')"
}

as_user() { sudo -u "$RUN_USER" -H env GIT_SSH_COMMAND="ssh -i $KEY -o BatchMode=yes -o StrictHostKeyChecking=accept-new -o UserKnownHostsFile=$APP_DIR/ssh/known_hosts" "$@"; }

if [ ! -d "$REPO_DIR/.git" ]; then
    mkdir -p "$REPO_DIR" && chown "$RUN_USER:$RUN_USER" "$REPO_DIR"
    as_user git -C "$REPO_DIR" init -q
    as_user git -C "$REPO_DIR" checkout -q -b server-status
    as_user git -C "$REPO_DIR" remote add origin git@github.com:leo14881-eng/TrendPilot.git
    as_user git -C "$REPO_DIR" config user.name "TrendPilot server"
    as_user git -C "$REPO_DIR" config user.email "server@trendpilot.invalid"
fi
summary > "$REPO_DIR/status.md"
chown "$RUN_USER:$RUN_USER" "$REPO_DIR/status.md"
as_user git -C "$REPO_DIR" add status.md
if as_user git -C "$REPO_DIR" rev-parse -q --verify HEAD >/dev/null; then
    as_user git -C "$REPO_DIR" commit -q --amend -m "status $(date '+%F %T %Z')"
else
    as_user git -C "$REPO_DIR" commit -q -m "status $(date '+%F %T %Z')"
fi
as_user timeout 60 git -C "$REPO_DIR" push -q -f origin server-status 2>>"$APP_DIR/logs/status-push.log" \
    || log "状态摘要推送失败（见 logs/status-push.log）"

# ---------- 每日历史（server-status-history 分支，周复盘 2026-11-01 R4）
# 每个越南日第一次运行时把上面同一份固定字段摘要另存为 history/<日期>.md，保留最近 14 天（更早的删掉）。
# 每天一个提交，普通推送（不覆盖历史）；推送失败下次运行再推。只有摘要里的固定字段，不含密钥或日志原文。
KEEP_DAYS=14
HIST_DIR="$APP_DIR/status-history-repo"
HIST_BRANCH=server-status-history
today=$(TZ=Asia/Ho_Chi_Minh date +%F)
if [ ! -d "$HIST_DIR/.git" ]; then
    mkdir -p "$HIST_DIR" && chown "$RUN_USER:$RUN_USER" "$HIST_DIR"
    as_user git -C "$HIST_DIR" init -q
    as_user git -C "$HIST_DIR" remote add origin git@github.com:leo14881-eng/TrendPilot.git
    as_user git -C "$HIST_DIR" config user.name "TrendPilot server"
    as_user git -C "$HIST_DIR" config user.email "server@trendpilot.invalid"
    # 远端已有这个分支就接着它写，没有就新建一个独立分支
    if as_user timeout 60 git -C "$HIST_DIR" fetch -q origin "$HIST_BRANCH" 2>>"$APP_DIR/logs/status-push.log"; then
        as_user git -C "$HIST_DIR" checkout -q -B "$HIST_BRANCH" FETCH_HEAD
    else
        as_user git -C "$HIST_DIR" checkout -q --orphan "$HIST_BRANCH"
    fi
fi
if [ ! -f "$HIST_DIR/history/$today.md" ]; then
    mkdir -p "$HIST_DIR/history"
    cp "$REPO_DIR/status.md" "$HIST_DIR/history/$today.md"
    chown -R "$RUN_USER:$RUN_USER" "$HIST_DIR/history"
    cutoff=$(TZ=Asia/Ho_Chi_Minh date -d "-$KEEP_DAYS days" +%F)
    for f in "$HIST_DIR"/history/*.md; do
        [ -e "$f" ] || continue
        d=$(basename "$f" .md)
        if [[ "$d" < "$cutoff" ]]; then as_user git -C "$HIST_DIR" rm -q --cached --ignore-unmatch "history/$d.md"; rm -f "$f"; fi
    done
    as_user git -C "$HIST_DIR" add -A history
    as_user git -C "$HIST_DIR" commit -q -m "status history $today" || true
fi
head_sha=$(as_user git -C "$HIST_DIR" rev-parse -q --verify HEAD 2>/dev/null)
if [ -n "$head_sha" ] && [ "$(cat "$HIST_DIR/.git/last-pushed" 2>/dev/null)" != "$head_sha" ]; then
    if as_user timeout 60 git -C "$HIST_DIR" push -q origin "$HIST_BRANCH" 2>>"$APP_DIR/logs/status-push.log"; then
        echo "$head_sha" > "$HIST_DIR/.git/last-pushed"
    else
        log "状态历史推送失败（见 logs/status-push.log），下次再推"
    fi
fi
