package com.trendpilot.shortbook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

/** 登记规则（unlocks.py / newperp_short.py）逐项对照。 */
class ShortBookRulesTest {

    @Test
    void costIsBybitPerpTakerPlusSlippageRoundTrip() {
        assertThat(ShortBookRules.COST).isCloseTo(0.0031, within(1e-12));
        assertThat(ShortBookRules.NOTIONAL).isEqualTo(ShortBookRules.CAPITAL * 0.05);
    }

    @Test
    void shortNetIsMinusReturnPlusFundingMinusCostCappedAtMinusOne() {
        assertThat(ShortBookRules.shortNet(10, 9, 0.002)).isCloseTo(0.1 + 0.002 - 0.0031, within(1e-12));
        assertThat(ShortBookRules.shortNet(10, 25, 0)).isEqualTo(-1.0);
    }

    @Test
    void u1EntersSevenDaysBeforeTheUnlockDay() {
        LocalDate today = LocalDate.parse("2026-12-10");
        LocalDate t = ShortBookRules.u1UnlockDayEnterableOn(today);
        assertThat(t).isEqualTo(LocalDate.parse("2026-12-16"));
        assertThat(ShortBookRules.u1EntryDay(t)).isEqualTo(today.minusDays(1));
        assertThat(ShortBookRules.closeMs(today.minusDays(1))).isEqualTo(Instant.parse("2026-12-10T00:00:00Z").toEpochMilli());
    }

    @Test
    void cliffFractionUsesCirculatingOfTheDayBeforeAndSumsSameDayCliffs() throws Exception {
        String json = """
                {"documentedData":{"data":[
                  {"label":"a","data":[{"timestamp":1796342400,"unlocked":600},{"timestamp":1796428800,"unlocked":600},{"timestamp":1796515200,"unlocked":700}]},
                  {"label":"b","data":[{"timestamp":1796342400,"unlocked":400},{"timestamp":1796428800,"unlocked":400},{"timestamp":1796515200,"unlocked":420}]}]},
                 "metadata":{"events":[
                  {"timestamp":1796518800,"unlockType":"cliff","noOfTokens":[100]},
                  {"timestamp":1796520000,"unlockType":"cliff","noOfTokens":[10, 10]},
                  {"timestamp":1796518800,"unlockType":"linear","noOfTokens":[5000]}]}}
                """;
        List<ShortBookRules.Cliff> c = ShortBookRules.cliffs(new ObjectMapper().readTree(json));
        assertThat(c).hasSize(1);
        assertThat(c.get(0).day()).isEqualTo(LocalDate.ofEpochDay(1796515200L / 86400));
        assertThat(c.get(0).tokens()).isEqualTo(120);
        assertThat(c.get(0).circBefore()).isEqualTo(1000);   // T−1 那天两个分类相加
        assertThat(c.get(0).frac()).isCloseTo(0.12, within(1e-12));
    }

    @Test
    void indexEntryParsesSymbolAndWindowedCliffs() throws Exception {
        String json = """
                {"protocolSlug":"big-time","gecko_id":"big-time","circSupply":1000,
                 "tokenPrice":[{"symbol":"bigtime","price":0.1}],
                 "unlockEvents":[{"timestamp":1796342400,"summary":{"totalTokensCliff":50}},
                                 {"timestamp":1700000000,"summary":{"totalTokensCliff":50}},
                                 {"timestamp":1796428800,"summary":{}}]}
                """;
        var e = DefiLlamaEmissions.parseIndexEntry(new ObjectMapper().readTree(json), LocalDate.parse("2026-11-01"),
                LocalDate.parse("2027-01-31"));
        assertThat(e.symbol()).isEqualTo("BIGTIME");
        assertThat(e.cliffs()).hasSize(1);
        assertThat(DefiLlamaEmissions.parseIndexEntry(new ObjectMapper().readTree("{\"gecko_id\":\"x\"}"),
                LocalDate.EPOCH, LocalDate.EPOCH)).isNull();
    }

    @Test
    void perpMappingTriesPlainThenThousandPrefix() {
        var inst = new java.util.HashMap<String, ShortBookStore.Instrument>();
        inst.put("1000PEPEUSDT", new ShortBookStore.Instrument("1000PEPEUSDT", "1000PEPE", 0, "Trading", ""));
        inst.put("ARBUSDT", new ShortBookStore.Instrument("ARBUSDT", "ARB", 0, "Trading", ""));
        assertThat(ShortBookService.perpFor("ARB", inst)).isEqualTo("ARBUSDT");
        assertThat(ShortBookService.perpFor("PEPE", inst)).isEqualTo("1000PEPEUSDT");
        assertThat(ShortBookService.perpFor("NOPE", inst)).isNull();
        assertThat(ShortBookService.tokenOf(inst.get("1000PEPEUSDT"))).isEqualTo("PEPE");
    }
}
