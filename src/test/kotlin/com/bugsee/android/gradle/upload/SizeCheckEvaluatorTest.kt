package com.bugsee.android.gradle.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class SizeCheckEvaluatorTest {

    private val empty = SizeCheckEvaluator.Thresholds(null, null, null, null)

    // ── anyActive ─────────────────────────────────────────────────

    @Test fun `anyActive is false when every threshold is null`() {
        assertFalse(empty.anyActive)
    }

    @Test fun `anyActive is true when at least one threshold is set`() {
        assertTrue(empty.copy(warningPercent = 5.0).anyActive)
        assertTrue(empty.copy(failPercent    = 10.0).anyActive)
        assertTrue(empty.copy(warningBytes   = 1).anyActive)
        assertTrue(empty.copy(failBytes      = 1).anyActive)
    }

    // ── PASS path ──────────────────────────────────────────────────

    @Test fun `evaluate returns PASS for shrunk artifact regardless of thresholds`() {
        // Even with absurdly low thresholds, a shrink must never
        // trigger — the whole feature is about catching growth.
        val r = SizeCheckEvaluator.evaluate(
            localSize = 9_000_000,
            baselineSize = 10_000_000,
            thresholds = empty.copy(warningPercent = 0.001, failPercent = 0.001,
                                     warningBytes = 1L, failBytes = 1L),
        )
        assertEquals(SizeCheckEvaluator.Outcome.PASS, r.outcome)
        assertEquals(-1_000_000L, r.deltaBytes)
        assertNull(r.triggeredBy)
    }

    @Test fun `evaluate returns PASS when no threshold is configured`() {
        val r = SizeCheckEvaluator.evaluate(
            localSize = 12_000_000,
            baselineSize = 10_000_000,
            thresholds = empty,
        )
        assertEquals(SizeCheckEvaluator.Outcome.PASS, r.outcome)
    }

    @Test fun `evaluate handles zero baseline by returning a sane PASS`() {
        // Defensive: a server bug could in theory return a zero
        // baseline. Don't fail the build on it.
        val r = SizeCheckEvaluator.evaluate(
            localSize = 12_000_000,
            baselineSize = 0,
            thresholds = empty.copy(failPercent = 1.0),
        )
        assertEquals(SizeCheckEvaluator.Outcome.PASS, r.outcome)
    }

    // ── WARN path ──────────────────────────────────────────────────

    @Test fun `evaluate triggers WARN when delta crosses warningPercent`() {
        // 12 MB / 10 MB → +20%. With warningPercent = 5, FAIL not set,
        // we expect WARN.
        val r = SizeCheckEvaluator.evaluate(
            localSize = 12_000_000,
            baselineSize = 10_000_000,
            thresholds = empty.copy(warningPercent = 5.0),
        )
        assertEquals(SizeCheckEvaluator.Outcome.WARN, r.outcome)
        assertTrue(r.triggeredBy?.startsWith("warningPercent") ?: false)
    }

    @Test fun `evaluate triggers WARN when delta crosses warningBytes only`() {
        val r = SizeCheckEvaluator.evaluate(
            localSize = 10_001_000,
            baselineSize = 10_000_000,
            thresholds = empty.copy(warningBytes = 500L),
        )
        assertEquals(SizeCheckEvaluator.Outcome.WARN, r.outcome)
        assertTrue(r.triggeredBy?.startsWith("warningBytes") ?: false)
    }

    // ── FAIL path ──────────────────────────────────────────────────

    @Test fun `evaluate triggers FAIL when delta crosses failPercent`() {
        val r = SizeCheckEvaluator.evaluate(
            localSize = 12_000_000,
            baselineSize = 10_000_000,
            thresholds = empty.copy(failPercent = 10.0),
        )
        assertEquals(SizeCheckEvaluator.Outcome.FAIL, r.outcome)
        assertTrue(r.triggeredBy?.startsWith("failPercent") ?: false)
    }

    @Test fun `evaluate prefers FAIL over WARN when both gates would trigger`() {
        // +20% ≥ 5% (warn) AND ≥ 10% (fail). Result must be FAIL —
        // the user wants the strongest signal, not the first one
        // crossed.
        val r = SizeCheckEvaluator.evaluate(
            localSize = 12_000_000,
            baselineSize = 10_000_000,
            thresholds = empty.copy(warningPercent = 5.0, failPercent = 10.0),
        )
        assertEquals(SizeCheckEvaluator.Outcome.FAIL, r.outcome)
    }

    @Test fun `evaluate prefers FAIL on bytes when percent would only WARN`() {
        // +0.5% (within warningPercent 5%) but +500 KB (above failBytes
        // 100 KB). Bytes gate wins → FAIL.
        val r = SizeCheckEvaluator.evaluate(
            localSize = 10_500_000,
            baselineSize = 10_000_000,
            thresholds = empty.copy(warningPercent = 5.0, failBytes = 100_000L),
        )
        assertEquals(SizeCheckEvaluator.Outcome.FAIL, r.outcome)
        assertTrue(r.triggeredBy?.startsWith("failBytes") ?: false)
    }

    // ── delta math ─────────────────────────────────────────────────

    @Test fun `evaluate computes percent delta against baseline`() {
        val r = SizeCheckEvaluator.evaluate(
            localSize = 11_000_000,
            baselineSize = 10_000_000,
            thresholds = empty,
        )
        assertEquals(1_000_000L, r.deltaBytes)
        assertEquals(10.0, r.deltaPercent, 1e-9)
    }

    // ── log message format ─────────────────────────────────────────

    @Test fun `formatMessage names the offending threshold for WARN`() {
        val r = SizeCheckEvaluator.Result(
            deltaBytes = 1_200_000,
            deltaPercent = 8.3,
            outcome = SizeCheckEvaluator.Outcome.WARN,
            triggeredBy = "warningPercent 5%",
        )
        val msg = SizeCheckEvaluator.formatMessage(
            localSize = 15_400_000,
            baselineSize = 14_200_000,
            baselineVersion = "1.4.2",
            baselineBuild = "318",
            result = r,
        )
        assertTrue(msg.contains("Bugsee size check"))
        assertTrue(msg.contains("version 1.4.2"))
        assertTrue(msg.contains("(318)"))
        assertTrue(msg.contains("+8.3%"))
        assertTrue(msg.contains("warningPercent 5%"))
    }

    @Test fun `formatMessage falls back to 'previous build' when version metadata missing`() {
        val r = SizeCheckEvaluator.Result(0, 0.0, SizeCheckEvaluator.Outcome.PASS, null)
        val msg = SizeCheckEvaluator.formatMessage(
            localSize = 100,
            baselineSize = 100,
            baselineVersion = null,
            baselineBuild = null,
            result = r,
        )
        assertTrue(msg.contains("vs previous build"))
    }

    @Test fun `formatBytes renders compact KB MB GB`() {
        assertEquals("512 B",  SizeCheckEvaluator.formatBytes(512))
        assertEquals("1.5 KB", SizeCheckEvaluator.formatBytes(1_536))
        assertEquals("1.0 MB", SizeCheckEvaluator.formatBytes(1_048_576))
        assertEquals("1.50 GB", SizeCheckEvaluator.formatBytes(1_610_612_736))
    }

    @Test fun `formatBytes uses period as decimal separator regardless of host locale`() {
        // Set the JVM default locale to one that uses comma as the
        // decimal separator. The formatter must still produce
        // periods so log-grep patterns relying on `+\d+\.\d+` keep
        // matching on non-en CI hosts (e.g. de_DE, fr_FR).
        val originalLocale = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            assertEquals("1.5 KB", SizeCheckEvaluator.formatBytes(1_536))
            assertEquals("1.0 MB", SizeCheckEvaluator.formatBytes(1_048_576))
        } finally {
            java.util.Locale.setDefault(originalLocale)
        }
    }

    // ── threshold edge cases (zero delta, NaN, infinity) ───────────

    @Test fun `evaluate returns PASS when localSize equals baseline`() {
        // Direct assertion of the zero-delta branch — currently
        // covered transitively via the `<= 0` guard but worth an
        // explicit test so a future "delta == 0 should warn" change
        // would surface here rather than slipping through.
        val r = SizeCheckEvaluator.evaluate(
            localSize = 10_000_000,
            baselineSize = 10_000_000,
            thresholds = empty.copy(failPercent = 1.0, warningPercent = 0.5),
        )
        assertEquals(SizeCheckEvaluator.Outcome.PASS, r.outcome)
        assertEquals(0L, r.deltaBytes)
        assertNull(r.triggeredBy)
    }

    // ── exact percent boundary (issue #198) ──────────────────────

    private fun pctOutcome(base: Long, delta: Long, pct: Double) = SizeCheckEvaluator.evaluate(
        localSize = base + delta, baselineSize = base, thresholds = empty.copy(failPercent = pct),
    ).outcome

    @Test fun `29 percent of 10000 fires exactly at 12900 and not just below`() {
        assertEquals(SizeCheckEvaluator.Outcome.FAIL, pctOutcome(10_000, 2_900, 29.0))
        assertEquals(SizeCheckEvaluator.Outcome.PASS, pctOutcome(10_000, 2_899, 29.0))
        assertEquals(SizeCheckEvaluator.Outcome.FAIL, pctOutcome(10_000, 2_901, 29.0))
    }

    @Test fun `warning percent is inclusive at the exact boundary too`() {
        val r = SizeCheckEvaluator.evaluate(12_900, 10_000, empty.copy(warningPercent = 29.0))
        assertEquals(SizeCheckEvaluator.Outcome.WARN, r.outcome)
    }

    @Test fun `fractional threshold 0_27 percent of 1_640_000 fires at 4428 and not 4427`() {
        // 0.27 * 1640000 = 442800.00000000006 in doubles: the exact rule must still fire.
        assertEquals(SizeCheckEvaluator.Outcome.FAIL, pctOutcome(1_640_000, 4_428, 0.27))
        assertEquals(SizeCheckEvaluator.Outcome.PASS, pctOutcome(1_640_000, 4_427, 0.27))
    }

    @Test fun `seven fractional digit threshold is exact on a 1e9 baseline`() {
        assertEquals(SizeCheckEvaluator.Outcome.FAIL, pctOutcome(1_000_000_000, 10_000_006, 1.0000006))
        assertEquals(SizeCheckEvaluator.Outcome.PASS, pctOutcome(1_000_000_000, 10_000_005, 1.0000006))
    }

    @Test fun `2_01 percent boundary`() {
        assertEquals(SizeCheckEvaluator.Outcome.FAIL, pctOutcome(10_000, 201, 2.01))
        assertEquals(SizeCheckEvaluator.Outcome.PASS, pctOutcome(10_000, 200, 2.01))
    }

    @Test fun `a huge threshold never fires and scientific notation is handled`() {
        assertEquals(SizeCheckEvaluator.Outcome.PASS, pctOutcome(1, Long.MAX_VALUE / 200, 1.0e300))
        assertEquals(SizeCheckEvaluator.Outcome.PASS, pctOutcome(1_000, 999_999, 1.0e10))
        assertEquals(SizeCheckEvaluator.Outcome.FAIL, pctOutcome(1_000, 100_000, 1.0e4))
    }

    @Test fun `non-finite thresholds never fire`() {
        assertFalse(SizeCheckEvaluator.reachesPercent(1_000, 10, Double.POSITIVE_INFINITY))
        assertFalse(SizeCheckEvaluator.reachesPercent(1_000, 10, Double.NaN))
    }

    @Test fun `digits beyond twelve fractional places are truncated`() {
        // 1e-13 truncates to 0 -> any positive delta reaches it; documents the cap.
        assertTrue(SizeCheckEvaluator.reachesPercent(1, 1_000_000_000_000L, 1.0e-13))
        // 0.1234567890123 truncates to 0.123456789012: delta*100 must reach it.
        assertTrue(SizeCheckEvaluator.reachesPercent(123_456_789_012L, 100_000_000_000_000L, 0.1234567890123))
        // 13th digit >= 5 must truncate, not round: 0.1234567890128 is 0.123456789012, not ...013.
        assertTrue(SizeCheckEvaluator.reachesPercent(123_456_789_012L, 100_000_000_000_000L, 0.1234567890128))
        // one byte less than the truncated value needs does not.
        assertFalse(SizeCheckEvaluator.reachesPercent(123_456_789_011L, 100_000_000_000_000L, 0.1234567890123))
    }

    @Test fun `zero baseline and shrink still pass with a percent threshold`() {
        assertEquals(SizeCheckEvaluator.Outcome.PASS, pctOutcome(0, 100, 1.0))
        assertEquals(SizeCheckEvaluator.Outcome.PASS, pctOutcome(10_000, -5_000, 1.0))
    }

    @Test fun `byte thresholds stay inclusive integer comparisons`() {
        val t = empty.copy(failBytes = 500)
        assertEquals(SizeCheckEvaluator.Outcome.FAIL, SizeCheckEvaluator.evaluate(10_500, 10_000, t).outcome)
        assertEquals(SizeCheckEvaluator.Outcome.PASS, SizeCheckEvaluator.evaluate(10_499, 10_000, t).outcome)
    }
}
