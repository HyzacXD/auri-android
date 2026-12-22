package com.auri.camera.frame

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.auri.camera.model.BundledMedia
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.FrameStyle
import java.util.Locale
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Corner badge and the 23 frames (`FrameRenderer.swift`), drawn at the full resolution of the photo.
 *
 * Fonts: LG1056 is bundled. Where iOS uses San Francisco, SF Mono and New York, this uses the system sans (Roboto),
 * monospace and serif. Letters therefore differ in width, but lines keep the iOS height and baseline, see [SYSTEM_ASCENT].
 */
class FrameRenderer internal constructor(private val media: (String) -> Bitmap?, private val leica: Typeface?) {

    private val images = HashMap<String, Bitmap?>()

    private fun image(name: String): Bitmap? = synchronized(images) { images.getOrPut(name) { media(name) } }

    // MARK: - Corner badge

    /** Draws into [photo] when it is mutable, otherwise into a copy. */
    fun drawLunaCornerBadge(photo: Bitmap, text: String): Bitmap {
        val out = if (photo.isMutable) photo else photo.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val base = min(out.width, out.height).toFloat()
        val size = max(13f, base * 0.020f)
        val pad = max(14f, base * 0.026f)
        val shadow = TextShadow(size * 0.28f, 1f)

        val clean = text.ifEmpty { "IRO." }
        val dot = clean.indexOf('.')
        val runs = if (dot >= 0) {
            listOfNotNull(
                Run(clean.substring(0, dot), Style(size, 600, white(0.90f), size * 0.08f, Face.LEICA, shadow)),
                Run(".", Style(size, 900, LEICA_RED, 0f, Face.SANS, shadow)),
                clean.substring(dot + 1).takeIf { it.isNotEmpty() }
                    ?.let { Run(it, Style(size * 0.78f, 400, white(0.80f), size * 0.05f, Face.LEICA, shadow)) }
            )
        } else {
            listOf(Run(clean, Style(size, 600, white(0.90f), 0f, Face.LEICA, shadow)))
        }
        drawRuns(c, runs, pad, pad)
        return out
    }

    // MARK: - Frames

    /** Returns a new bitmap, or [photo] itself for [FrameStyle.NONE]. [photo] stays untouched. */
    fun applyFrame(
        photo: Bitmap,
        style: FrameStyle,
        exif: ExifMetadata,
        customDeviceName: String = "",
        customSubtitle: String = "",
        masterLensName: String = "SUMMILUX-M 1:1.4/35 ASPH.",
        /** Told where the photo itself lies in the result. */
        onPlaced: (Rect) -> Unit = {}
    ): Bitmap {
        val pw = photo.width.toFloat()
        val ph = photo.height.toFloat()
        val short = min(pw, max(min(pw, ph), max(pw, ph) * 0.42f))
        val u = short / 1080f
        // Only narrow vertical panoramas limit the base size, so 3:4 and 4:3 twins get the same proportions
        val base = if (pw < ph * 0.60f) min(max(pw, ph), pw * 1.45f) else max(pw, ph)
        val dev = customDeviceName.trim().ifEmpty { exif.deviceLabel }
        val note = customSubtitle.trim()
        val spec = "${exif.focalString}  ${exif.apertureString}  ${exif.shutterString}  ${exif.isoString}"
        val date = exif.dateLabel
        val f = Job(photo, pw, ph, u, base, dev, note, spec, date, exif, onPlaced)

        return when (style) {
            FrameStyle.NONE -> photo
            FrameStyle.LEICA_CLASSIC_WHITE -> f.leicaStrip(dark = false, frosted = false)
            FrameStyle.LEICA_FILM_DARK -> f.leicaStrip(dark = true, frosted = false)
            FrameStyle.LEICA_BLUR_LIGHT -> f.leicaStrip(dark = false, frosted = true)
            FrameStyle.LEICA_BLUR_DARK -> f.leicaStrip(dark = true, frosted = true)
            FrameStyle.LEICA_LIMITED -> f.galleryMat()
            FrameStyle.LEICA_EXIF_GRID -> f.editorialBar()
            FrameStyle.LEICA_VERTICAL_SIDE -> f.sideBorder()
            FrameStyle.LEICA_MASTER_LENS -> f.masterLens(masterLensName)
            FrameStyle.LEICA_TOP_CENTER -> f.topCenter()
            FrameStyle.LEICA_GOLD_EDITION -> f.noirGold()
            FrameStyle.LEICA_LIVE_MOMENT -> f.viewfinder()
            FrameStyle.HASSELBLAD_CLASSIC -> f.hasselbladClassic()
            FrameStyle.XPAN_GALLERY_MAT -> f.xpanMat()
            FrameStyle.HASSELBLAD_STRIP -> f.hasselbladStrip()
            FrameStyle.HASSELBLAD_IN_IMAGE -> f.hasselbladInImage()
            FrameStyle.HASSELBLAD_LOGO_ONLY -> f.hasselbladLogo()
            FrameStyle.AMBIENT_COLOR_BLUR -> f.ambientBlur()
            FrameStyle.FILM_35MM_SPROCKET -> f.filmStrip()
            FrameStyle.FILM_TEXTURED_PAPER -> f.paperMat()
            FrameStyle.FILM_FROSTED_GOLD -> f.frostedBronze()
            FrameStyle.POLAROID_WHITE -> f.instantPrint(dark = false)
            FrameStyle.POLAROID_BLACK -> f.instantPrint(dark = true)
            FrameStyle.MINIMAL_STAMP -> f.minimalStamp()
        }
    }

