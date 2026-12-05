package dev.pridgey.beddery

import dev.pridgey.beddery.system.TentPosture
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TentPostureTest {
    @Test
    fun aFrameTentIsATent() {
        // Read from a Xiaomi fold standing as an A-frame, hinge on top, 54 degrees open.
        assertTrue(TentPosture.isTent(54f, -0.25f, -8.53f, -4.44f))
    }

    @Test
    fun laptopFoldWithTheSensorHalfFlatIsNot() {
        // One half lying flat, inner screen facing up.
        assertFalse(TentPosture.isTent(100f, 0f, 0.3f, 9.8f))
    }

    @Test
    fun flatOrClosedIsNot() {
        assertFalse(TentPosture.isTent(178f, 0f, -6.9f, -6.9f))
        assertFalse(TentPosture.isTent(3f, 0f, -9.8f, -0.2f))
    }

    @Test
    fun lopsidedFoldIsNot() {
        // 54 degrees open, but the sensor half lies nearly flat face down: not an even tent.
        assertFalse(TentPosture.isTent(54f, 0f, -1.5f, -9.7f))
    }

    @Test
    fun movingIsNot() {
        assertFalse(TentPosture.isTent(54f, 0f, -3f, -1.5f))
    }
}
