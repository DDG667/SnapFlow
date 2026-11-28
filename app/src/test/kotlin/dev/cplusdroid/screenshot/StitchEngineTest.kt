package dev.cplusdroid.screenshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

class StitchEngineTest {

    private val cols = StitchEngine.DEFAULT_COLS
    private val frameH = 2400

    /**
     * Generates a synthetic scrollable page signature of height [worldH] with
     * varied colors, horizontal dividers, text-like high-frequency rows, and
     * alternating card blocks so every vertical section has realistic structure.
     */
    private fun makeRichWorld(worldH: Int): Array<IntArray> {
        return Array(worldH) { y ->
            val row = IntArray(cols * 3)
            val card = y / 180
            val inCard = y % 180
            val isDivider = inCard < 4
            val isTitle = inCard in 20..42
            val isBody1 = inCard in 60..76
            val isBody2 = inCard in 92..108
            val isBadge = inCard in 126..148

            for (c in 0 until cols) {
                var r = 245
                var g = 246
                var b = 250
                if (isDivider) {
                    r = 210; g = 215; b = 222
                } else if (isTitle && c in 10..(50 + (card * 17) % 45)) {
                    // Pseudo-random per-card title bar
                    val bit = ((c * 7 + card * 31 + y * 3) % 5) != 0
                    if (bit) {
                        r = 30 + (card * 47) % 90
                        g = 40 + (card * 29) % 80
                        b = 120 + (card * 61) % 110
                    }
                } else if ((isBody1 || isBody2) && c in 10..110) {
                    val hash = (c * 13 + y * 7 + card * 53) and 7
                    if (hash < 4) {
                        r = 65; g = 75; b = 88
                    }
                } else if (isBadge && c in 12..28) {
                    r = 60 + (card * 73) % 170
                    g = 180 - (card * 37) % 110
                    b = 90 + (card * 97) % 140
                }
                row[c * 3] = r
                row[c * 3 + 1] = g
                row[c * 3 + 2] = b
            }
            row
        }
    }

    private fun buildFrame(
        world: Array<IntArray>,
        scrollY: Int,
        topBarH: Int = 0,
        bottomBarH: Int = 0,
        scrollbar: Boolean = false,
        fab: Boolean = false,
        whiteAfterWorldY: Int? = null
    ): StitchEngine.FrameSignature {
        val rgb = ByteArray(frameH * cols * 3)
        val rowEnergy = IntArray(frameH)

        for (y in 0 until frameH) {
            val wy = scrollY + y
            val baseRow = when {
                y < topBarH -> {
                    IntArray(cols * 3) { idx ->
                        val c = idx / 3
                        val ch = idx % 3
                        if (y > topBarH - 3) 180
                        else if (y in 40..64 && c in 14..54 && ((c + y) % 3 != 0)) {
                            if (ch == 2) 220 else 40
                        } else {
                            if (ch == 0) 24 else if (ch == 1) 32 else 44
                        }
                    }
                }
                y >= frameH - bottomBarH -> {
                    IntArray(cols * 3) { idx ->
                        val c = idx / 3
                        val ch = idx % 3
                        if (y < frameH - bottomBarH + 3) 190
                        else if ((c % 25) in 10..15 && y in (frameH - bottomBarH / 2 - 12)..(frameH - bottomBarH / 2 + 12)) {
                            if (ch == 1) 200 else 80
                        } else {
                            30
                        }
                    }
                }
                whiteAfterWorldY != null && wy >= whiteAfterWorldY -> {
                    IntArray(cols * 3) { 255 }
                }
                else -> {
                    world[wy.coerceIn(0, world.lastIndex)].copyOf()
                }
            }

            if (scrollbar && y in (topBarH + 120)..(topBarH + 380)) {
                for (c in (cols - 2) until cols) {
                    baseRow[c * 3] = 120
                    baseRow[c * 3 + 1] = 130
                    baseRow[c * 3 + 2] = 140
                }
            }

            if (fab && y in (frameH - bottomBarH - 220)..(frameH - bottomBarH - 60)) {
                for (c in (cols - 18) until (cols - 4)) {
                    baseRow[c * 3] = 0
                    baseRow[c * 3 + 1] = 200
                    baseRow[c * 3 + 2] = 220
                }
            }

            var energy = 0
            for (c in 0 until cols) {
                val r = baseRow[c * 3]
                val g = baseRow[c * 3 + 1]
                val b = baseRow[c * 3 + 2]
                val out = (y * cols + c) * 3
                rgb[out] = r.toByte()
                rgb[out + 1] = g.toByte()
                rgb[out + 2] = b.toByte()
                if (c > 0) {
                    energy += (abs(r - baseRow[(c - 1) * 3]) +
                        abs(g - baseRow[(c - 1) * 3 + 1]) +
                        abs(b - baseRow[(c - 1) * 3 + 2])) / 3
                }
            }
            rowEnergy[y] = energy / (cols - 1)
        }
        return StitchEngine.FrameSignature(frameH, cols, rgb, rowEnergy)
    }

