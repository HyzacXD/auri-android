package com.auri.camera.library

import com.auri.camera.aperture.ApertureParams
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.ColorAdjust
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.FrameStyle
import com.auri.camera.model.LeicaGlobalStyle
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.PaletteSelection
import com.auri.camera.model.RenderParams
import com.auri.camera.model.SceneTier
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonObject

@Serializable
enum class AssetSource {
    @SerialName("camera") CAMERA,
    @SerialName("imported") IMPORTED
}

/** Every field of [RenderParams] an edit can change. */
@Serializable(with = EditRecipeSerializer::class)
data class EditRecipe(
    val filterKey: String = "original",
    val filterStrength: Double = 1.0,
    val leicaStyle: LeicaGlobalStyle = LeicaGlobalStyle.OFF,
    val authenticLighting: Boolean = false,
    val sceneTier: SceneTier = SceneTier.DAYLIGHT,
    val isNightStack: Boolean = false,
    val exposureSec: Double = 1.0 / 120,
    val zoomRatio: Float = 1f,
    val lensAperture: Double = 1.8,
    val palette: PaletteSelection = PaletteSelection(),
    val adjust: ColorAdjust = ColorAdjust(),
    val exposureEV: Double = 0.0,
    /** The focus point is relative to the upright photo, not to the viewfinder it was tapped in. */
    val aperture: ApertureParams = ApertureParams(),
    val body: CaptureBody = CaptureBody.PHOTO_43,
    val frameStyle: FrameStyle = FrameStyle.NONE,
    val autoFrame: Boolean = false,
    val showLunaBadge: Boolean = false,
    val lunaBadgeText: String = "IRO.",
    val customDeviceName: String = "",
    val customSubtitle: String = "",
    val masterLensName: String = "SUMMILUX-M 1:1.4/35 ASPH.",
    val ultraHdr: Boolean = false
) {
    val renderParams: RenderParams
        get() = RenderParams(
            filterKey, filterStrength, leicaStyle, authenticLighting, sceneTier, isNightStack, exposureSec, zoomRatio, lensAperture,
            palette, adjust, exposureEV, aperture, body, frameStyle, autoFrame, showLunaBadge, lunaBadgeText, customDeviceName,
            customSubtitle, masterLensName, ultraHdr
        )

    companion object {
        fun of(p: RenderParams): EditRecipe {
            val focus = p.aperture.uprightFocus
            return EditRecipe(
                p.filterKey, p.filterStrength, p.leicaStyle, p.authenticLighting, p.sceneTier, p.isNightStack, p.exposureSec,
                p.zoomRatio, p.lensAperture, p.palette, p.adjust, p.exposureEV,
                p.aperture.copy(focusX = focus?.first, focusY = focus?.second, orientation = 0, metricDepth = null, depthZoom = 1.0),
                p.body, p.frameStyle, p.autoFrame, p.showLunaBadge, p.lunaBadgeText, p.customDeviceName, p.customSubtitle, p.masterLensName,
                p.ultraHdr
            )
        }
    }
}

/**
 * Reads a recipe field by field: one that is missing or that this version does not understand keeps its default, so that
 * photos saved by an older or newer version never disappear from the library.
 */
internal object EditRecipeSerializer : KSerializer<EditRecipe> {
    @Serializable
    @SerialName("EditRecipe")
    private class Fields(
        val filterKey: String? = null, val filterStrength: Double? = null, val leicaStyle: LeicaGlobalStyle? = null,
        val authenticLighting: Boolean? = null, val sceneTier: SceneTier? = null, val isNightStack: Boolean? = null,
        val exposureSec: Double? = null, val zoomRatio: Float? = null, val lensAperture: Double? = null,
        val palette: PaletteSelection? = null, val adjust: ColorAdjust? = null, val exposureEV: Double? = null,
        val aperture: ApertureParams? = null, val body: CaptureBody? = null, val frameStyle: FrameStyle? = null,
        val autoFrame: Boolean? = null, val showLunaBadge: Boolean? = null, val lunaBadgeText: String? = null,
        val customDeviceName: String? = null, val customSubtitle: String? = null, val masterLensName: String? = null,
        val ultraHdr: Boolean? = null
    )

