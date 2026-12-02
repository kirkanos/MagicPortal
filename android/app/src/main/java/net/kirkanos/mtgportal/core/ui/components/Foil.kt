package net.kirkanos.mtgportal.core.ui.components

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * How the phone is tilted, for the foil sheen: x and y from -1 to 1, 0 when
 * it lies flat or the sensor is missing. The gravity sensor runs only while at
 * least one foil tile is on screen (acquire/release), at UI rate, smoothed.
 * With animations switched off in the system settings it stays at 0 - the
 * sheen is shown, but does not move.
 */
class FoilTilt(private val context: Context) : SensorEventListener {
    val tilt = mutableStateOf(Offset.Zero)
    private var users = 0
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor = manager?.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private fun motionAllowed(): Boolean =
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f

    fun acquire() {
        if (users++ == 0 && sensor != null && motionAllowed()) {
            manager?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun release() {
        if (--users == 0) {
            manager?.unregisterListener(this)
            tilt.value = Offset.Zero
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        // About 35 degrees of tilt sweep the sheen across the whole card.
        val x = (-event.values[0] / TILT_FULL).coerceIn(-1f, 1f)
        val y = (event.values[1] / TILT_FULL - REST_Y).coerceIn(-1f, 1f)
        val old = tilt.value
        val next = Offset(old.x + (x - old.x) * SMOOTHING, old.y + (y - old.y) * SMOOTHING)
        // Sensor noise of a phone at rest would redraw every foil tile all
        // the time; only a visible change moves the sheen.
        if (abs(next.x - old.x) > MIN_STEP || abs(next.y - old.y) > MIN_STEP) tilt.value = next
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private companion object {
        const val TILT_FULL = SensorManager.GRAVITY_EARTH * 0.57f // sin(35°)
        // A phone in the hand is held tilted towards the face, not flat.
        const val REST_Y = 0.9f
        const val SMOOTHING = 0.25f
        const val MIN_STEP = 0.012f
    }
}

val LocalFoilTilt = staticCompositionLocalOf<FoilTilt?> { null }

// The web's sheen (.card-tile.foil .thumb::before in style.css).
private val SHEEN = arrayOf(
    0.20f to Color.Transparent,
    0.34f to Color(0x66FF78C8),
    0.44f to Color(0x7078DCFF),
    0.54f to Color(0x60AAFF96),
    0.64f to Color(0x60FFE678),
    0.78f to Color.Transparent,
)
private const val ANGLE = 115.0 * Math.PI / 180.0

/**
 * A rainbow sheen over a foil card that wanders with the tilt of the phone.
 * Only the drawing reads the tilt, so moving the phone redraws this card's
 * layer, it does not recompose.
 */
fun Modifier.foilSheen(enabled: Boolean = true): Modifier = if (!enabled) this else composed {
    val source = LocalFoilTilt.current
    if (source != null) {
        DisposableEffect(source) {
            source.acquire()
            onDispose { source.release() }
        }
    }
    // Its own layer: a tilt redraws this card only, not the whole grid.
    graphicsLayer().drawWithContent {
        drawContent()
        val t = source?.tilt?.value ?: Offset.Zero
        val w = size.width
        val h = size.height
        // CSS: a 115° gradient band; the tilt moves it across the card but
        // keeps part of it on the card at full tilt.
        val len = hypot(w, h) * 1.1f
        val dir = Offset((sin(ANGLE)).toFloat(), (-cos(ANGLE)).toFloat())
        val center = Offset(w * (0.5f + t.x * 0.4f), h * (0.5f + t.y * 0.4f))
        drawRect(
            brush = Brush.linearGradient(*SHEEN, start = center - dir * (len / 2), end = center + dir * (len / 2)),
            alpha = 1f,
            blendMode = if (Build.VERSION.SDK_INT >= 29) BlendMode.ColorDodge else BlendMode.Screen,
        )
    }
}
