package com.trendpilot.backtest;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class BtcHedgeTest {

    @Test
    void shortGainsWhenBtcFallsMinusFeesAndFunding() {
        // 1000 U short, BTC 100 -> 90 over 8h: +100 move, -2 x 0.65 fees, -0.1 funding
        assertEquals(98.6, Sim.hedgePnl(1000, 100, 90, 8, 0.065, true), 1e-9);
    }

    @Test
    void openHedgeChargesOnlyEntryFee() {
        assertEquals(-50 - 0.65 - 0.05, Sim.hedgePnl(1000, 100, 105, 4, 0.065, false), 1e-9);
    }
}
