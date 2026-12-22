package com.auri.camera.ui.common

import android.content.Context
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import com.auri.camera.model.XPanTheme

/** What a control tells the hand and the ear (`AudioHapticsEngine`). */
interface UiFeedback {
    /** Choosing a look, a frame or a button. */
    fun tick()

    /** Passing a mark. */
    fun selection()

    fun light()
}

/** Without sounds; the audio lane replaces it. */
class HapticFeedbackOnly(private val view: View) : UiFeedback {
    override fun tick() = selection()
    override fun selection() {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    override fun light() {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }
}

val LocalUiFeedback = staticCompositionLocalOf<UiFeedback> { error("AuriTheme is missing") }

/** Backgrounds of the sheets and panels. */
object AuriColors {
    val sheet = Color(0.055f, 0.055f, 0.065f)
    val panel = Color(0.08f, 0.08f, 0.095f)
    val destructive = Color(1f, 0.27f, 0.23f)
}

/** Outfit, for the intro and the tour. */
@OptIn(ExperimentalTextApi::class)
@Composable
fun outfit(): FontFamily {
    val assets = LocalContext.current.assets
    return remember(assets) {
        FontFamily(listOf(FontWeight.Normal, FontWeight.Medium).map {
            Font("fonts/outfit.ttf", assets, it, variationSettings = FontVariation.Settings(FontVariation.weight(it.weight)))
        })
    }
}

/** "Remove animations" in the system settings. */
fun animationsOff(context: Context) = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

fun white(alpha: Float) = Color.White.copy(alpha = alpha)

@Composable
fun AuriTheme(feedback: UiFeedback? = null, content: @Composable () -> Unit) {
    val view = LocalView.current
    val active = feedback ?: remember(view) { HapticFeedbackOnly(view) }
    MaterialTheme(
        darkColorScheme(
            primary = XPanTheme.orange, onPrimary = Color.Black, background = AuriColors.sheet, surface = AuriColors.sheet,
            surfaceContainer = XPanTheme.card, surfaceContainerHigh = XPanTheme.card, onSurface = Color.White, error = AuriColors.destructive
        )
    ) {
        CompositionLocalProvider(LocalUiFeedback provides active, content = content)
    }
}
