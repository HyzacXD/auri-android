package com.auri.camera.ui.intro

import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.auri.camera.audio.AuriSounds
import com.auri.camera.audio.Synth
import com.auri.camera.model.BundledMedia
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

private enum class Stage { HOLD, LOGO, GREETING, TOUR }

internal fun smoothstep(from: Double, to: Double, x: Double): Float {
    val t = ((x - from) / (to - from)).coerceIn(0.0, 1.0)
    return (t * t * (3 - 2 * t)).toFloat()
}

/** Hold the shutter, the logo is sucked into its dot, the dot falls, greeting, tour (`VerticalLaunchIntroView`). */
@Composable
fun IntroScreen(sounds: AuriSounds, onFinish: () -> Unit) {
    val context = LocalContext.current
    // "Remove animations" in the system settings: every stage shows its final picture at once
    val still = remember { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
    var stage by rememberSaveable { mutableStateOf(Stage.HOLD) }
    var leaving by remember { mutableStateOf(false) }
    val black by animateFloatAsState(if (leaving) 1f else 0f, tween(280), label = "leave")
    val finish by rememberUpdatedState(onFinish)
    LaunchedEffect(leaving) {
        if (!leaving) return@LaunchedEffect
        sounds.play(Synth.CLOSING_CHORD)
        delay(340)
        finish()
    }
    BackHandler { leaving = true }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val w = maxWidth
        val h = maxHeight
        when (stage) {
            Stage.HOLD -> HoldStage(minOf(w, h) * 0.31f, still, sounds) { stage = if (still) Stage.GREETING else Stage.LOGO }
            Stage.LOGO -> LogoStage(w, sounds) { stage = Stage.GREETING }
            Stage.GREETING -> GreetingStage(w, h, still, sounds) {
                sounds.play(Synth.WHOOSH_1)
                stage = Stage.TOUR
            }
            Stage.TOUR -> Tour(sounds) { leaving = true }
        }
        Text(
            "Skip", Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(top = 12.dp, end = 18.dp).clip(CircleShape).background(white(0.08f))
                .tap { leaving = true }.padding(horizontal = 14.dp, vertical = 7.dp),
            white(0.55f), 13.sp, fontWeight = FontWeight.SemiBold
        )
        if (black > 0) Box(Modifier.fillMaxSize().graphicsLayer { alpha = black }.background(Color.Black))
    }
}

@Composable
private fun HoldStage(diameter: Dp, still: Boolean, sounds: AuriSounds, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f) }
    var holding by remember { mutableStateOf(false) }
    val done by rememberUpdatedState(onDone)
    val scale by animateFloatAsState(if (holding) 0.91f else 1f, tween(110), label = "orb")
    val aura by rememberInfiniteTransition(label = "aura").animateFloat(0f, 1f, infiniteRepeatable(tween(1400), RepeatMode.Reverse), label = "aura")
    fun complete() {
        sounds.play(Synth.HOLD_COMPLETE)
        done()
    }
    Column(Modifier.fillMaxSize(), Arrangement.spacedBy(0.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Box(
            Modifier.size(diameter * 2.2f).semantics {
                role = Role.Button
                contentDescription = "Begin"
                onClick { complete(); true }
            }, Alignment.Center
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val a = if (still) 0f else aura
                val d = diameter.toPx()
                drawCircle(
                    Brush.radialGradient(
                        0f to XPanTheme.introRed.copy(alpha = 0.42f + 0.18f * a), 0.37f to XPanTheme.introRed.copy(alpha = 0.42f + 0.18f * a), 1f to Color.Transparent,
                        radius = d * (0.95f + 0.14f * a)
                    ), d * 1.1f
                )
                val ring = (d + 18.dp.toPx())
                val from = Offset(center.x - ring / 2, center.y - ring / 2)
                drawCircle(white(0.22f), ring / 2, style = Stroke(3.dp.toPx()))
                drawArc(XPanTheme.introRed, -90f, 360 * progress.value, false, from, Size(ring, ring), style = Stroke(4.5.dp.toPx(), cap = StrokeCap.Round))
            }
            Canvas(
                Modifier.size(diameter).graphicsLayer { scaleX = scale; scaleY = scale }
                    .shadow(22.dp, CircleShape, ambientColor = XPanTheme.introRed, spotColor = XPanTheme.introRed).pointerInput(Unit) {
                        detectTapGestures(onPress = {
                            holding = true
                            sounds.play(Synth.HOLD_PRESS)
                            val fill: Job = scope.launch {
                                progress.animateTo(1f, tween(650, easing = LinearEasing))
                                complete()
                            }
                            tryAwaitRelease()
                            holding = false
                            fill.cancel()
                            scope.launch { progress.animateTo(0f, tween(250)) }
                        })
                    }
            ) {
                drawCircle(
                    Brush.radialGradient(
                        listOf(Color(1f, 0.39f, 0.33f), XPanTheme.introRed, Color(0.64f, 0.07f, 0.07f)), Offset(size.width * 0.36f, size.height * 0.30f), size.width * 0.65f
                    )
                )
            }
        }
        Text("HOLD TO BEGIN", color = white(0.86f), fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.8.sp)
    }
}

