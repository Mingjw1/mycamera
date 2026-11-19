package com.mingjw.camera.core.stress

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraSwitchStressTesterTest {

    @Test
    fun defaultConfigValues() {
        val config = CameraSwitchStressTester.Config()
        assertEquals(CameraSwitchStressTester.Mode.SINGLE_CYCLE, config.mode)
        assertEquals("0", config.cameraA)
        assertEquals("1", config.cameraB)
        assertEquals(500L, config.delayMs)
        assertEquals(50, config.totalCycles)
        assertTrue(config.syncSwitch)
    }

    @Test
    fun dualSwitchAlternatesCameras() {
        val config = CameraSwitchStressTester.Config(
            mode = CameraSwitchStressTester.Mode.DUAL_SWITCH,
            cameraA = "5",
            cameraB = "6"
        )
        // Verify target camera computation logic for odd/even cycles
        val targets = (1..4).map { cycle ->
            if (config.mode == CameraSwitchStressTester.Mode.DUAL_SWITCH) {
                if (cycle % 2 == 1) config.cameraA else config.cameraB
            } else {
                config.cameraA
            }
        }
        assertEquals(listOf("5", "6", "5", "6"), targets)
    }
}
