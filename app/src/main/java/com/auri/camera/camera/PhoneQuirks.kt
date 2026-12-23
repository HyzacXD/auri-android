package com.auri.camera.camera

import android.os.Build

/**
 * Where the cameras of a brand are known to promise more than they keep for other companies' apps. Everything else is
 * decided by what a camera reports, not by its name.
 */
data class PhoneQuirks(
    /** Search for cameras that are not listed, and open them directly. */
    val hiddenCameras: Boolean = true,
    /** Listed cameras with this number or a higher one belong to the maker's own app. */
    val firstReservedId: Int = Int.MAX_VALUE,
    /** Leave noise, sharpness, tone and zero shutter lag of single photos to the camera: forcing them can fail or hang. */
    val ownProcessing: Boolean = false,
    val maxJpegQuality: Int = 100,
    /** A session may start and never deliver a picture. */
    val mayStayBlack: Boolean = false,
    /** The last camera needs a while to close before the next one opens. */
    val busyRetries: Int = 2,
    /** The flash ignores a photo's request while the torch works, so the torch lights the photo. Seen on a Galaxy S23 FE. */
    val torchAsFlash: Boolean = false
) {
    companion object {
        private val SAMSUNG = PhoneQuirks(hiddenCameras = false, firstReservedId = 20, ownProcessing = true, maxJpegQuality = 96, mayStayBlack = true, torchAsFlash = true)

        fun of(manufacturer: String, brand: String): PhoneQuirks {
            val names = setOf(manufacturer.lowercase(), brand.lowercase())
            return when {
                "samsung" in names -> SAMSUNG
                names.any { it in setOf("oppo", "oneplus", "realme", "oplus") } -> SAMSUNG.copy(busyRetries = 4, torchAsFlash = false)
                else -> PhoneQuirks()
            }
        }

        @Volatile
        var current = of(Build.MANUFACTURER.orEmpty(), Build.BRAND.orEmpty())
            internal set
    }
}
