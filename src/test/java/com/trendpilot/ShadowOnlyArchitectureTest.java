package com.trendpilot;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * 硬边界：系统只做影子模拟，不允许依赖任何交易所下单 SDK。
 */
@AnalyzeClasses(packages = "com.trendpilot", importOptions = ImportOption.DoNotIncludeTests.class)
class ShadowOnlyArchitectureTest {

    static final String LIVE = "com.trendpilot.live..";

    @ArchTest
    static final ArchRule noExchangeTradingSdk = noClasses()
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.binance..",
                    "com.bybit..",
                    "io.contek..",
                    "org.knowm.xchange..",
                    "info.bitrich.xchangestream..")
            .because("TrendPilot 只做影子模拟，capital_authority 固定为 NONE_SHADOW_ONLY");

    /** 签名、私钥相关的类：调用交易所私有接口或链上发交易都离不开它们，影子系统一个都不该用。 */
    @ArchTest
    static final ArchRule noSigningOrPrivateKeys = noClasses().that().resideOutsideOfPackage(LIVE)
            .should().dependOnClassesThat().haveFullyQualifiedName("javax.crypto.Mac")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("javax.crypto.spec.SecretKeySpec")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("java.security.Signature")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("java.security.PrivateKey")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("java.security.KeyFactory")
            .orShould().dependOnClassesThat().resideInAnyPackage("org.web3j..", "org.bouncycastle..")
            .because("影子盘只做模拟：不签名、不持有私钥，不调用交易所私有接口、不发链上交易（真钱门槛单独在 com.trendpilot.live）");

    /** 真钱门槛里也只有 BybitSigner 做签名。 */
    @ArchTest
    static final ArchRule onlyBybitSignerSigns = noClasses().that().resideInAPackage(LIVE).and().doNotHaveSimpleName("BybitSigner")
            .should().dependOnClassesThat().haveFullyQualifiedName("javax.crypto.Mac")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("javax.crypto.spec.SecretKeySpec")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("java.security.PrivateKey")
            .because("签名集中在一个类里，方便审查");

    /** 下单的 HTTP 类只有 LiveOrderService 能调用（它前面有下单前检查和两道开关）。 */
    @ArchTest
    static final ArchRule onlyLiveOrderServiceUsesTheSender = noClasses().that().doNotHaveSimpleName("LiveOrderService")
            .and().doNotHaveSimpleName("BybitOrderSender")
            .should().dependOnClassesThat().haveFullyQualifiedName("com.trendpilot.live.BybitOrderSender")
            .because("真实下单必须先过 LiveOrderGuard，且被 live.enabled / live.dry-run / CapitalAuthority 挡住");

    /** 真钱门槛里只有 BybitOrderSender 发 POST（其余都是只读 GET）。 */
    @ArchTest
    static final ArchRule onlySenderPosts = noClasses().that().resideInAPackage(LIVE).and().doNotHaveSimpleName("BybitOrderSender")
            .should().callMethod(org.springframework.web.client.RestClient.class, "post")
            .because("余额、成交记录、API Key 权限都是只读查询");

    /** 影子盘不调用真钱门槛；只有 Telegram 指令（/stoplive、/startlive）可以用 kill switch。 */
    @ArchTest
    static final ArchRule shadowDoesNotUseLive = noClasses().that().resideOutsideOfPackages(LIVE, "com.trendpilot.notify..")
            .should().dependOnClassesThat().resideInAPackage(LIVE)
            .because("目前没有任何影子策略接入真钱下单");

    /** 交易所下单、账户、资金划转等私有接口路径，以及链上发交易的 RPC 方法。 */
    static final Pattern PRIVATE_API = Pattern.compile(
            "/api/v3/order|/api/v3/account|/api/v3/myTrades|/api/v3/userDataStream|/sapi/|/fapi/v\\d/(order|account|positionRisk|leverage)"
                    + "|/v5/order|/v5/account|/v5/position|/v5/asset|/v5/user|eth_sendRawTransaction|eth_sendTransaction|eth_sign|personal_");

    static List<String> privateApiHits(String text) {
        return text.lines().filter(l -> PRIVATE_API.matcher(l).find()).toList();
    }

    @Test
    void mainCodeNeverMentionsPrivateExchangeOrSigningEndpoints() throws Exception {
        try (var files = Files.walk(Path.of("src/main"))) {
            for (Path f : files.filter(Files::isRegularFile).filter(f -> !f.startsWith(LIVE_DIR)).toList()) {
                assertThat(privateApiHits(Files.readString(f, StandardCharsets.UTF_8))).as(f.toString()).isEmpty();
            }
        }
    }

    static final Path LIVE_DIR = Path.of("src", "main", "java", "com", "trendpilot", "live");

    /** 真钱门槛：私有接口路径只在 BybitPrivateClient（只读查询 + 构造下单请求），HTTP POST 只在 BybitOrderSender。 */
    @Test
    void liveCodeKeepsPrivateEndpointsAndPostsInOnePlaceEach() throws Exception {
        try (var files = Files.walk(LIVE_DIR)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                String name = f.getFileName().toString();
                String text = Files.readString(f, StandardCharsets.UTF_8);
                if (!name.equals("BybitPrivateClient.java")) assertThat(privateApiHits(text)).as(name).isEmpty();
                if (!name.equals("BybitOrderSender.java")) assertThat(text).as(name).doesNotContain(".post()");
            }
        }
        String client = Files.readString(LIVE_DIR.resolve("BybitPrivateClient.java"), StandardCharsets.UTF_8);
        assertThat(client).doesNotContain(".post()").doesNotContain("BybitOrderSender ");
    }

    @Test
    void theGuardsCatchViolations() {
        // 规则本身有效：签名类和私有接口路径都能被发现
        assertThatThrownBy(() -> noSigningOrPrivateKeys.check(new ClassFileImporter().importClasses(SignsRequests.class)))
                .isInstanceOf(AssertionError.class);
        assertThat(privateApiHits("http.post().uri(\"/api/v3/order?symbol={s}\")")).hasSize(1);
        assertThat(privateApiHits("call(\"/v5/order/create\")")).hasSize(1);
        assertThat(privateApiHits("Call(\"eth_sendRawTransaction\", to, data)")).hasSize(1);
        assertThat(privateApiHits("http.get().uri(\"/api/v3/klines?symbol={s}\")")).isEmpty();
        assertThat(privateApiHits("/fapi/v1/premiumIndex?symbol=")).isEmpty();
    }

    /** 只给上面的规则自检用（测试代码不在规则扫描范围内）。 */
    static final class SignsRequests {
        static byte[] sign(byte[] key, byte[] data) throws Exception {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        }
    }

    @ArchTest
    static final ArchRule trackingOnlyObserves = noClasses().that().resideInAPackage("com.trendpilot.tracking..")
            .should().dependOnClassesThat().resideInAnyPackage("com.trendpilot.portfolio..", "com.trendpilot.capital..",
                    "com.trendpilot.monitor..", "com.trendpilot.variant..")
            .because("信号跟踪只读行情、只写跟踪表，不写正式账本、不调用资金分配");

    static final String[] STRATEGY_PACKAGES = {
            "com.trendpilot.portfolio..", "com.trendpilot.capital..", "com.trendpilot.monitor..", "com.trendpilot.variant..",
            "com.trendpilot.v3..", "com.trendpilot.btcdaily..", "com.trendpilot.observation..", "com.trendpilot.signal..",
            "com.trendpilot.tracking..", "com.trendpilot.risk..", "com.trendpilot.v2n..", "com.trendpilot.replay..",
            "com.trendpilot.universe..", "com.trendpilot.report..", "com.trendpilot.fastwatch..", "com.trendpilot.backtest.."};

    /** 山寨季提醒和仪表盘只读行情、写自己的表和通知：不碰任何账本、资金、下单模拟或退出规则（用户 2026-11-08：只显示信息）。 */
    @ArchTest
    static final ArchRule altSeasonOnlyInforms = noClasses().that().resideInAPackage("com.trendpilot.altseason..")
            .should().dependOnClassesThat().resideInAnyPackage("com.trendpilot.portfolio..", "com.trendpilot.capital..",
                    "com.trendpilot.monitor..", "com.trendpilot.variant..", "com.trendpilot.v3..", "com.trendpilot.btcdaily..",
                    "com.trendpilot.btctrend..", "com.trendpilot.observation..", "com.trendpilot.signal..", "com.trendpilot.risk..",
                    "com.trendpilot.v2n..", "com.trendpilot.fastwatch..", "com.trendpilot.lpshadow..", "com.trendpilot.report..")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("com.trendpilot.market.ExecutionSimulator")
            .because("山寨季提醒和仪表盘只显示信息，不触发任何买卖、不改任何账本");

    @ArchTest
    static final ArchRule btcTrendIsIndependent = noClasses().that().resideInAPackage("com.trendpilot.btctrend..")
            .should().dependOnClassesThat().resideInAnyPackage(STRATEGY_PACKAGES)
            .because("BTC 均线趋势是单独的程序和资金（用户 2026-10-23 要求和之前的功能分开），只复用行情、通知、任务记录等基础设施");

    @ArchTest
    static final ArchRule strategiesDoNotUseBtcTrend = noClasses().that().resideInAnyPackage(STRATEGY_PACKAGES)
            .should().dependOnClassesThat().resideInAPackage("com.trendpilot.btctrend..")
            .because("其他账本不计入、不读取 BTC 均线趋势的资金和统计");

    static final String SHORT_BOOKS = "com.trendpilot.shortbook..";

    /**
     * 影子做空账本（U1 / N3 和随机基准，2026-12-01）：纯影子记账，不依赖真钱模块，不依赖任何其他账本或模拟成交，
     * 也没有任何下单代码（不发 POST、不碰私有接口路径）。
     */
    @ArchTest
    static final ArchRule shortBooksAreShadowOnly = noClasses().that().resideInAPackage(SHORT_BOOKS)
            .should().dependOnClassesThat().resideInAPackage(LIVE)
            .orShould().dependOnClassesThat().resideInAnyPackage(STRATEGY_PACKAGES)
            .orShould().dependOnClassesThat().resideInAnyPackage("com.trendpilot.btctrend..", "com.trendpilot.lpshadow..",
                    "com.trendpilot.altseason..", "com.trendpilot.launch..")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("com.trendpilot.market.ExecutionSimulator")
            .orShould().callMethod(org.springframework.web.client.RestClient.class, "post")
            .because("影子做空账本只做前向验证，不接真钱、不下单（用户 2026-12-01）");

    @ArchTest
    static final ArchRule nothingElseUsesShortBooks = noClasses().that().resideOutsideOfPackage(SHORT_BOOKS)
            .should().dependOnClassesThat().resideInAPackage(SHORT_BOOKS)
            .because("其他账本和真钱门槛不读取影子做空账本；每日汇总通过 job.DailySummarySection 接口拿文字");

    static final Path SHORT_BOOK_DIR = Path.of("src", "main", "java", "com", "trendpilot", "shortbook");

    @Test
    void shortBooksHaveNoOrderCode() throws Exception {
        try (var files = Files.walk(SHORT_BOOK_DIR)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                String text = Files.readString(f, StandardCharsets.UTF_8);
                assertThat(privateApiHits(text)).as(f.toString()).isEmpty();
                assertThat(text).as(f.toString()).doesNotContain(".post()").doesNotContain("com.trendpilot.live")
                        .doesNotContainIgnoringCase("placeOrder").doesNotContain("/v5/order");
            }
        }
    }

    /** 真钱门槛和影子盘隔离：不读写任何影子账本、策略或模拟成交。 */
    @ArchTest
    static final ArchRule liveIsIsolatedFromShadow = noClasses().that().resideInAPackage(LIVE)
            .should().dependOnClassesThat().resideInAnyPackage(STRATEGY_PACKAGES)
            .orShould().dependOnClassesThat().resideInAnyPackage("com.trendpilot.btctrend..", "com.trendpilot.lpshadow..",
                    "com.trendpilot.altseason..", "com.trendpilot.launch..")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("com.trendpilot.market.ExecutionSimulator")
            .because("真钱门槛单独一套表和逻辑，和影子盘代码隔离");
}
