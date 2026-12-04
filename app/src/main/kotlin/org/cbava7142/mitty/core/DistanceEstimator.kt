package org.cbava7142.mitty.core

import kotlin.math.pow

object DistanceEstimator {
    fun meters(rssi: Int, txPower: Int = -59, pathLossExponent: Double = 2.0): Double {
        if (rssi >= 0 || !pathLossExponent.isFinite() || pathLossExponent <= 0.0) return 0.0
        return 10.0.pow((txPower - rssi) / (10.0 * pathLossExponent))
    }
}
