package com.code2hack.eyeprojector.directrg

import org.junit.Assert.*
import org.junit.Test

class PanelFixturePixelsTest {
    private val magenta = 0xffe628dc.toInt()
    private val cyan = 0xff18dada.toInt()
    private val gray = 0xffdedede.toInt()
    private val white = -1

    private fun sample(phase: PanelFixturePhase, barColor: Int, left: Int, cursor: Int = 0, background: Int = gray) =
        panelFixturePixels(200, 150, phase) { x, y ->
            when {
                x in cursor until cursor + 4 && y in 72..75 -> white
                x in left until left + 32 -> barColor
                else -> background
            }
        }

    @Test fun matchingPhaseMustShowWideBrightBarMovingAcrossTheVideo() {
        val first = sample(PanelFixturePhase.BASELINE, magenta, 28)
        assertTrue(first.movedTo(sample(PanelFixturePhase.BASELINE, magenta, 80)))
        assertFalse(first.movedTo(sample(PanelFixturePhase.BASELINE, magenta, 28, cursor = 140)))
        assertFalse(first.movedTo(sample(PanelFixturePhase.BASELINE, magenta, 30)))
        val darkFirst = sample(PanelFixturePhase.BASELINE, magenta, 28, background = 0)
        assertFalse(darkFirst.movedTo(sample(PanelFixturePhase.BASELINE, magenta, 80, background = 0)))
    }

    @Test fun restoredPhaseRejectsMovingBaselineAndGrayGridOrCursor() {
        val restored = PanelFixturePhase.RESTORED
        assertFalse(sample(restored, magenta, 28).hasMarker)
        assertFalse(sample(restored, gray, 80, cursor = 100).hasMarker)
        assertTrue(sample(restored, cyan, 28).movedTo(sample(restored, cyan, 80)))
    }

    @Test fun scatteredColorIsNotAValidBar() {
        val scattered = panelFixturePixels(200, 150, PanelFixturePhase.RESTORED) { x, _ ->
            if (x % 6 == 0) cyan else gray
        }
        assertFalse(scattered.hasMarker)
    }
}