    @Test
    fun plainScroll_smallMediumLargeDeltas() {
        val world = makeRichWorld(8000)
        val f0 = buildFrame(world, scrollY = 0)
        for (delta in listOf(320, 880, 1560)) {
            val f1 = buildFrame(world, scrollY = delta)
            val outcome = StitchEngine.match(f0, f1, safeTop = 100, safeBottom = 2200)
            assertTrue("Expected match for delta=$delta, got $outcome", outcome is StitchEngine.MatchOutcome.Matched)
            val m = outcome as StitchEngine.MatchOutcome.Matched
            assertTrue("deltaY=${m.deltaY} expected ~$delta", abs(m.deltaY - delta) <= 1)
        }
    }

    @Test
    fun fixedTopHeader_excludedFromOverlap() {
        val world = makeRichWorld(8000)
        val headerH = (frameH * 0.16).toInt() // 384px
        val delta = 740
        val f0 = buildFrame(world, scrollY = 0, topBarH = headerH)
        val f1 = buildFrame(world, scrollY = delta, topBarH = headerH)

        val outcome = StitchEngine.match(f0, f1, safeTop = 100, safeBottom = 2200)
        assertTrue("Expected match, got $outcome", outcome is StitchEngine.MatchOutcome.Matched)
        val m = outcome as StitchEngine.MatchOutcome.Matched
        assertTrue("deltaY=${m.deltaY} expected ~$delta", abs(m.deltaY - delta) <= 1)
        assertTrue("cutY - deltaY (${m.cutY - m.deltaY}) must be >= headerH ($headerH)", m.cutY - m.deltaY >= headerH)
    }

    @Test
    fun fixedBottomBar_excludedAndCleanCut() {
        val world = makeRichWorld(8000)
        val bottomH = (frameH * 0.14).toInt() // 336px
        val delta = 650
        val safeBottom = 2250
        val f0 = buildFrame(world, scrollY = 0, bottomBarH = bottomH)
        val f1 = buildFrame(world, scrollY = delta, bottomBarH = bottomH)

        val outcome = StitchEngine.match(f0, f1, safeTop = 100, safeBottom = safeBottom)
        assertTrue("Expected match, got $outcome", outcome is StitchEngine.MatchOutcome.Matched)
        val m = outcome as StitchEngine.MatchOutcome.Matched
        assertTrue("deltaY=${m.deltaY} expected ~$delta", abs(m.deltaY - delta) <= 1)
        assertTrue("cutY (${m.cutY}) must be <= bottomBarTop (${frameH - bottomH})", m.cutY <= frameH - bottomH)
    }