    override val descriptor: SerialDescriptor = Fields.serializer().descriptor

    override fun serialize(encoder: Encoder, value: EditRecipe) = value.run {
        encoder.encodeSerializableValue(
            Fields.serializer(),
            Fields(
                filterKey, filterStrength, leicaStyle, authenticLighting, sceneTier, isNightStack, exposureSec, zoomRatio, lensAperture,
                palette, adjust, exposureEV, aperture, body, frameStyle, autoFrame, showLunaBadge, lunaBadgeText, customDeviceName,
                customSubtitle, masterLensName, ultraHdr
            )
        )
    }

    override fun deserialize(decoder: Decoder): EditRecipe {
        val json = (decoder as JsonDecoder).json
        val all = decoder.decodeJsonElement() as? JsonObject ?: return EditRecipe()
        val good = all.filter { (key, value) ->
            try {
                json.decodeFromJsonElement(Fields.serializer(), JsonObject(mapOf(key to value)))
                true
            } catch (_: IllegalArgumentException) {
                false
            }
        }
        val f = json.decodeFromJsonElement(Fields.serializer(), JsonObject(good))
        val d = EditRecipe()
        return EditRecipe(
            f.filterKey ?: d.filterKey, f.filterStrength ?: d.filterStrength, f.leicaStyle ?: d.leicaStyle,
            f.authenticLighting ?: d.authenticLighting, f.sceneTier ?: d.sceneTier, f.isNightStack ?: d.isNightStack,
            f.exposureSec ?: d.exposureSec, f.zoomRatio ?: d.zoomRatio, f.lensAperture ?: d.lensAperture, f.palette ?: d.palette,
            f.adjust ?: d.adjust, f.exposureEV ?: d.exposureEV, f.aperture ?: d.aperture, f.body ?: d.body, f.frameStyle ?: d.frameStyle,
            f.autoFrame ?: d.autoFrame, f.showLunaBadge ?: d.showLunaBadge, f.lunaBadgeText ?: d.lunaBadgeText,
            f.customDeviceName ?: d.customDeviceName, f.customSubtitle ?: d.customSubtitle, f.masterLensName ?: d.masterLensName,
            f.ultraHdr ?: d.ultraHdr
        )
    }
}

/** What frames and the info panel need of [ExifMetadata]. The complete EXIF block is in the master file. */
@Serializable
data class ExifSnapshot(
    val make: String? = null,
    val model: String? = null,
    val lensModel: String? = null,
    val focal35: Int? = null,
    val fNumber: Double? = null,
    val exposureTime: Double? = null,
    val iso: Int? = null,
    val dateTime: String? = null,
    val locationTag: String? = null
) {
    fun metadata(rawProperties: Map<String, String> = emptyMap()) = ExifMetadata(
        rawProperties = rawProperties, make = make, model = model, lensModel = lensModel, focal35 = focal35, fNumber = fNumber,
        exposureTime = exposureTime, iso = iso, dateTime = dateTime, locationTag = locationTag
    )

    companion object {
        fun of(e: ExifMetadata, createdAt: Long) = ExifSnapshot(
            e.make, e.model, e.lensModel, e.focal35, e.fNumber, e.exposureTime, e.iso,
            e.dateTime ?: ExifMetadata.formatExifDate(createdAt), e.locationTag
        )
    }
}

/** One photo of the library. Times are milliseconds since 1970. */
@Serializable
data class AuriAsset(
    val id: String,
    val createdAt: Long,
    val source: AssetSource,
    val captureMode: CaptureMode,
    val normalAlgo: NormalAlgo,
    val pixelWidth: Int,
    val pixelHeight: Int,
    val masterFileName: String,
    val rawDngFileName: String? = null,
    val thumbFileName: String,
    val fileSizeBytes: Long,
    val isFavorite: Boolean,
    val exif: ExifSnapshot,
    val recipe: EditRecipe,
    val initialRecipe: EditRecipe,
    /** Changes whenever the thumbnail does. */
    val editedAt: Long? = null
) {
    val hasDng: Boolean get() = rawDngFileName != null
    val isRawDeveloped: Boolean get() = captureMode == CaptureMode.HQ_RAW || normalAlgo != NormalAlgo.HARDWARE_ISP
}

internal val LibraryJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}
