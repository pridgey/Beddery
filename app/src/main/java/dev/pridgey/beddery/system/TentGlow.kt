package dev.pridgey.beddery.system

import android.app.Activity
import android.app.Presentation
import android.content.pm.ActivityInfo
import android.content.Context
import dev.pridgey.beddery.data.GlowColor
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.View
import android.view.WindowManager
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

private const val TAG = "BedderyTent"

/**
 * Is a foldable standing as an A-frame tent: part-folded, hinge on top, both halves leaning evenly
 * with the inner screen facing down into the tent? Pure, for tests.
 *
 * The phone's own posture name can't be trusted for this (a Xiaomi fold calls an A-frame
 * "half opened", the same as a laptop-style fold), so this works from the hinge and gravity.
 * Gravity is in the accelerometer's frame, whose z axis points out of the inner screen on the half
 * that holds the sensor. In an even tent that half leans by half the hinge angle, so the share of
 * gravity pushing into the inner screen is sin(hinge / 2). A laptop-style fold has one half flat.
 */
object TentPosture {
    fun isTent(hingeDeg: Float, gx: Float, gy: Float, gz: Float): Boolean {
        if (hingeDeg !in 20f..150f) return false
        val g = sqrt(gx * gx + gy * gy + gz * gz)
        if (g < 7f) return false // moving, not resting
        if (gz >= 0f) return false // the inner screen must face down
        val expected = sin(Math.toRadians(hingeDeg / 2.0)).toFloat()
        return abs(-gz / g - expected) < 0.2f
    }
}

/** True while the phone stands as a tent, after it has held still that way for a moment. */
@OptIn(FlowPreview::class)
fun tentFlow(context: Context): Flow<Boolean> = callbackFlow {
    val sm = context.getSystemService(SensorManager::class.java)
    val hinge = if (Build.VERSION.SDK_INT >= 30) sm?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) else null
    val gravity = sm?.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    if (sm == null || hinge == null || gravity == null) {
        trySend(false)
        awaitClose { }
        return@callbackFlow
    }
    var angle = -1f
    val g = FloatArray(3)
    val listener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            if (e.sensor.type == gravity.type) System.arraycopy(e.values, 0, g, 0, 3) else angle = e.values[0]
            if (angle >= 0f) trySend(TentPosture.isTent(angle, g[0], g[1], g[2]))
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }
    sm.registerListener(listener, hinge, SensorManager.SENSOR_DELAY_NORMAL)
    sm.registerListener(listener, gravity, SensorManager.SENSOR_DELAY_NORMAL)
    awaitClose { sm.unregisterListener(listener) }
}.distinctUntilChanged().debounce(1_500)

/**
 * Switches a foldable between its normal posture and the one with both screens on, with the cover
 * screen leading (Xiaomi calls it "opened reverse presentation"). Android has no way for an ordinary
 * app to ask for that, so this goes through Shizuku.
 */
object BothScreens {
    private const val POSTURE = "OPENED_REVERSE_PRESENTATION"
    private const val PREFS = "tent_glow"
    private const val KEY_SWITCHED = "switched"

    /**
     * Every switch runs here, one at a time and in the order asked: the reset at app start waits for
     * Shizuku to connect, and must not land after standby has already switched both screens on.
     */
    private val queue = Executors.newSingleThreadExecutor { Thread(it, "BothScreens") }

    /** Queues turning both screens on; [onFail] runs on the queue's thread if it couldn't. */
    fun requestOn(context: Context, onFail: () -> Unit) = queue.execute { if (!on(context)) onFail() }

    /** Queues going back to the posture the hinge says. Runs even after standby has closed. */
    fun requestOff(context: Context) = queue.execute { off(context) }

    /** The posture's id in `cmd device_state print-states` output, or null if the phone has none. Pure, for tests. */
    fun postureId(printStates: String): Int? =
        Regex("""identifier=(\d+), name='$POSTURE'""").find(printStates)?.groupValues?.get(1)?.toIntOrNull()

    /** Turns both screens on. Blocking. */
    private fun on(context: Context): Boolean {
        val id = ShizukuShell.run("cmd", "device_state", "print-states")?.let(::postureId) ?: return false
        if (ShizukuShell.run("cmd", "device_state", "state", id.toString()) == null) return false
        prefs(context).edit().putBoolean(KEY_SWITCHED, true).apply()
        Log.i(TAG, "both screens on (posture $id)")
        return true
    }

