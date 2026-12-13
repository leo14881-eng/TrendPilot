package com.trendpilot;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/** 自动更新脚本：git 输出必须按 UTF-8 读取，否则 Telegram 里的中文提交说明会变成乱码。 */
class ScriptsTest {

    @Test
    void autoUpdateReadsGitOutputAsUtf8() throws Exception {
        String s = Files.readString(Path.of("scripts/auto-update.ps1"), StandardCharsets.UTF_8);
        assertThat(s).contains("StandardOutputEncoding = New-Object System.Text.UTF8Encoding")
                .contains("i18n.logOutputEncoding=UTF-8").contains("core.quotePath=false");
        // 除了 clone（输出丢弃），不允许直接捕获 git.exe 的输出
        assertThat(s.lines().filter(l -> l.contains("& git.exe") && !l.trim().startsWith("#")))
                .allMatch(l -> l.contains("clone") && l.contains("Out-Null"));
    }

    @Test
    void exportActionIsReadOnlyAndSkipsSecrets() throws Exception {
        String ps = Files.readString(Path.of("scripts/auto-update.ps1"), StandardCharsets.UTF_8);
        assertThat(ps).contains("export   = \"$BootClone && bash /tmp/tp-boot/scripts/linux/export.sh\"")
                .contains("/opt/trendpilot/export/trendpilot-export.tar.gz");
        String sh = Files.readString(Path.of("scripts/linux/export.sh"), StandardCharsets.UTF_8);
        assertThat(sh).doesNotContain("\r").contains("sqlite3 -readonly");
        // 只读：不写数据库；不导配置、日志、Telegram 消息
        assertThat(sh.lines().filter(l -> !l.trim().startsWith("#")))
                .noneMatch(l -> l.matches("(?i).*\\b(INSERT|UPDATE|DELETE|DROP|ALTER|VACUUM)\\b.*"))
                .noneMatch(l -> l.contains("$CONFIG") || l.contains("config/") || l.contains("logs/")
                        || l.contains("notification_outbox"));
    }

    @Test
    void diskActionOnlyReads() throws Exception {
        String ps = Files.readString(Path.of("scripts/auto-update.ps1"), StandardCharsets.UTF_8);
        assertThat(ps).contains("disk     = 'bash /opt/trendpilot/scripts/linux/disk-report.sh'");
        String sh = Files.readString(Path.of("scripts/linux/disk-report.sh"), StandardCharsets.UTF_8);
        assertThat(sh).doesNotContain("\r");
        // 只看不改：不删除、不停服务、不安装、不输出 crontab 内容和命令行参数
        assertThat(sh.lines().filter(l -> !l.trim().startsWith("#")))
                .noneMatch(l -> l.matches(".*\\b(rm -rf|systemctl (stop|restart|disable)|apt-get|crontab -l|truncate)\\b.*"))
                .noneMatch(l -> l.contains("/cmdline") || l.contains("config/"));
    }

    @Test
    void serverAutoUpdateDoesNotTreatStandbyAsStuck() throws Exception {
        String common = Files.readString(Path.of("scripts/linux/common.sh"), StandardCharsets.UTF_8);
        assertThat(common).doesNotContain("\r").contains("instance_role()").contains("$BASE/api/instance");
        String sh = Files.readString(Path.of("scripts/linux/auto-update.sh"), StandardCharsets.UTF_8);
        assertThat(sh).doesNotContain("\r");
        // 待命（另一台机器在运行）时 Monitor 本来就不跑：守护不因此重启，更新不因此回滚
        String watchdog = sh.substring(sh.indexOf("watchdog() {"), sh.indexOf("# ---------- 2."));
        assertThat(watchdog).contains("[ \"$(instance_role)\" = STANDBY ] && return 0");
        assertThat(watchdog.indexOf("instance_role")).isLessThan(watchdog.indexOf("systemctl restart"));
        String wait = sh.substring(sh.indexOf("wait_monitor_ok() {"), sh.indexOf("# GitHub Actions"));
        assertThat(wait).contains("[ \"$(instance_role)\" = STANDBY ] && return 0");
    }