    @Test
    fun headerAndFooterAndScrollbarAndFab_allHandled() {
        val world = makeRichWorld(8000)
        val headerH = 320
        val footerH = 260
        val delta = 720
        val f0 = buildFrame(world, scrollY = 0, topBarH = headerH, bottomBarH = footerH, scrollbar = true, fab = true)
        val f1 = buildFrame(world, scrollY = delta, topBarH = headerH, bottomBarH = footerH, scrollbar = true, fab = true)

        val outcome = StitchEngine.match(f0, f1, safeTop = 90, safeBottom = 2260)
        assertTrue("Expected match, got $outcome", outcome is StitchEngine.MatchOutcome.Matched)
        val m = outcome as StitchEngine.MatchOutcome.Matched
        assertTrue("deltaY=${m.deltaY} expected ~$delta", abs(m.deltaY - delta) <= 1)
        assertTrue("cutY=${m.cutY} should stay above FAB/footer", m.cutY <= frameH - footerH - 220 + 20)
    }

    @Test
    fun solidWhiteBottom_doesNotDropContent() {
        val world = makeRichWorld(4000)
        val whiteAt = 1600
        val delta = 420
        val f0 = buildFrame(world, scrollY = 0, whiteAfterWorldY = whiteAt)
        val f1 = buildFrame(world, scrollY = delta, whiteAfterWorldY = whiteAt)

        val outcome = StitchEngine.match(f0, f1, safeTop = 100, safeBottom = 2200)
        assertTrue("Expected match, got $outcome", outcome is StitchEngine.MatchOutcome.Matched)
        val m = outcome as StitchEngine.MatchOutcome.Matched
        assertTrue("deltaY=${m.deltaY} expected ~$delta", abs(m.deltaY - delta) <= 1)
    }

    @Test
    fun repetitiveChatBubbles_withDistinctTextMatchUniquely() {
        val worldH = 7000
        val world = Array(worldH) { y ->
            val msgIdx = y / 150
            val inMsg = y % 150
            val isLeft = msgIdx % 2 == 0
            val row = IntArray(cols * 3)
            for (c in 0 until cols) {
                var r = 236; var g = 238; var b = 242
                val bubbleStart = if (isLeft) 16 else 44
                val bubbleEnd = if (isLeft) 86 else 114
                if (inMsg in 16..132 && c in bubbleStart..bubbleEnd) {
                    r = if (isLeft) 255 else 185
                    g = if (isLeft) 255 else 240
                    b = if (isLeft) 255 else 195
                    // Distinct message text pattern per msgIdx
                    if (inMsg in 42..96 && c in (bubbleStart + 8)..(bubbleEnd - 10)) {
                        val pattern = ((c * 11 + msgIdx * 43 + inMsg * 5) % 9)
                        if (pattern < 3) {
                            r = 35 + (msgIdx * 19) % 40
                            g = 40
                            b = 50
                        }
                    }
                }
                if (inMsg in 20..52 && c in (if (isLeft) 4..12 else 116..124)) {
                    // Distinct avatar color per message
                    r = 40 + (msgIdx * 67) % 190
                    g = 50 + (msgIdx * 41) % 180
                    b = 60 + (msgIdx * 83) % 180
                }
                row[c * 3] = r
                row[c * 3 + 1] = g
                row[c * 3 + 2] = b
            }
            row
        }

        val delta = 600 // Exact multiple of 2*150 bubble period!
        val f0 = buildFrame(world, scrollY = 0)
        val f1 = buildFrame(world, scrollY = delta)
        val outcome = StitchEngine.match(f0, f1, safeTop = 100, safeBottom = 2200)
        assertTrue("Expected match on chat bubbles, got $outcome", outcome is StitchEngine.MatchOutcome.Matched)
        val m = outcome as StitchEngine.MatchOutcome.Matched
        assertTrue("deltaY=${m.deltaY} expected ~$delta", abs(m.deltaY - delta) <= 1)
    }

    @Test
    fun staticFrames_detectedAsStatic() {
        val world = makeRichWorld(4000)
        val f0 = buildFrame(world, scrollY = 200)
        val f1 = buildFrame(world, scrollY = 200)
        val outcome = StitchEngine.match(f0, f1, safeTop = 100, safeBottom = 2200)
        assertEquals(StitchEngine.MatchOutcome.Static, outcome)

        // 2px overscroll settle bounce (< MIN_SCROLL) should also classify as Static
        val fBounce = buildFrame(world, scrollY = 198)
        val bounceOutcome = StitchEngine.match(f0, fBounce, safeTop = 100, safeBottom = 2200)
        assertEquals(StitchEngine.MatchOutcome.Static, bounceOutcome)
    }

