package ai.solarity.statusline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StripLayoutTest {
    private fun fit(
        obstacles: List<Span> = emptyList(), left: Int = 72, right: Int = 82,
        bar: Int = 28, shift: Int = 0, slot: Int = 30, gap: Int = 4
    ) = StripLayout.plan(384, bar, left, right, obstacles, slot, gap, 14, shift)

    @Test fun groupStartsAtTheDisplayCenterWithoutACamera() {
        assertEquals(listOf(Span(192, 222), Span(226, 256), Span(260, 290)), fit()!!.slots)
        assertEquals(7, fit()!!.top)
    }

    @Test fun allReadingsSitTogetherRightOfACenteredCamera() {
        val hole = listOf(Span(175, 209))
        assertEquals(listOf(Span(209, 239), Span(243, 273), Span(277, 307)), fit(hole, right = 70)!!.slots)
        // No room on the right means no row. A reading never moves to the left of the camera.
        assertNull(fit(hole, right = 82))
        assertNull(fit(hole, left = 0, right = 82))
    }

    // Regression: on a 1080 px display with a centered camera, C was drawn left of the camera
    // in the notification area while G and R were on its right.
    @Test fun centeredCameraPhoneKeepsCGAndRRightOfTheCamera() {
        val cfg = Config()
        val density = 2.8125f
        val left = (cfg.left * density).toInt()
        val right = (cfg.right * density).toInt()
        val camera = Span(514 - 14, 566 + 14)
        val stacked = StripLayout.plan(1080, 96, left, right, listOf(camera), 50, 6, 48, 0)!!
        assertEquals(listOf(Span(580, 630), Span(636, 686), Span(692, 742)), stacked.slots)
        assertTrue(stacked.slots.all { it.start >= camera.end })
        assertTrue(stacked.slots.last().end <= 1080 - right)
        // The 1-line form is too wide for that span. It must be refused, never split.
        assertNull(StripLayout.plan(1080, 96, left, right, listOf(camera), 68, 6, 26, 0))
    }

    @Test fun privacyAndCutoutEnvelopesCanOverlapOrExtendPastScreen() {
        val mask = listOf(Span(239, 400), Span(172, 195), Span(181, 213))
        assertNull(fit(mask))
        assertTrue(fit(mask.drop(1), slot = 26)!!.slots.first().start >= 213)
        assertNull(fit(listOf(Span(-5, 501))))
        assertNull(fit(left = 250, right = 150))
    }

    @Test fun tinyBlockerCannotCollapseRequestedGap() {
        val p = fit(listOf(Span(191, 192)), gap = 10)!!
        assertTrue(p.slots[2].start - p.slots[1].end >= 10)
    }

    @Test fun rejectsInvisibleBarClippedInkAndShiftedWindows() {
        assertNull(fit(bar = 0))
        assertNull(fit(bar = 13))
        assertNull(fit(shift = 8))
        assertNull(fit(shift = -8))
        val p = fit(shift = 7)!!
        assertTrue(p.matches(p.left, p.top, p.width, p.height, 28))
        assertFalse(p.matches(p.left, p.top + 1, p.width, p.height, 28))
        assertFalse(p.matches(p.left + 1, p.top, p.width, p.height, 28))
        assertFalse(p.matches(p.left, p.top, p.width, p.height, 27))
        assertFalse(p.matches(p.left, p.top, p.width - 1, p.height, 28))
    }

    @Test fun noPlanCanOverlapTheCutoutSplitTheGroupOrLeaveTheRightHalf() {
        for (camera in 0..384 step 3) for (slot in 20..34 step 2) {
            val mask = Span(camera - 15, camera + 15)
            val plan = fit(listOf(mask), slot = slot) ?: continue
            assertEquals(3, plan.slots.size)
            for (s in plan.slots) {
                assertEquals(slot, s.width)
                assertTrue(s.start >= 192 && s.end <= 302)
                assertTrue(s.end <= mask.start || s.start >= mask.end)
            }
            assertTrue(plan.slots.all { it.start >= mask.end } || plan.slots.all { it.end <= mask.start })
            if (mask.start <= 192 && mask.end > 192) assertTrue(plan.slots.first().start >= mask.end)
            assertTrue(plan.slots.zipWithNext().all { (a, b) -> b.start - a.end == 4 })
        }
    }

    @Test fun the2LineBlockIsOneSlotRightOfTheCamera() {
        val camera = Span(500, 580)
        val block = StripLayout.plan(1080, 96, 100, 120, listOf(camera), 150, 6, 80, 0, count = 1)!!
        assertEquals(listOf(Span(580, 730)), block.slots)
        // Too wide for the span right of the camera: refused, never moved left of it.
        assertNull(StripLayout.plan(1080, 96, 100, 120, listOf(camera), 400, 6, 80, 0, count = 1))
    }
}
