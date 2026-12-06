package com.rawr.camera.night

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NightPlannerTest {
    @Test fun npfForTheOneX() {
        assertEquals(17.6, NightPlanner.ASTRO_NPF_S, 0.1)
    }

    @Test fun darkSkyIsAstroWithFifteenSecondFrames() {
        // Viewfinder at its 1/5 s cap and ISO 6400: EV100 about -3.
        val shot = NightPlanner.plan(NightPlan.Auto, 0, 1.63, 0.2, 6400)
        assertEquals(NightPlan.Astro, shot.plan)
        assertEquals(15.0, shot.frameShutterS, 0.0)
        assertEquals(16, shot.frames)  // 4 min
        assertTrue(shot.iso in 800..3200)
    }

    @Test fun cityNightIsLowLightAtLowIso() {
        // 1/10 s at ISO 800: EV100 about +2.
        val shot = NightPlanner.plan(NightPlan.Auto, 0, 1.63, 0.1, 800)
        assertEquals(NightPlan.LowLight, shot.plan)
        assertTrue(shot.iso <= 100)
        assertEquals(1.0, shot.frameShutterS, 0.0)  // 80 / 1 s → ISO 80
        assertEquals(NightPlanner.LOW_LIGHT_AUTO_FRAMES, shot.frames)
    }

    @Test fun timeChoiceSetsTheFrameCountWithinLimits() {
        val six = NightPlanner.plan(NightPlan.Astro, 360, 1.63, 0.2, 6400)
        assertEquals(24, six.frames)
        val short = NightPlanner.plan(NightPlan.Astro, 30, 1.63, 0.2, 6400)
        assertEquals(NightPlanner.MIN_FRAMES, short.frames)
    }

    @Test fun labels() {
        assertEquals("15\"", NightPlanner.shutterLabel(15.0))
        assertEquals("1/4", NightPlanner.shutterLabel(0.25))
        assertEquals("4:00", NightPlanner.durationLabel(240.0))
    }

    @Test fun readoutLabelsParse() {
        assertEquals(1.0 / 30, NightPlanner.parseShutterLabel("1/30")!!, 1e-9)
        assertEquals(1.0 / 33000, NightPlanner.parseShutterLabel("1/33k")!!, 1e-12)
        assertEquals(0.8, NightPlanner.parseShutterLabel("0.8s")!!, 1e-9)
        assertEquals(15.0, NightPlanner.parseShutterLabel("15s")!!, 1e-9)
        assertEquals(null, NightPlanner.parseShutterLabel("180°"))
    }

    @Test fun shortTotalsReadInSeconds() {
        assertEquals("1.7 s", NightPlanner.durationLabel(1.7))
    }
}