/** Seconds since the first frame. [cues] run once when their time has come. */
@Composable
private fun rememberClock(vararg cues: Pair<Double, () -> Unit>): State<Double> = produceState(0.0) {
    val start = withFrameNanos { it }
    var next = 0
    while (true) {
        value = withFrameNanos { it - start } / 1e9
        while (next < cues.size && value >= cues[next].first) cues[next++].second()
    }
}

private fun logoSize(w: Dp) = min(w.value * 0.14f, 52f)

@Composable
private fun LogoStage(w: Dp, sounds: AuriSounds, onDone: () -> Unit) {
    val clock = rememberClock(0.0 to { sounds.play(Synth.LOGO_BLOOM) }, 1.18 to sounds::letterSuck, 1.88 to onDone)
    val font = logoSize(w)
    val t = clock.value
    val bloom = smoothstep(0.05, 0.78, t)
    val red = smoothstep(0.82, 1.20, t)
    val color = androidx.compose.ui.graphics.lerp(Color.White, XPanTheme.introRed, red)
    Row(Modifier.fillMaxSize().graphicsLayer { scaleX = 0.94f + 0.06f * bloom; scaleY = scaleX }, Arrangement.Center, Alignment.CenterVertically) {
        "Auri".forEachIndexed { i, ch ->
            val behind = 3 - i
            val pull = ((t - 1.18 - behind * 0.075) / 0.40).coerceIn(0.0, 1.0).pow(2).toFloat()
            Text(
                "$ch", Modifier.graphicsLayer {
                    scaleX = max(0.06f, 1 - 0.92f * pull)
                    scaleY = scaleX
                    alpha = bloom * (1 - pull)
                    translationX = pull * (behind + 1) * font * 0.56f * density
                }, color, font.sp / fontScale(), fontWeight = FontWeight.Bold
            )
        }
        val pulse = if (t >= 1.18) 1 + 0.38 * sin(min(1.0, (t - 1.18) / 0.68) * PI) else 1.0
        Canvas(Modifier.padding(start = 1.dp).offset(y = (font * 0.24f).dp).size((font * 0.24f).dp)) {
            drawCircle(Brush.radialGradient(listOf(XPanTheme.introRed.copy(alpha = 0.45f * smoothstep(1.16, 1.78, t) * bloom), Color.Transparent), center, 90.dp.toPx()), 90.dp.toPx())
            drawCircle(XPanTheme.introRed.copy(alpha = bloom), size.width / 2 * pulse.toFloat())
        }
    }
}

@Composable
private fun fontScale() = androidx.compose.ui.platform.LocalDensity.current.fontScale

