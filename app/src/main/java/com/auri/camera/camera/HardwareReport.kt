package com.auri.camera.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import com.auri.camera.aperture.ApertureEngine
import com.auri.camera.ml.npu.Npu
import com.auri.camera.model.AppSettings
import com.auri.camera.model.ExifMetadata
import java.util.Locale

internal object HardwareReport {
    fun summary(
        context: Context, s: CameraStatus, lenses: LensSet, route: LensRoute?, t: CameraTraits?, focus: FocusUi, settings: AppSettings, fullRes: String
    ): String = buildString {
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
        appendLine("Auri Android: v$version")
        appendLine("Device: ${ExifMetadata.readableHardwareModel()}")
        appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("Lenses: " + (lenses.back + listOfNotNull(lenses.front)).joinToString(" · ") { "${it.kind.rawValue} ${it.focalMM}mm (id ${it.camera.id})" })
        appendLine("Active Lens: ${s.lensTag} · AF: ${if (focus.isLocked) "AE/AF LOCK" else "AF-C Continuous"}")
        if (t != null) {
            val i = t.info
            val via = if (route != null && route.zoomAtNative != 1.0) " (through logical id)" else ""
            appendLine(String.format(Locale.US, "Sensor: id %s%s · f/%.1f · ISO %.0f–%.0f", i.id, via, i.aperture, i.limits.minIso, i.limits.maxIso))
            appendLine("Max Photo Resolution: ${t.fullRes.firstOrNull { !it.isGuess }?.size ?: t.jpegSize} (~${s.maxPhotoMP}MP)")
            appendLine("Full resolution: $fullRes")
            appendLine("RAW DNG: ${if (i.hasRaw) "Yes" else "No"} · Manual exposure: ${if (i.hasManualSensor) "Yes" else "No"} · OIS: ${if (i.hasOis) "Yes" else "No"}")
        }
        s.problem?.let { appendLine("Problem: $it") }
        appendLine(Npu.report(context))
        appendLine("Virtual Aperture: ${ApertureEngine.shared.diagnostics}")
        append("Normal Capture Engine: ${settings.normalAlgo.value.label}")
    }

    /** The maker's own settings that may have to do with the full resolution. */
    fun makersKeys(t: CameraTraits): String = "Maker's keys of camera ${t.id}: " +
        (t.chars.keys.map { it.name } + t.requestKeys + t.sessionKeys).distinct().filter { !it.startsWith("android.") && VENDOR.containsMatchIn(it) }
            .joinToString(" ").ifEmpty { "none" }

    /** The largest pictures the camera lists, with those of the full-resolution mode, if it has one. */
    fun sizes(t: CameraTraits): List<String> {
        val c = t.chars
        fun large(map: StreamConfigurationMap?) = map?.let { m ->
            FORMATS.mapNotNull { (name, format) ->
                listOfNotNull(m.getOutputSizes(format), m.getHighResolutionOutputSizes(format)).flatMap { it.asList() }
                    .maxByOrNull { it.width.toLong() * it.height }?.let { "$name $it" }
            }.joinToString(" · ")
        }?.ifEmpty { null } ?: "none"
        return listOfNotNull(
            "Sensor of camera ${t.id}: ${c[CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE]}",
            "Largest listed: ${large(c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP])}",
            if (Build.VERSION.SDK_INT >= 31) "In full-resolution mode: ${large(c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION])}" else null
        )
    }

    /** What the maker says about the sensor, where it is a number. */
    fun makersValues(t: CameraTraits): List<String> = t.chars.keys.map { it.name }.filter { !it.startsWith("android.") && VENDOR.containsMatchIn(it) }
        .mapNotNull { name ->
            val value = FullRes.vendor(t.chars, name, IntArray::class.java)?.asList() ?: FullRes.vendor(t.chars, name, ByteArray::class.java)?.asList()
                ?: FullRes.vendor(t.chars, name, FloatArray::class.java)?.asList()
            value?.let { "$name = ${it.take(12).joinToString(" ")}${if (it.size > 12) " ... (${it.size})" else ""}" }
        }

    fun cameras(manager: CameraManager): String = buildString {
        appendLine("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · ${Build.HARDWARE}")
        for ((id, t) in CameraTraits.probe(manager)) {
            val i = t.info
            val c = t.chars
            appendLine()
            appendLine("Camera $id${if (i.listed) "" else " (hidden)"} · ${if (i.front) "front" else "back"} · ${i.focal35} mm · f/${i.aperture}")
            appendLine("  level ${c[CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL]} · capabilities ${t.capabilities.sorted()} · members ${i.physicalIds}")
            appendLine("  sensor ${i.sensorOrientation}° · active ${t.activeArray.flattenToString()} · CFA ${c[CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT]}")
            appendLine("  ISO ${i.limits.minIso}–${i.limits.maxIso} · exposure ${i.limits.minSec}–${i.limits.maxSec} s · zoom ${i.zoom}")
            appendLine("  nearest focus ${i.nearestFocus} dpt · OIS ${i.hasOis} · flash ${t.hasFlash} · fps ${t.fpsRange}")
            appendLine("  AF ${t.afModes.sorted()} · AWB ${t.awbModes.sorted()} · NR ${t.noiseModes.sorted()} · edge ${t.edgeModes.sorted()} · tone ${t.toneModes.sorted()}")
            val map = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            for ((name, format) in FORMATS) map?.getOutputSizes(format)?.let { appendLine("  $name ${it.take(6).joinToString(" ")}") }
            map?.getOutputSizes(SurfaceTexture::class.java)?.let { appendLine("  viewfinder ${it.take(6).joinToString(" ")}") }
            appendLine("  full resolution " + t.fullRes.joinToString(" · ") { "${it.way} ${it.size}${if (it.isGuess) " (not listed)" else ""}" }.ifEmpty { "none" })
            for (line in sizes(t) + makersValues(t)) appendLine("  $line")
            appendLine("  " + makersKeys(t))
            if (Build.VERSION.SDK_INT >= 29) c[CameraCharacteristics.SCALER_MANDATORY_STREAM_COMBINATIONS]?.let { appendLine("  ${it.size} guaranteed stream combinations") }
            appendLine("  request keys: " + c.availableCaptureRequestKeys.joinToString(" ") { it.name.removePrefix("android.") })
        }
    }

    /** Names that hint at ways to the full resolution. */
    private val VENDOR = Regex("remosaic|qcfa|quad|pixel|resolution|streamConfig", RegexOption.IGNORE_CASE)
    private val FORMATS = listOf("JPEG" to ImageFormat.JPEG, "RAW16" to ImageFormat.RAW_SENSOR, "RAW10" to ImageFormat.RAW10, "YUV" to ImageFormat.YUV_420_888)
}