    /** Back to the posture the hinge says. Blocking. */
    private fun off(context: Context) {
        // On failure keep the flag, so the next app start tries again.
        if (ShizukuShell.run("cmd", "device_state", "state", "reset") == null) {
            Log.w(TAG, "couldn't put the screens back (Shizuku ${ShizukuShell.status(context)})")
            return
        }
        prefs(context).edit().putBoolean(KEY_SWITCHED, false).apply()
        Log.i(TAG, "both screens back to normal")
    }

    /** If Beddery was stopped while both screens were on, put the phone back. Call when the app starts. */
    fun resetIfLeftOn(context: Context) {
        queue.execute { if (prefs(context).getBoolean(KEY_SWITCHED, false)) off(context) }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/**
 * While the phone stands as a tent, lights the inner screen (facing down into the tent) with a soft
 * warm glow, and keeps the cover screen as the main one for the screensaver. Both screens are
 * switched on through Shizuku ([BothScreens]); without it, nothing happens.
 */
class TentGlow(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val brightness: () -> Float,
    private val color: () -> GlowColor,
) {
    private val app = activity.applicationContext
    private var job: Job? = null
    private var tent = false
    private var switched = false
    private var presentation: Presentation? = null
    /** Standby's own orientation request, to give back when the glow ends; null while not locked. */
    private var savedOrientation: Int? = null
    private val main = Handler(Looper.getMainLooper())
    private val displays = activity.getSystemService(DisplayManager::class.java)

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = showIfReady()
        override fun onDisplayChanged(displayId: Int) = showIfReady()
        override fun onDisplayRemoved(displayId: Int) {
            if (presentation?.display?.displayId == displayId) hideGlow()
        }
    }

    fun start() {
        if (job != null) return
        displays?.registerDisplayListener(displayListener, main)
        job = scope.launch {
            tentFlow(activity).collect { tent ->
                Log.i(TAG, "tent=$tent")
                if (tent) enter() else exit()
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        displays?.unregisterDisplayListener(displayListener)
        exit()
    }

    private fun enter() {
        tent = true
        showIfReady()
        if (switched) return
        switched = true
        BothScreens.requestOn(app) {
            Log.i(TAG, "couldn't turn both screens on (Shizuku ${ShizukuShell.status(app)})")
            main.post { switched = false }
        }
    }

    private fun exit() {
        tent = false
        hideGlow()
        if (!switched) return
        switched = false
        BothScreens.requestOff(app)
    }

    /** Puts the glow on the second screen once it's on. */
    private fun showIfReady() {
        if (job == null || !tent || presentation != null) return
        val own = if (Build.VERSION.SDK_INT >= 30) {
            activity.display?.displayId ?: Display.DEFAULT_DISPLAY
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay.displayId
        }
        // The second screen isn't always listed as a presentation display, so look at every display.
        val target = displays?.displays?.firstOrNull { it.displayId != own && it.state == Display.STATE_ON } ?: return
        Log.i(TAG, "glow on display ${target.displayId}")
        presentation = GlowPresentation(activity, target, brightness(), color()).also {
            runCatching { it.show() }.onFailure { e -> Log.w(TAG, "glow failed: $e"); presentation = null }
        }
        if (presentation != null) lockCover()
    }

    /**
     * With both screens on, the phone works out "up" as if it were unfolded flat, and in an A-frame the
     * far half has swung past 90°, so the cover screen comes out upside down (tested on a Xiaomi fold:
     * the system picks ROTATION_90). In a tent the hinge is always on top, which on a book-style fold is
     * the cover screen's left edge when held upright: reverse landscape.
     */
    private fun lockCover() {
        if (savedOrientation != null) return
        savedOrientation = activity.requestedOrientation
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
    }

    private fun unlockCover() {
        val saved = savedOrientation ?: return
        savedOrientation = null
        activity.requestedOrientation = saved
    }

    private fun hideGlow() {
        presentation?.let { runCatching { it.dismiss() } }
        presentation = null
        unlockCover()
    }
}

/** A soft light: brightest in the middle, fading to a deep shade of [glow] at the edges. */
private class GlowPresentation(
    context: Context,
    display: Display,
    private val level: Float,
    private val glow: GlowColor,
) : Presentation(context, display) {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window?.attributes = window?.attributes?.apply { screenBrightness = level.coerceIn(0.01f, 1f) }
        setContentView(
            View(context).apply {
                background = GradientDrawable().apply {
                    gradientType = GradientDrawable.RADIAL_GRADIENT
                    colors = intArrayOf(glow.center.toInt(), glow.mid.toInt(), glow.edge.toInt())
                    gradientRadius = 1400f
                }
            },
        )
    }
}
