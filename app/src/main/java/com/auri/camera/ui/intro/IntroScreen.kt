package com.auri.camera.ui.intro

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.auri.camera.audio.AuriSounds
import com.auri.camera.audio.Synth
import com.auri.camera.ui.common.animationsOff
import com.auri.camera.ui.common.outfit
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import com.auri.camera.camera.Haptic
import kotlinx.coroutines.delay
import kotlin.math.atan2

/** A lens in the dark. Turning its ring lets the light in, and the light becomes the app's name; then the camera begins. */
@Composable
fun IntroScreen(sounds: AuriSounds, onFinish: () -> Unit) {
    val context = LocalContext.current
    val still = remember { animationsOff(context) }
    val scene = remember { LensScene(still, sounds::tick) { sounds.haptic(Haptic.HEAVY) } }
    val view = remember { LensView(context) }
    var asking by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    val finish by rememberUpdatedState(onFinish)
    LaunchedEffect(Unit) {
        var last = 0L
        var sung = false
        delay(60)
        while (!scene.isOver) {
            withFrameNanos { now ->
                if (last != 0L) scene.advance((now - last) / 1e9f)
                last = now
            }
            val f = scene.frame()
            view.show(f)
            asking = f.time > 1.5f && !scene.isOpen
            if (f.open > 2.3f && !sung) {
                sung = true
                sounds.play(Synth.LOGO_BLOOM)
            }
        }
        leaving = true
    }
    LaunchedEffect(leaving) {
        if (!leaving) return@LaunchedEffect
        delay(300)
        finish()
    }
    LifecycleResumeEffect(view) {
        view.onResume()
        onPauseOrDispose { view.onPause() }
    }
    Tilt(scene)
    BackHandler { leaving = true }

    val text by animateFloatAsState(if (asking) 1f else 0f, tween(500), label = "text")
    val black by animateFloatAsState(if (leaving) 1f else 0f, tween(260), label = "leave")
    Box(Modifier.fillMaxSize()) {
        AndroidView({ view }, Modifier.fillMaxSize())
        Box(
            Modifier.fillMaxSize().semantics {
                contentDescription = "Lens ring"
                onClick("Open the lens") { scene.openFully(); true }
            }.pointerInput(scene) { turns(scene) }
        )
        Column(
            Modifier.fillMaxHeight(0.88f).align(Alignment.TopCenter).graphicsLayer { alpha = text },
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.Bottom, horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("Turn the ring", color = Color(0xFFF3EFE9), fontSize = 24.sp, fontFamily = outfit(), fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
            Text("and let the light in", Modifier.padding(top = 2.dp), white(0.62f), 16.sp, fontFamily = outfit(), textAlign = TextAlign.Center)
        }
        if (!leaving) Text(
            "Skip", Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(8.dp).clip(CircleShape).tap { leaving = true }
                .padding(horizontal = 18.dp, vertical = 13.dp),
            white(0.7f), 15.sp, fontFamily = outfit()
        )
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = black }.background(Color.Black))
    }
}

/** The finger's angle around the middle of the screen turns the ring. */
private suspend fun PointerInputScope.turns(scene: LensScene) = awaitEachGesture {
    fun angle(p: androidx.compose.ui.geometry.Offset) = atan2(p.x - size.width / 2f, size.height / 2f - p.y)
    val down = awaitFirstDown()
    scene.press(angle(down.position))
    try {
        while (true) {
            val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            if (!c.pressed) break
            scene.drag(angle(c.position))
            c.consume()
        }
    } finally {
        scene.release()
    }
}

/** The reflections in the glass follow the phone, measured from how it is usually held at the moment. */
@Composable
private fun Tilt(scene: LensScene) {
    val context = LocalContext.current
    DisposableEffect(scene) {
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor = manager.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val listener = object : SensorEventListener {
            private var x = Float.NaN
            private var y = 0f
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            override fun onSensorChanged(e: SensorEvent) {
                val gx = e.values[0] / SensorManager.GRAVITY_EARTH
                val gy = e.values[1] / SensorManager.GRAVITY_EARTH
                if (x.isNaN()) {
                    x = gx
                    y = gy
                }
                x += (gx - x) * 0.004f
                y += (gy - y) * 0.004f
                scene.tiltX = ((gx - x) * 2.4f).coerceIn(-1f, 1f)
                scene.tiltY = ((y - gy) * 2.4f).coerceIn(-1f, 1f)
            }
        }
        if (sensor != null) manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        onDispose { manager.unregisterListener(listener) }
    }
}