@Composable
private fun GreetingStage(w: Dp, h: Dp, still: Boolean, sounds: AuriSounds, onContinue: () -> Unit) {
    val running = if (still) null else rememberClock(0.70 to sounds::dotDrop, 1.65 to { sounds.play(Synth.GREETING) })
    val time = { running?.value ?: 4.0 }
    val font = logoSize(w)
    Box(Modifier.fillMaxSize(), Alignment.Center) {
        Gallery(w, h, time)
        Canvas(Modifier.fillMaxSize()) {
            val t = time()
            // Keeps the greeting readable
            drawRect(
                Brush.radialGradient(0f to Color.Black.copy(alpha = 0.95f), 0.45f to Color.Black.copy(alpha = 0.85f), 1f to Color.Transparent, radius = size.height * 0.40f),
                alpha = smoothstep(1.18, 1.95, t)
            )
            val u = ((t - 0.72) / 1.90).coerceIn(0.0, 1.0)
            val wave = if (t >= 0.72) (sin(u * PI) * (1 - 0.35 * u)).toFloat() else 0f
            if (wave > 0.005f) {
                val diagonal = hypot(size.width, size.height)
                drawRect(
                    Brush.radialGradient(
                        listOf(
                            Color(1f, 0.886f, 0.494f, 0.70f * wave), Color(1f, 0.482f, 0.161f, 0.50f * wave), XPanTheme.introRed.copy(alpha = 0.28f * wave), Color.Transparent
                        ), Offset(center.x, size.height * (1 - 0.25f * u.toFloat())), diagonal * (0.22f + 0.95f * u.toFloat())
                    )
                )
            }
            // Up, a moment of rest, then down
            val from = Offset(center.x + font * 0.85f * density, center.y + font * 0.20f * density)
            val big = min(size.width, size.height) * 0.056f
            val small = font * 0.12f * density
            when {
                t < 0.34 -> {
                    val e = (1 - (1 - t / 0.34).pow(3)).toFloat()
                    dot(Offset(from.x + (center.x - from.x) * e, from.y + (size.height * 0.18f - from.y) * e), small + (big - small) * (t / 0.34).toFloat(), 1f)
                }
                t < 0.46 -> dot(Offset(center.x, size.height * 0.18f - (sin((t - 0.34) / 0.12 * PI) * 8).toFloat() * density), big, 1f)
                t < 0.74 -> {
                    val f = (t - 0.46) / 0.28
                    dot(Offset(center.x, size.height * (0.18f + 0.88f * f.pow(3).toFloat())), big, if (f > 0.82) max(0.0, 1 - (f - 0.82) / 0.18).toFloat() else 1f)
                }
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(24.dp)) {
            val greeting = Modifier.graphicsLayer { alpha = smoothstep(1.65, 2.20, time()) }
            Row(greeting.graphicsLayer { translationY = (1 - smoothstep(1.65, 2.20, time())) * 24.dp.toPx() }, verticalAlignment = Alignment.Bottom) {
                val size = (min(w.value * 0.074f, 30f)).sp / fontScale()
                Text("Hello, photographer", color = Color.White, fontSize = size, fontWeight = FontWeight.Bold)
                Text(".", Modifier.graphicsLayer { alpha = smoothstep(2.05, 2.55, time()) }, XPanTheme.introRed, size * 1.1f, fontWeight = FontWeight.Black)
            }
            Text("65:24 Cinema Panorama · 250+ Looks", greeting.padding(horizontal = 32.dp), white(0.62f), 13.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
            Row(
                Modifier.graphicsLayer {
                    val a = smoothstep(2.45, 2.95, time())
                    alpha = a
                    scaleX = 0.92f + 0.08f * a
                    scaleY = scaleX
                }.shadow(14.dp, CircleShape, ambientColor = XPanTheme.introRed, spotColor = XPanTheme.introRed).background(XPanTheme.introRed, CircleShape)
                    .tap(onClick = onContinue).padding(horizontal = 34.dp, vertical = 14.dp),
                Arrangement.spacedBy(6.dp), Alignment.CenterVertically
            ) {
                Text("Explore", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp), Color.White)
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.dot(at: Offset, radius: Float, alpha: Float) {
    drawCircle(Brush.radialGradient(listOf(XPanTheme.introRed.copy(alpha = 0.6f * alpha), Color.Transparent), at, radius + 18.dp.toPx()), radius + 18.dp.toPx(), at)
    drawCircle(XPanTheme.introRed.copy(alpha = alpha), radius, at)
}

/** Decoded in the background; `null` until then. */
@Composable
private fun rememberMedia(name: String): ImageBitmap? {
    val context = LocalContext.current
    return produceState<ImageBitmap?>(null, name) { value = withContext(Dispatchers.IO) { BundledMedia.image(context, name)?.asImageBitmap() } }.value
}

private class Lane(val y: Float, val direction: Int, val speed: Float, val tilt: Float)

private val lanes = listOf(Lane(0.11f, 1, 22f, -7f), Lane(0.23f, -1, 18f, 6f), Lane(0.77f, 1, 20f, 8f), Lane(0.89f, -1, 24f, -6f))

/** Eight photos drifting in two lanes above and two below the greeting. */
@Composable
private fun Gallery(w: Dp, h: Dp, time: () -> Double) = Box(Modifier.fillMaxSize().graphicsLayer { alpha = 0.88f * smoothstep(1.18, 1.95, time()) }) {
    val card = minOf(w * 0.30f, 180.dp)
    for (i in 0 until 8) {
        val picture = rememberMedia("intro_p${i + 1}.jpg") ?: continue
        val lane = lanes[i % 4]
        Image(
            picture, null,
            Modifier.size(card, card * 0.88f).graphicsLayer {
                val t = time().toFloat()
                val span = w.toPx() + size.width * 1.6f
                val x = ((i / 4 * span * 0.52f + t * lane.speed * lane.direction * density) % span + span) % span
                translationX = x - size.width * 1.3f
                translationY = h.toPx() * lane.y - size.height / 2 + sin(t * 1.4f + i * 1.3f) * 6 * density
                rotationZ = lane.tilt
                clip = true
                shape = RoundedCornerShape(12.dp)
            }.border(1.dp, white(0.16f), RoundedCornerShape(12.dp)),
            contentScale = ContentScale.Crop
        )
    }
}

// --- tour

/** Three pages; a tap leads on, the last page ends by itself (`VerticalFeatureTourView`). */
@Composable
private fun Tour(sounds: AuriSounds, onDone: () -> Unit) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    val done by rememberUpdatedState(onDone)
    LaunchedEffect(page) {
        if (page == 2) {
            delay(2_300)
            done()
        }
    }
    Column(
        Modifier.fillMaxSize().tap {
            if (page < 2) {
                page++
                sounds.play(if (page == 2) Synth.CLOSING_CHORD else Synth.WHOOSH_2)
            } else done()
        }.safeDrawingPadding(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(Modifier.padding(start = 28.dp, end = 28.dp, top = 56.dp).widthIn(max = 480.dp).fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
            for (i in 0..2) Box(Modifier.weight(1f).height(3.5.dp).background(if (i <= page) XPanTheme.introRed else white(0.2f), CircleShape))
        }
        AnimatedContent(
            page, Modifier.weight(1f).fillMaxWidth(),
            { (fadeIn(tween(340)) + slideInVertically(tween(340)) { 60 }) togetherWith (fadeOut(tween(340)) + slideOutVertically(tween(340)) { -60 }) },
            Alignment.Center, "tour"
        ) { p ->
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Column(
                    Modifier.widthIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(vertical = 14.dp), Arrangement.spacedBy(20.dp), Alignment.CenterHorizontally
                ) {
                    when (p) {
                        0 -> Panorama()
                        1 -> MediumFormat()
                        else -> Closing()
                    }
                }
            }
        }
        Text(
            "TAP ANYWHERE TO CONTINUE", Modifier.alpha(if (page < 2) 1f else 0f).padding(bottom = 24.dp), white(0.45f), 11.sp, fontWeight = FontWeight.SemiBold,
            letterSpacing = 2.2.sp
        )
    }
}

@Composable
private fun Badge(text: String) = Text(
    text, Modifier.background(XPanTheme.orange.copy(alpha = 0.14f), CircleShape).border(1.dp, XPanTheme.orange.copy(alpha = 0.45f), CircleShape)
        .padding(horizontal = 14.dp, vertical = 6.dp), XPanTheme.orange, 11.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 2.sp
)

@Composable
private fun Title(text: String, size: TextUnit) =
    Text(text, Modifier.padding(horizontal = 16.dp), Color.White, size, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, lineHeight = size * 1.2f)

@Composable
private fun Body(text: String) = Text(text, Modifier.padding(horizontal = 28.dp), white(0.65f), 14.sp, textAlign = TextAlign.Center, lineHeight = 19.sp)

@Composable
private fun Panorama() {
    Badge("XPAN · 65:24")
    Title("Cinematic Panoramic\nStorytelling", 30.sp)
    Body("True 65:24 aspect framing with live LUT grading and film-develop shutter choreography.")
    Photo("tour_xpan.jpg", Modifier.padding(horizontal = 16.dp).fillMaxWidth().aspectRatio(65f / 24f), XPanTheme.orange.copy(alpha = 0.5f))
}

@Composable
private fun MediumFormat() {
    Badge("MEDIUM FORMAT · 4:3")
    Title("Medium Format Depth,\nLeica & Hasselblad Soul", 27.sp)
    Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), Arrangement.spacedBy(12.dp)) {
        Photo("tour_x2d_1.jpg", Modifier.weight(1f).aspectRatio(1 / 1.05f).offset(y = (-10).dp))
        Photo("tour_x2d_2.jpg", Modifier.weight(1f).aspectRatio(1 / 1.05f).offset(y = 10.dp))
    }
    Body("One-handed portrait layout with 2D Tone × Color palette, Pro manual dials, and 24 museum frames.")
}

@Composable
private fun Photo(name: String, modifier: Modifier, border: Color = Color.Transparent) {
    val shape = RoundedCornerShape(16.dp)
    Box(modifier.clip(shape).background(white(0.05f)).border(1.2.dp, border, shape)) {
        rememberMedia(name)?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
private fun Closing() {
    Text(
        "251 Leica, Hasselblad & Film looks.", Modifier.padding(horizontal = 28.dp), white(0.92f), 22.sp, fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.Center, lineHeight = 28.sp
    )
    Row(verticalAlignment = Alignment.Bottom) {
        Text("Crafted for your lens", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text(".", color = XPanTheme.introRed, fontSize = 30.sp, fontWeight = FontWeight.Black)
    }
}
