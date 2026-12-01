package com.tv.smartassist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryGuardTest {
    private val log = """
        --------- beginning of main
        1764558850.254   347   455 E gralloc4: Fallback ion_alloc_fd(6, 8486912, 0, 0, 0xaba18e9c) failed
        1764558850.254   347   455 E gralloc4: ion_alloc failed from client ( 6 )
        1764558850.254   347   455 E gralloc4: ionCache allocCachedBuffers fails
        1764558900.270   347   455 E gralloc4: ion_alloc failed from client ( 6 )
        1764558950.285   347   455 E gralloc4: ion_alloc failed from client ( 6 )
    """.trimIndent()

    @Test
    fun countsOnlyFailuresAfterTheLastCheck() {
        assertEquals(3, MemoryGuardLogic.countFailures(log, 0L))
        assertEquals(2, MemoryGuardLogic.countFailures(log, 1764558850L))
        assertEquals(0, MemoryGuardLogic.countFailures(log, 1764558950L))
        assertEquals(0, MemoryGuardLogic.countFailures("", 0L))
    }

    @Test
    fun actsAboveThresholdWithCooldown() {
        val now = 1_000_000_000L
        assertFalse(MemoryGuardLogic.shouldAct(MemoryGuardLogic.THRESHOLD - 1, 0L, now))
        assertTrue(MemoryGuardLogic.shouldAct(MemoryGuardLogic.THRESHOLD, 0L, now))
        assertFalse(MemoryGuardLogic.shouldAct(500, now - 60_000L, now))
        assertTrue(MemoryGuardLogic.shouldAct(500, now - MemoryGuardLogic.COOLDOWN_MS, now))
    }
}