    @Test
    void fallbackStartsThePcOnlyAfterTheServerIsStoppedAndItsDatabaseIsBack() throws Exception {
        String ps = Files.readString(Path.of("scripts/auto-update.ps1"), StandardCharsets.UTF_8).replace("\r", "");
        // 服务器端：停服务后再确认确实不在运行，否则退出码非 0
        assertThat(ps).contains("systemctl stop trendpilot.service && ! systemctl is-active --quiet trendpilot.service");
        String fb = ps.substring(ps.indexOf("} elseif ($action -eq 'fallback') {"), ps.indexOf("} elseif ($action -eq 'export') {"));
        int stopCheck = fb.indexOf("$ServerScripts.fallback) -eq 0");
        int download = fb.indexOf("root@${ip}:/opt/trendpilot/data/$n");
        int clearWal = fb.indexOf("trendpilot.db-wal");
        int start = fb.indexOf("Start-TrendPilot");
        assertThat(stopCheck).isPositive();
        assertThat(download).isGreaterThan(stopCheck);
        assertThat(start).isGreaterThan(download);
        assertThat(clearWal).isGreaterThan(stopCheck).isLessThan(start);
        // 只有一处启动电脑服务，而且在"全部成功"的分支里；失败要发 Telegram 请人工处理
        assertThat(fb.split("Start-TrendPilot", -1)).hasSize(2);
        assertThat(fb).contains("if ($ok)").contains("需要人工处理");
        // 替换前先备份本机数据库
        assertThat(fb).contains("before-fallback");
    }

    @Test
    void statusSummaryTodayUsesTheVietnamDayLikeTheDailyReport() throws Exception {
        String sh = Files.readString(Path.of("scripts/linux/status-push.sh"), StandardCharsets.UTF_8);
        // "今天" = 越南时间 0 点起（与 V2 日报同一日界），换算成 UTC 再和库里的 UTC 时间比较；不依赖服务器时区
        assertThat(sh).contains("day_start=$(date -u -d \"$(TZ=Asia/Ho_Chi_Minh date +%F) 00:00 +07:00\" +%Y-%m-%dT%H:%M:%S)");
        assertThat(sh).contains("今天（越南时间）开仓").contains("今天（越南时间）成交笔数");
        assertThat(sh).contains("稳定币参考偏离").contains("key = 'stable:refs'").contains("key = 'stable:at'");
        assertThat(sh).contains("key = 'depth-variant:retired'").contains("已停用（结论：深度门槛维持 3 万）");
    }

    @Test
    void exportCoversLaunchLpReportsVariantLogsAndLogCountsOnly() throws Exception {
        String sh = Files.readString(Path.of("scripts/linux/export.sh"), StandardCharsets.UTF_8);
        assertThat(sh).contains("tbl launch_event \"WHERE at >= '$SINCE'\"")
                .contains("tbl variant_decision \"WHERE created_at >= '$RECENT'\"")
                .contains("tbl risk_state_log")
                .contains("lp_snapshot_daily").contains("tbl lp_pool_snapshot \"WHERE ts >= $LP_RAW_SINCE\"")
                .contains("lp-daily-").contains("lp-weekly-")
                .contains("log-counts.sh");
        for (String t : new String[]{"lp_pool", "lp_pool_tvl", "lp_position", "lp_event", "lp_state", "lp_daily", "lp_day_close"}) {
            assertThat(sh).contains(t);
        }
        // 影子做空账本（第 19 节）：新表全部进导出
        assertThat(sh).contains("for t in short_book_state short_book_position short_book_source unlock_event unlock_index_cliff perp_instrument; do")
                .contains("tbl short_book_event \"WHERE at >= '$SINCE'\"").contains("tbl short_book_equity \"WHERE at >= '$SINCE'\"");
        // 山寨季仪表盘（16.7）和指标（16.6）：复盘要能核对每天有没有生成、内容对不对
        assertThat(sh).contains("for t in alt_season_daily alt_dashboard_daily coin_sector stablecoin_supply; do");
        // log counts: only hour, level, logger name and a count leave the server, never message text
        String lc = Files.readString(Path.of("scripts/linux/log-counts.sh"), StandardCharsets.UTF_8);
        assertThat(lc).doesNotContain("\r").contains("WARN|ERROR").contains("print hour \",\" lvl \",\" logger \",\" n");
        assertThat(lc.lines().filter(l -> !l.trim().startsWith("#"))).noneMatch(l -> l.contains("config/") || l.contains("$CONFIG"));
    }