    private inner class Job(
        val photo: Bitmap, val pw: Float, val ph: Float, val u: Float, val base: Float,
        val dev: String, val note: String, val spec: String, val date: String, val exif: ExifMetadata,
        val onPlaced: (Rect) -> Unit
    ) {
        private fun canvas(w: Float, h: Float, background: Int?, draw: Canvas.(Float, Float) -> Unit): Bitmap {
            val out = Bitmap.createBitmap(w.toInt(), h.toInt(), Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            if (background != null) c.drawColor(background)
            c.draw(w, h)
            return out
        }

        private fun Canvas.photo(x: Float, y: Float) {
            drawBitmap(photo, x, y, null)
            onPlaced(Rect(x.toInt(), y.toInt(), x.toInt() + photo.width, y.toInt() + photo.height))
        }

        /** Exact leica/1 strip: 144 units high, 48 margin, 64 badge, 24 gaps around a hairline. */
        fun leicaStrip(dark: Boolean, frosted: Boolean): Bitmap {
            val strip = round(144f * u)
            val pad = round(48f * u)
            val primary = if (dark) gray(0.95f) else gray(0.08f)
            val secondary = if (dark) gray(0.60f) else gray(0.48f)
            val divider = if (dark) gray(0.30f) else gray(0.82f)
            val plain = if (dark) rgb(0.047f, 0.047f, 0.052f) else Color.WHITE
            return canvas(pw, ph + strip, if (frosted) null else plain) { w, h ->
                if (frosted) {
                    ambient(this, photo, w, h, dark)
                    fill(this, 0f, ph, pw, h, if (dark) black(0.58f) else white(0.76f))
                }
                photo(0f, 0f)
                val mid = ph + strip * 0.50f
                val modelSize = 28f * u
                text(this, dev, pad, mid - modelSize - 2f * u, Style(modelSize, 600, primary, 0.5f * u, Face.LEICA))
                text(this, date, pad, mid + 6f * u, Style(18f * u, 400, secondary, 0.4f * u, Face.LEICA))

                val specStyle = Style(23f * u, 600, primary, 0.4f * u, Face.LEICA)
                val specW = width(spec, specStyle)
                var blockW = specW
                if (note.isNotEmpty()) {
                    val noteStyle = Style(17.5f * u, 400, secondary, 0.3f * u, Face.LEICA)
                    val noteW = width(note, noteStyle)
                    blockW = max(specW, noteW)
                    text(this, spec, pw - pad - specW, mid - height(specStyle) - 2f * u, specStyle)
                    text(this, note, pw - pad - noteW, mid + 5f * u, noteStyle)
                } else {
                    text(this, spec, pw - pad - specW, mid - height(specStyle) / 2, specStyle)
                }
                val gap = 24f * u
                val x = pw - pad - blockW - gap
                drawLine(x, mid - 32f * u, x, mid + 32f * u, stroke(divider, max(1.2f, 2f * u)))
                badge(this, x - gap - 32f * u, mid, 32f * u)
            }
        }

        fun galleryMat(): Bitmap {
            val side = round(80f * u)
            val top = round(80f * u)
            val bottom = round(250f * u)
            return canvas(pw + side * 2, ph + top + bottom, Color.WHITE) { w, _ ->
                photo(side, top)
                right(this, dev, w - side, top - 36f * u, Style(24f * u, 500, gray(0.14f), 0.8f * u, Face.LEICA))
                val r = 36f * u
                val cy = top + ph + 62f * u + r
                badge(this, w / 2, cy, r)
                val y = cy + r + 22f * u
                center(this, spec, w / 2, y, Style(22f * u, 600, gray(0.10f), 0.6f * u, Face.LEICA))
                val sub = if (note.isEmpty()) date else "$note   ·   $date"
                center(this, sub, w / 2, y + 34f * u, Style(18f * u, 400, gray(0.48f), 0.4f * u, Face.LEICA))
            }
        }

        fun editorialBar(): Bitmap {
            val top = round(156f * u)
            val bottom = round(184f * u)
            val pad = round(72f * u)
            return canvas(pw, ph + top + bottom, Color.WHITE) { _, _ ->
                photo(0f, top)
                text(this, dev, pad, top - 58f * u, Style(26f * u, 600, gray(0.08f), 0.8f * u, Face.LEICA))
                right(this, date, pw - pad, top - 52f * u, Style(19f * u, 400, gray(0.48f), 0.4f * u, Face.LEICA))
                val mid = top + ph + bottom * 0.50f
                val r = 36f * u
                badge(this, pad + r, mid, r)
                val x = pad + r * 2 + 38f * u
                text(this, exif.focalString, x, mid - 30f * u, Style(24f * u, 600, gray(0.08f), 0.6f * u, Face.LEICA))
                val label = Style(19f * u * 0.88f, 400, gray(0.54f), 0f, Face.LEICA)
                val value = Style(19f * u, 600, gray(0.12f), 0f, Face.LEICA)
                val stop = String.format(Locale.US, "%.1f", exif.fNumber ?: 1.8)
                drawRuns(
                    this,
                    listOf(
                        Run("F ", label), Run("$stop    ", value),
                        Run("S ", label), Run("${exif.shutterString.replace("s", "")}    ", value),
                        Run("ISO ", label), Run("${exif.iso ?: 100}", value)
                    ),
                    x, mid + 4f * u
                )
                if (note.isNotEmpty()) {
                    right(this, note, pw - pad, mid - 10f * u, Style(18f * u, 400, gray(0.48f), 0f, Face.LEICA))
                }
            }
        }

        fun sideBorder(): Bitmap {
            val side = round(136f * u)
            return canvas(pw + side, ph, Color.WHITE) { _, _ ->
                photo(0f, 0f)
                val x = pw + side * 0.50f
                badge(this, x, 78f * u, 30f * u)
                save()
                translate(x, ph * 0.55f)
                rotate(90f)
                center(this, "$dev   ·   $spec", 0f, -26f * u, Style(24f * u, 600, gray(0.09f), 1f * u, Face.LEICA))
                center(
                    this, note.ifEmpty { date }, 0f, 6f * u, Style(17.5f * u, 400, gray(0.48f), 0.6f * u, Face.LEICA)
                )
                restore()
            }
        }

        fun masterLens(lensName: String): Bitmap {
            val strip = round(164f * u)
            val pad = round(52f * u)
            return canvas(pw, ph + strip, rgb(0.055f, 0.055f, 0.060f)) { _, _ ->
                photo(0f, 0f)
                val mid = ph + strip * 0.50f
                var x = pad
                image(lensAsset(lensName))?.let {
                    val h = 82f * u
                    val w = h * it.width / max(1, it.height)
                    picture(this, it, pad, mid - h / 2, w, h)
                    x = pad + w + 22f * u
                }
                text(
                    this, lensName.uppercase(Locale.ROOT), x, mid - 28f * u,
                    Style(24f * u, 600, gray(0.96f), 1.2f * u, Face.LEICA)
                )
                text(this, "$dev   ·   $spec", x, mid + 6f * u, Style(18f * u, 400, gray(0.62f), 0.5f * u, Face.LEICA))
                badge(this, pw - pad - 32f * u, mid, 32f * u)
            }
        }

        fun topCenter(): Bitmap = canvas(pw, ph, null) { _, _ ->
            photo(0f, 0f)
            gradient(this, 0f, 170f * u, black(0.36f), black(0f))
            val r = 26f * u
            val y = 38f * u + r
            badge(this, pw / 2, y, r)
            center(
                this, dev, pw / 2, y + r + 12f * u, shadowed(Style(21f * u, 500, Color.WHITE, 1f * u, Face.LEICA))
            )
            center(
                this, spec, pw / 2, y + r + 40f * u, shadowed(Style(16.5f * u, 400, white(0.84f), 0.5f * u, Face.LEICA))
            )
        }

        fun noirGold(): Bitmap {
            val side = round(80f * u)
            val top = round(80f * u)
            val bottom = round(296f * u)
            return canvas(pw + side * 2, ph + top + bottom, Color.BLACK) { w, _ ->
                photo(side, top)
                val by = top + ph
                badge(this, w / 2, by + 87f * u, 37f * u)
                center(
                    this, dev.uppercase(Locale.ROOT), w / 2, by + 156f * u,
                    Style(26f * u, 500, rgb(0.902f, 0.647f, 0.310f), 2f * u, Face.LEICA)
                )
                center(
                    this, spec, w / 2, by + 200f * u,
                    Style(19.5f * u, 400, rgb(0.902f, 0.647f, 0.310f, 0.76f), 0.8f * u, Face.LEICA)
                )
            }
        }

        fun viewfinder(): Bitmap {
            val m = round(44f * u)
            val top = round(68f * u)
            val bottom = round(146f * u)
            return canvas(pw + 2 * m, ph + top + bottom, rgb(0.972f, 0.969f, 0.961f)) { w, h ->
                val arm = 18f * u
                val inset = 18f * u
                val line = stroke(gray(0.22f, 0.45f), max(1.2f, 1.8f * u))
                for (dx in intArrayOf(1, -1)) for (dy in intArrayOf(1, -1)) {
                    val x = if (dx > 0) inset else w - inset
                    val y = if (dy > 0) inset else h - inset
                    val corner = android.graphics.Path().apply {
                        moveTo(x + dx * arm, y)
                        lineTo(x, y)
                        lineTo(x, y + dy * arm)
                    }
                    drawPath(corner, line)
                }
                center(this, "LEICA OPTICS", w / 2, top * 0.36f, Style(17f * u, 500, gray(0.38f), 3.2f * u, Face.LEICA))
                photo(m, top)
                val mid = top + ph + bottom * 0.50f
                val r = 28f * u
                badge(this, m + r, mid, r)
                val x = m + r * 2 + 20f * u
                text(this, dev, x, mid - 24f * u, Style(24f * u, 600, gray(0.10f), 0f, Face.LEICA))
                text(this, note.ifEmpty { date }, x, mid + 6f * u, Style(17.5f * u, 400, gray(0.48f), 0f, Face.LEICA))
                right(this, spec, w - m, mid - 12f * u, Style(20f * u, 500, gray(0.14f), 0f, Face.LEICA))
            }
        }

        fun hasselbladClassic(): Bitmap {
            val m = max(6f, round(base * 0.016f))
            val top = max(48f, round(base * 0.080f))
            val bottom = max(64f, round(base * 0.115f))
            return canvas(pw + 2 * m, ph + top + bottom, Color.WHITE) { w, _ ->
                photo(m, top)
                wordmarkCentered(this, w / 2, top / 2, top * 0.29f, gray(0.07f))
                val y = top + ph
                center(this, dev, w / 2, y + bottom * 0.20f, Style(bottom * 0.21f, 500, gray(0.10f)))
                center(this, spec, w / 2, y + bottom * 0.56f, Style(bottom * 0.135f, 400, gray(0.45f)))
            }
        }

        fun xpanMat(): Bitmap {
            val side = max(20f, round(base * 0.064f))
            val top = max(56f, round(base * 0.125f))
            val bottom = max(60f, round(base * 0.131f))
            return canvas(pw + 2 * side, ph + top + bottom, Color.WHITE) { w, _ ->
                photo(side, top)
                val logo = image("xpan_logo_dark.png")
                if (logo != null) {
                    val h = top * 0.34f
                    picture(this, logo, side, (top - h) / 2, h * logo.width / max(1, logo.height), h)
                } else {
                    text(this, "XPAN", side, top * 0.34f, Style(top * 0.28f, 900, gray(0.08f), top * 0.05f))
                }
                val by = top + ph
                text(this, dev, side, by + bottom * 0.32f, Style(bottom * 0.18f, 600, gray(0.12f)))
                text(this, spec, side, by + bottom * 0.56f, Style(bottom * 0.12f, 400, gray(0.48f)))
                wordmarkRight(this, w - side, by + bottom * 0.50f, bottom * 0.22f, gray(0.08f))
            }
        }

        fun hasselbladStrip(): Bitmap {
            val strip = max(52f, round(base * 0.080f))
            return canvas(pw, ph + strip, Color.WHITE) { _, _ ->
                photo(0f, 0f)
                val pad = pw * 0.030f
                val devStyle = Style(strip * 0.25f, 700, gray(0.07f))
                text(this, dev, pad, ph + (strip - height(devStyle)) / 2, devStyle)
                wordmarkRight(this, pw - pad, ph + strip * 0.32f, strip * 0.20f, gray(0.07f))
                val specStyle = Style(strip * 0.13f, 400, gray(0.35f))
                val specW = width(spec, specStyle)
                text(this, spec, pw - pad - specW, ph + strip * 0.56f, specStyle)
                val r = strip * 0.065f
                drawCircle(
                    pw - pad - specW - strip * 0.16f, ph + strip * 0.56f + height(specStyle) / 2, r,
                    solid(rgb(0.957f, 0.482f, 0.125f))
                )
            }
        }

        fun hasselbladInImage(): Bitmap = canvas(pw, ph, null) { _, _ ->
            photo(0f, 0f)
            val h = max(24f, base * 0.030f)
            center(
                this, "$dev   |   HASSELBLAD", pw / 2, ph - h * 1.9f,
                shadowed(Style(h * 0.62f, 600, Color.WHITE, h * 0.06f))
            )
        }

        fun hasselbladLogo(): Bitmap = canvas(pw, ph, null) { _, _ ->
            photo(0f, 0f)
            val h = max(26f, base * 0.032f)
            val tag = image("hb_wordmark_tag.png")
            if (tag != null) {
                val th = h * 1.45f
                val tw = th * tag.width / max(1, tag.height)
                picture(this, tag, (pw - tw) / 2, ph - th - h * 0.8f, tw, th)
            } else {
                center(this, "HASSELBLAD", pw / 2, ph - h * 2.4f, shadowed(Style(h * 0.72f, 700, Color.WHITE, h * 0.16f)))
                center(
                    this, "CREATE TO INSPIRE", pw / 2, ph - h * 1.45f,
                    shadowed(Style(h * 0.36f, 500, white(0.85f), h * 0.14f))
                )
            }
        }

        fun ambientBlur(): Bitmap {
            val m = max(14f, round(base * 0.038f))
            val top = max(56f, round(base * 0.095f))
            val bottom = max(72f, round(base * 0.125f))
            return canvas(pw + 2 * m, ph + top + bottom, null) { w, h ->
                ambient(this, photo, w, h, dark = false)
                gradient(this, 0f, h, black(0.15f), black(0.45f))
                val shadow = solid(black(0.45f)).apply {
                    maskFilter = BlurMaskFilter(maskRadius(base * 0.022f), BlurMaskFilter.Blur.NORMAL)
                }
                val drop = base * 0.008f
                drawRect(m, top + drop, m + pw, top + ph + drop, shadow)
                photo(m, top)
                wordmarkCentered(this, w / 2, top * 0.50f, top * 0.28f, Color.WHITE)
                val y = top + ph
                center(this, dev, w / 2, y + bottom * 0.22f, shadowed(Style(bottom * 0.21f, 600, Color.WHITE)))
                center(this, spec, w / 2, y + bottom * 0.56f, shadowed(Style(bottom * 0.135f, 400, white(0.84f))))
            }
        }

        fun filmStrip(): Bitmap {
            val strip = max(56f, round(base * 0.088f))
            val side = max(12f, round(base * 0.020f))
            val amber = rgb(0.910f, 0.725f, 0.240f, 0.90f)
            return canvas(pw + 2 * side, ph + 2 * strip, rgb(0.045f, 0.045f, 0.050f)) { w, _ ->
                photo(side, strip)
                val holeW = strip * 0.34f
                val holeH = strip * 0.24f
                val pitch = holeW * 1.95f
                val count = max(4, ((w - side * 2) / pitch).toInt())
                val x0 = (w - count * pitch + (pitch - holeW)) / 2
                val hole = solid(gray(0.16f))
                val lower = strip + ph
                for (i in 0 until count) {
                    val x = x0 + i * pitch
                    for (y in floatArrayOf(strip * 0.18f, lower + strip * 0.58f)) {
                        drawRoundRect(x, y, x + holeW, y + holeH, holeH * 0.22f, holeH * 0.22f, hole)
                    }
                }
                val mark = Style(strip * 0.16f, 600, amber, 1.2f, Face.MONO)
                text(this, "36A   ${exif.isoString}", side, strip * 0.56f, mark.copy(kern = 1.4f))
                right(this, "37", w - side, strip * 0.56f, mark)
                text(this, dev.uppercase(Locale.ROOT), side, lower + strip * 0.16f, mark)
                right(
                    this, "$spec   ·   $date", w - side, lower + strip * 0.16f,
                    Style(strip * 0.14f, 500, rgb(0.910f, 0.725f, 0.240f, 0.84f), 0f, Face.MONO)
                )
            }
        }

        fun paperMat(): Bitmap {
            val m = max(24f, round(base * 0.055f))
            val bottom = max(72f, round(base * 0.12f))
            return canvas(pw + 2 * m, ph + m + bottom, rgb(0.935f, 0.922f, 0.902f)) { w, _ ->
                drawRect(m - 1.5f, m - 1.5f, m + pw + 1.5f, m + ph + 1.5f, stroke(gray(0.80f), max(1.2f, base * 0.0014f)))
                photo(m, m)
                val by = m + ph
                center(
                    this, dev, w / 2, by + bottom * 0.28f,
                    Style(bottom * 0.17f, 500, gray(0.16f), bottom * 0.025f, Face.LEICA)
                )
                center(
                    this, "$spec   ·   $date", w / 2, by + bottom * 0.58f,
                    Style(bottom * 0.125f, 400, gray(0.46f), bottom * 0.015f, Face.LEICA)
                )
            }
        }

        fun frostedBronze(): Bitmap {
            val m = max(16f, round(base * 0.036f))
            val bottom = max(74f, round(base * 0.115f))
            return canvas(pw + 2 * m, ph + m + bottom, null) { w, h ->
                ambient(this, photo, w, h, dark = true)
                fill(this, 0f, 0f, w, h, black(0.58f))
                photo(m, m)
                val by = m + ph
                center(
                    this, dev.uppercase(Locale.ROOT), w / 2, by + bottom * 0.25f,
                    Style(bottom * 0.17f, 500, rgb(0.840f, 0.625f, 0.300f), bottom * 0.04f, Face.LEICA)
                )
                center(
                    this, "$spec   ·   $date", w / 2, by + bottom * 0.58f,
                    Style(bottom * 0.125f, 400, rgb(0.840f, 0.625f, 0.300f, 0.78f), bottom * 0.02f, Face.LEICA)
                )
            }
        }

        fun instantPrint(dark: Boolean): Bitmap {
            val m = max(20f, round(base * 0.048f))
            val chin = max(96f, round(base * 0.195f))
            val paper = if (dark) rgb(0.078f, 0.078f, 0.086f) else rgb(0.985f, 0.980f, 0.968f)
            return canvas(pw + 2 * m, ph + m + chin, paper) { w, _ ->
                photo(m, m)
                drawRect(m, m, m + pw, m + ph, stroke(if (dark) white(0.10f) else black(0.10f), max(1f, base * 0.0014f)))
                val by = m + ph
                center(
                    this, note.ifEmpty { dev }, w / 2, by + chin * 0.30f,
                    Style(chin * 0.14f, 500, gray(if (dark) 0.92f else 0.14f), 0.8f, Face.LEICA)
                )
                center(
                    this, "$spec   ·   $date", w / 2, by + chin * 0.58f,
                    Style(chin * 0.095f, 400, gray(if (dark) 0.54f else 0.46f), 0f, Face.MONO)
                )
            }
        }

        fun minimalStamp(): Bitmap = canvas(pw, ph, null) { _, _ ->
            photo(0f, 0f)
            val pad = max(18f, base * 0.028f)
            val s = max(15f, base * 0.020f)
            text(this, dev, pad, ph - pad - s * 2.2f, shadowed(Style(s, 600, Color.WHITE, 0.8f, Face.LEICA)))
            text(this, spec, pad, ph - pad - s * 1.05f, shadowed(Style(s * 0.78f, 400, white(0.86f), 0f, Face.LEICA)))
            right(
                this, date, pw - pad, ph - pad - s * 1.10f, shadowed(Style(s * 0.82f, 500, white(0.86f), 0f, Face.MONO))
            )
        }
    }

    // MARK: - Text

    private enum class Face { SANS, LEICA, MONO, WORDMARK }

    private class TextShadow(val blur: Float, val dy: Float)

    private data class Style(
        val size: Float,
        val weight: Int,
        val color: Int,
        val kern: Float = 0f,
        val face: Face = Face.SANS,
        val shadow: TextShadow? = null
    )

    private class Run(val text: String, val style: Style)

    private fun shadowed(s: Style) = s.copy(shadow = TextShadow(s.size * 0.25f, max(1f, s.size * 0.05f)))

    private fun paint(s: Style): Paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = s.size
        color = s.color
        letterSpacing = if (s.kern != 0f) s.kern / s.size else 0f
        typeface = when (s.face) {
            // The bundled family has one weight, so iOS falls back to it for bold text too
            Face.LEICA -> leica ?: Typeface.create(Typeface.SANS_SERIF, s.weight, false)
            Face.SANS -> Typeface.create(Typeface.SANS_SERIF, s.weight, false)
            Face.MONO -> Typeface.create(Typeface.MONOSPACE, s.weight, false)
            Face.WORDMARK -> Typeface.create(Typeface.SERIF, 700, true)
        }
        s.shadow?.let { setShadowLayer(maskRadius(it.blur), 0f, it.dy, black(0.55f)) }
    }