    @Test
    fun upwardScroll_detectedAsScrolledUp() {
        val world = makeRichWorld(4000)
        val f0 = buildFrame(world, scrollY = 600)
        val f1 = buildFrame(world, scrollY = 400) // scrolled UP by 200px
        val outcome = StitchEngine.match(f0, f1, safeTop = 100, safeBottom = 2200)
        assertEquals(StitchEngine.MatchOutcome.ScrolledUp, outcome)
    }

    @Test
    fun unrelatedOrHugeJump_detectedAsNoMatchMoved() {
        val world = makeRichWorld(8000)
        val f0 = buildFrame(world, scrollY = 0)
        val f1 = buildFrame(world, scrollY = 2300) // >95% jump, almost no overlap inside safe window
        val outcome = StitchEngine.match(f0, f1, safeTop = 100, safeBottom = 2200)
        assertEquals(StitchEngine.MatchOutcome.NoMatchMoved, outcome)
    }

    @Test
    fun dynamicBottomBarHeight_adaptsCleanly() {
        val world = makeRichWorld(8000)
        val delta = 580
        // Case A: bottom bar shrinks from 340 to 220 -> prev's cutY must stay above 340px bar
        val f0 = buildFrame(world, scrollY = 0, bottomBarH = 340)
        val f1 = buildFrame(world, scrollY = delta, bottomBarH = 220)
        val outcomeShrink = StitchEngine.match(f0, f1, safeTop = 100, safeBottom = 2250)
        assertTrue("Expected match when bottom bar shrank, got $outcomeShrink", outcomeShrink is StitchEngine.MatchOutcome.Matched)
        val mShrink = outcomeShrink as StitchEngine.MatchOutcome.Matched
        assertTrue("deltaY=${mShrink.deltaY} expected ~$delta", abs(mShrink.deltaY - delta) <= 1)
        assertTrue("cutY=${mShrink.cutY} must exclude taller bar in prev (${frameH - 340})", mShrink.cutY <= frameH - 340)

        // Case B: bottom bar grows from 220 to 340 -> prev's cutY excludes prev's 220px bar cleanly
        val f2 = buildFrame(world, scrollY = delta * 2, bottomBarH = 340)
        val outcomeGrow = StitchEngine.match(f1, f2, safeTop = 100, safeBottom = 2250)
        assertTrue("Expected match when bottom bar grew, got $outcomeGrow", outcomeGrow is StitchEngine.MatchOutcome.Matched)
        val mGrow = outcomeGrow as StitchEngine.MatchOutcome.Matched
        assertTrue("deltaY=${mGrow.deltaY} expected ~$delta", abs(mGrow.deltaY - delta) <= 1)
        assertTrue("cutY=${mGrow.cutY} must exclude bar in f1 (${frameH - 220})", mGrow.cutY <= frameH - 220)
    }

    @Test
    fun topDockedOverlay_excludedCleanlyWithoutCorruptingCut() {
        val world = makeRichWorld(8000)
        val delta = 520
        val topOverlayPx = 280 // Docked control bar + status bar
        val f0 = buildFrame(world, scrollY = 0)
        val f1 = buildFrame(world, scrollY = delta, topBarH = topOverlayPx)

        val outcome = StitchEngine.match(f0, f1, safeTop = topOverlayPx, safeBottom = 2320)
        assertTrue("Expected match with top-docked overlay, got $outcome", outcome is StitchEngine.MatchOutcome.Matched)
        val m = outcome as StitchEngine.MatchOutcome.Matched
        assertTrue("deltaY=${m.deltaY} expected ~$delta", abs(m.deltaY - delta) <= 1)
        assertTrue(
            "tailStartY=${m.cutY - m.deltaY} must remain below top overlay ($topOverlayPx)",
            m.cutY - m.deltaY >= topOverlayPx
        )
    }
}