    @Test
    void statusSummaryShowsNavDrawdownAndKeepsV1OutOfTheBookTable() throws Exception {
        String sh = Files.readString(Path.of("scripts/linux/status-push.sh"), StandardCharsets.UTF_8);
        assertThat(sh).doesNotContain("\r");
        String table = sh.substring(sh.indexOf("echo \"| 账本 |"), sh.indexOf("v1_line\n    echo"));
        assertThat(table).contains("| 账本 | 方向 | 持仓 |").contains("| 合计 U | 净值最大回撤% |")
                .contains("|---|---|---:|---:|---:|---:|---:|---:|---:|")
                .contains("for sb in U1 U1R N3 N3R K1 K1R K1S; do short_book \"$sb\"; done")
                .contains("book V2 position").contains("book V2D15 v2d_position").contains("book V3 v3_position")
                .contains("book \"$vname\" \"$vtable\" \"$vstart\"")
                .doesNotContain("book V1 ");
        // V1 单独一行，写明不可执行、不计入策略比较
        assertThat(sh).contains("V1 观察样本（不可执行，不计入策略比较）：持仓 $n，今天（越南时间）进 $o / 出 $c，合计 $t U");
        // 每行 9 列（表头 9 列，第 2 列是方向：多 / 空）
        String row = sh.substring(sh.indexOf("echo \"| $1 |"), sh.indexOf('\n', sh.indexOf("echo \"| $1 |")));
        assertThat(row).contains("| $1 | 多 |");
        assertThat(row.chars().filter(ch -> ch == '|').count()).isEqualTo(10);
        String shortRow = sh.substring(sh.indexOf("echo \"| $b |"), sh.indexOf('\n', sh.indexOf("echo \"| $b |")));
        assertThat(shortRow).contains("| $b | $dir |");
        assertThat(shortRow.chars().filter(ch -> ch == '|').count()).isEqualTo(10);
        String shortSql = sh.substring(sh.indexOf("# short-dd-sql-begin"), sh.indexOf("# short-dd-sql-end"));
        assertThat(shortSql).doesNotContainPattern("(?i)\\b(INSERT|UPDATE|DELETE|DROP|ALTER)\\b");
        // 只读
        String sql = sh.substring(sh.indexOf("# nav-dd-sql-begin"), sh.indexOf("# nav-dd-sql-end"));
        assertThat(sql).doesNotContainPattern("(?i)\\b(INSERT|UPDATE|DELETE|DROP|ALTER)\\b");
    }

    @Test
    void statusHistoryKeepsOneSnapshotPerDayForFourteenDaysWithoutForcePush() throws Exception {
        String sh = Files.readString(Path.of("scripts/linux/status-push.sh"), StandardCharsets.UTF_8);
        String hist = sh.substring(sh.indexOf("# ---------- 每日历史"));
        assertThat(hist).contains("server-status-history").contains("history/$today.md").contains("KEEP_DAYS=14")
                .doesNotContain("push -q -f").doesNotContain("--force");
    }

    @Test
    void statusShowsTelegramDeliveryCountsWithoutMessageTextOrSecrets() throws Exception {
        String sh = Files.readString(Path.of("scripts/linux/status-push.sh"), StandardCharsets.UTF_8);
        assertThat(sh).doesNotContain("\r").contains("Telegram 通知（最近 24 小时，状态 条数）");
        String tg = sh.lines().filter(l -> l.startsWith("tg_")).reduce("", (a, b) -> a + b + "\n");
        // 只读状态计数和失败原因：不读消息正文；原因只保留 HTTP 状态码和描述里的字母、空格、冒号（去掉数字，不会带出 chat id）
        assertThat(tg).contains("GROUP BY status").contains("SELECT last_error").contains("s/[^A-Za-z :]//g")
                .doesNotContain("SELECT text").doesNotContain("event_key");
    }

    @Test
    void dataPushSendsOnlyTheReadOnlyExportToThePrivateDataRepo() throws Exception {
        String sh = Files.readString(Path.of("scripts/linux/data-push.sh"), StandardCharsets.UTF_8);
        assertThat(sh).doesNotContain("\r")
                .contains("KEY=\"$APP_DIR/ssh/data_ed25519\"")
                .contains("REMOTE=git@github.com:leo14881-eng/trendpilot-data.git")
                .contains("bash \"$HERE/export.sh\"")
                .contains("KEEP_DAYS=30");
        // 只推 export.sh 的产物：不碰配置、日志原文和通知
        assertThat(sh.lines().filter(l -> !l.trim().startsWith("#")))
                .noneMatch(l -> l.contains("config/") || l.contains("$CONFIG") || l.contains("trendpilot.log")
                        || l.contains("notification_outbox") || l.contains("status_ed25519"));
        // 只用这一个远端；没有 key 就什么都不做
        assertThat(sh.lines().filter(l -> l.contains("github.com:"))).hasSize(1);
        assertThat(sh).contains("[ -f \"$KEY\" ] || exit 0");

        String install = Files.readString(Path.of("scripts/linux/install.sh"), StandardCharsets.UTF_8);
        assertThat(install).contains("ensure_data_key").contains("trendpilot-data.timer")
                .contains("OnCalendar=*-*-* 06:13:00 Asia/Ho_Chi_Minh").contains("scripts/linux/data-push.sh");

        String status = Files.readString(Path.of("scripts/linux/status-push.sh"), StandardCharsets.UTF_8);
        // 摘要只显示公钥，不读私钥
        assertThat(status).contains("data_ed25519.pub").doesNotContain("cat \"$APP_DIR/ssh/data_ed25519\"");
    }
}