    private fun usesLeicaMetrics(s: Style) = s.face == Face.LEICA && leica != null

    private fun ascent(s: Style, p: Paint) = if (usesLeicaMetrics(s)) -p.fontMetrics.ascent else s.size * SYSTEM_ASCENT

    private fun height(s: Style): Float =
        if (usesLeicaMetrics(s)) paint(s).fontMetrics.let { it.descent - it.ascent } else s.size * SYSTEM_LINE

    private fun width(text: String, s: Style): Float = paint(s).measureText(text)

    /** Draws with the top of the line box at [y], like `NSString.draw(at:)`. */
    private fun text(c: Canvas, text: String, x: Float, y: Float, s: Style) {
        val p = paint(s)
        c.drawText(text, x, y + ascent(s, p), p)
    }

    private fun right(c: Canvas, text: String, rightX: Float, y: Float, s: Style) =
        text(c, text, rightX - width(text, s), y, s)

    private fun center(c: Canvas, text: String, centerX: Float, y: Float, s: Style) =
        text(c, text, centerX - width(text, s) / 2, y, s)

    /** Differently styled pieces on one baseline, with the tallest one touching [y]. */
    private fun drawRuns(c: Canvas, runs: List<Run>, x: Float, y: Float) {
        val baseline = y + runs.maxOf { ascent(it.style, paint(it.style)) }
        var at = x
        for (run in runs) {
            val p = paint(run.style)
            c.drawText(run.text, at, baseline, p)
            at += p.measureText(run.text)
        }
    }

