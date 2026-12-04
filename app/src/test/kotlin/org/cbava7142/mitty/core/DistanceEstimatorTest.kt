package org.cbava7142.mitty.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DistanceEstimatorTest {
    @Test
    fun estimatesDistanceUsingLogDistanceModel() {
        assertEquals(1.0, DistanceEstimator.meters(-59), 0.0001)
        assertEquals(10.0, DistanceEstimator.meters(-79), 0.0001)
        assertTrue(DistanceEstimator.meters(-45) < DistanceEstimator.meters(-75))
    }

    @Test
    fun invalidRssiOrExponentDoesNotProduceInvalidDistance() {
        assertEquals(0.0, DistanceEstimator.meters(0), 0.0)
        assertEquals(0.0, DistanceEstimator.meters(-60, pathLossExponent = 0.0), 0.0)
    }
}
