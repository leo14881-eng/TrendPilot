package com.trendpilot.backtest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArchiveMarkerTest {

    @TempDir
    Path dir;

    private Path marker(Duration age) throws Exception {
        Path p = Files.createTempFile(dir, "m", ".none");
        Files.setLastModifiedTime(p, FileTime.from(Instant.now().minus(age)));
        return p;
    }

    @Test
    void oldMarkerForRecentMonthIsRetried() throws Exception {
        YearMonth last = YearMonth.now(ZoneOffset.UTC).minusMonths(1);
        String rel = "data/spot/monthly/klines/BTCUSDT/15m/BTCUSDT-15m-" + last + ".zip";
        assertTrue(Archive.staleMarker(rel, marker(Duration.ofDays(3))));
        assertFalse(Archive.staleMarker(rel, marker(Duration.ofHours(1))));
    }

    @Test
    void markerForOldMonthIsTrusted() throws Exception {
        String rel = "data/spot/monthly/klines/BTCUSDT/15m/BTCUSDT-15m-2023-01.zip";
        assertFalse(Archive.staleMarker(rel, marker(Duration.ofDays(300))));
    }

    @Test
    void dailyMarkerUsesItsMonth() throws Exception {
        String rel = "data/spot/daily/klines/BTCUSDT/15m/BTCUSDT-15m-" + YearMonth.now(ZoneOffset.UTC).atDay(1) + ".zip";
        assertTrue(Archive.staleMarker(rel, marker(Duration.ofDays(1))));
    }
}
