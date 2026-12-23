package com.auri.camera.longexp

import com.auri.camera.multiframe.AlignmentScore

/**
 * Decides whether a frame of a long exposure may be added, from how many edges of the first one it still shows in place.
 * Water, traffic and crowds hide some all the time, so each frame is compared with those before it.
 */
internal class FrameFit {
    private var usual = Float.NaN

    fun accepts(score: AlignmentScore) = accepts(if (score.edges >= 0.03f) score.edgeInliers else score.inliers)

    fun accepts(agreement: Float): Boolean {
        // A hand barely moves until the second frame, so that one shows how much the scene itself moves
        val ok = usual.isNaN() || agreement >= usual * LEAST
        if (ok) usual = if (usual.isNaN()) agreement else usual + (agreement - usual) * 0.2f
        return ok
    }

    private companion object {
        /** A bus may cover almost half of the picture. */
        const val LEAST = 0.55f
    }
}