    private fun wordmarkCentered(c: Canvas, x: Float, y: Float, size: Float, color: Int) {
        val s = Style(size, 700, color, size * 0.25f, Face.WORDMARK)
        center(c, "HASSELBLAD", x, y - height(s) / 2, s)
    }

    private fun wordmarkRight(c: Canvas, rightX: Float, y: Float, size: Float, color: Int) {
        val s = Style(size, 700, color, size * 0.20f, Face.WORDMARK)
        right(c, "HASSELBLAD", rightX, y - height(s) / 2, s)
    }

    // MARK: - Pictures and shapes

    private fun badge(c: Canvas, x: Float, y: Float, r: Float) {
        val img = image("leica_badge.png")
        if (img != null) picture(c, img, x - r, y - r, r * 2, r * 2) else c.drawCircle(x, y, r, solid(LEICA_RED))
    }

    /** Halves first when shrinking a lot, because one bilinear step would skip pixels. */
    private fun picture(c: Canvas, img: Bitmap, x: Float, y: Float, w: Float, h: Float) {
        var src = img
        while (src.width > w * 2 && src.height > h * 2 && src.width > 2 && src.height > 2) {
            val half = Bitmap.createScaledBitmap(src, src.width / 2, src.height / 2, true)
            if (src !== img) src.recycle()
            src = half
        }
        c.drawBitmap(src, null, RectF(x, y, x + w, y + h), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        if (src !== img) src.recycle()
    }

    private fun fill(c: Canvas, l: Float, t: Float, r: Float, b: Float, color: Int) = c.drawRect(l, t, r, b, solid(color))

    private fun gradient(c: Canvas, y0: Float, y1: Float, from: Int, to: Int) {
        val p = Paint().apply { shader = LinearGradient(0f, y0, 0f, y1, from, to, Shader.TileMode.CLAMP) }
        c.drawRect(0f, y0, c.width.toFloat(), y1, p)
    }

    private fun solid(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

    private fun stroke(color: Int, width: Float) = solid(color).apply {
        style = Paint.Style.STROKE
        strokeWidth = width
    }

    /** The photo itself as a blurred, more saturated background: 120 px wide, sigma 22, stretched over the frame. */
    private fun ambient(c: Canvas, photo: Bitmap, w: Float, h: Float, dark: Boolean) {
        val tw = AMBIENT_WIDTH
        val th = max(1, floor(tw * h / w + 0.5f).toInt())
        val thumb = Bitmap.createScaledBitmap(photo, tw, th, true)
        val px = IntArray(tw * th)
        thumb.getPixels(px, 0, tw, 0, 0, tw, th)
        if (thumb !== photo) thumb.recycle()
        val blurred = Bitmap.createBitmap(ambientPixels(px, tw, th, dark), tw, th, Bitmap.Config.ARGB_8888)
        c.drawBitmap(blurred, null, RectF(0f, 0f, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
        blurred.recycle()
    }

    private fun lensAsset(name: String): String {
        val lower = name.lowercase(Locale.ROOT)
        val key = when {
            "noctilux" in lower -> "noctilux"
            "summicron" in lower || "apo" in lower -> "summicron"
            "thambar" in lower -> "thambar"
            "anamorphic" in lower -> "anamorphic"
            else -> "summilux"
        }
        return "leica_lens_${key}_white.png"
    }

    companion object {
        /** San Francisco line metrics in em, so system text sits where iOS puts it. */
        private const val SYSTEM_ASCENT = 0.9526f
        private const val SYSTEM_LINE = 1.1934f
        private const val AMBIENT_WIDTH = 120
        private const val AMBIENT_SIGMA = 22f
        private val LEICA_RED = rgb(0.886f, 0.106f, 0.137f)

        private fun round(v: Float): Float = floor(v + 0.5f)
        private fun rgb(r: Float, g: Float, b: Float, a: Float = 1f): Int = Color.argb(a, r, g, b)
        private fun gray(v: Float, a: Float = 1f): Int = rgb(v, v, v, a)
        private fun white(a: Float): Int = gray(1f, a)
        private fun black(a: Float): Int = gray(0f, a)

        /** iOS gives a shadow blur of twice sigma; Skia turns a radius into sigma as 0.57735 r + 0.5. */
        private fun maskRadius(iosBlur: Float): Float = max(0.1f, (iosBlur / 2f - 0.5f) / 0.57735f)

        /** Saturation 1.4, brightness, Gaussian blur with repeated edges. */
        internal fun ambientPixels(argb: IntArray, w: Int, h: Int, dark: Boolean): IntArray {
            val brightness = if (dark) -0.18f else 0.05f
            var src = FloatArray(w * h * 3)
            for (i in argb.indices) {
                val r = (argb[i] shr 16 and 255) / 255f
                val g = (argb[i] shr 8 and 255) / 255f
                val b = (argb[i] and 255) / 255f
                val l = 0.2125f * r + 0.7154f * g + 0.0721f * b
                src[i * 3] = l + (r - l) * 1.40f + brightness
                src[i * 3 + 1] = l + (g - l) * 1.40f + brightness
                src[i * 3 + 2] = l + (b - l) * 1.40f + brightness
            }
            val radius = (AMBIENT_SIGMA * 3).toInt()
            val kernel = FloatArray(radius + 1) { kotlin.math.exp(-(it * it) / (2f * AMBIENT_SIGMA * AMBIENT_SIGMA)) }
            val sum = kernel[0] + 2 * kernel.drop(1).sum()
            for (horizontal in booleanArrayOf(true, false)) {
                val dst = FloatArray(src.size)
                for (y in 0 until h) for (x in 0 until w) for (c in 0 until 3) {
                    var acc = 0f
                    for (k in -radius..radius) {
                        val sx = if (horizontal) (x + k).coerceIn(0, w - 1) else x
                        val sy = if (horizontal) y else (y + k).coerceIn(0, h - 1)
                        acc += src[(sy * w + sx) * 3 + c] * kernel[if (k < 0) -k else k]
                    }
                    dst[(y * w + x) * 3 + c] = acc / sum
                }
                src = dst
            }
            return IntArray(w * h) { gray(0f) or packed(src, it) }
        }

        private fun packed(src: FloatArray, i: Int): Int {
            fun byte(v: Float) = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            return (byte(src[i * 3]) shl 16) or (byte(src[i * 3 + 1]) shl 8) or byte(src[i * 3 + 2])
        }

        @Volatile
        private var instance: FrameRenderer? = null

        fun getInstance(context: Context): FrameRenderer = instance ?: synchronized(this) {
            instance ?: run {
                val app = context.applicationContext
                val font = try {
                    Typeface.createFromAsset(app.assets, "media/lg1056_regular.otf")
                } catch (_: RuntimeException) {
                    null
                }
                FrameRenderer({ BundledMedia.image(app, it) }, font).also { instance = it }
            }
        }
    }
}
