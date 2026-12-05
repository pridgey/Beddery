package dev.pridgey.beddery.system

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.graphics.Color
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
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
 * While the phone stands as a tent, lights the inner screen (facing down into the tent) with a soft
 * warm glow, and keeps the cover screen as the main one for the screensaver.
 *
 * That needs both screens on at once. Phones describe that as a posture of their own (on the Xiaomi
 * fold, "opened reverse presentation"); Android has no public way to ask for one, so this tries the
 * framework's posture request and falls back gracefully when it isn't allowed.
 */
class TentGlow(private val activity: Activity, private val scope: CoroutineScope, private val brightness: () -> Float) {
    private var job: Job? = null
    private var request: Any? = null
    private var presentation: Presentation? = null
    private val main = Handler(Looper.getMainLooper())
    private val displays = activity.getSystemService(DisplayManager::class.java)

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = showIfReady()
        override fun onDisplayChanged(displayId: Int) {
            Log.i(TAG, "display $displayId changed")
            showIfReady()
        }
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

    /** Standing as a tent right now. */
    private var tent = false

    private fun enter() {
        tent = true
        if (request == null) request = requestBothScreens()
        if (request == null && session == null) presentViaWindowArea()
        showIfReady()
    }

    private var session: Any? = null
    private var areaJob: Job? = null

    /**
     * The supported way for an app to use a foldable's second screen: Jetpack WindowManager hands the
     * request to the phone maker's own library, which may switch on both screens for us.
     */
    @OptIn(androidx.window.core.ExperimentalWindowApi::class)
    private fun presentViaWindowArea() {
        if (areaJob != null) return
        val controller = runCatching { androidx.window.area.WindowAreaController.getOrCreate() }
            .onFailure { Log.w(TAG, "no window areas: $it") }.getOrNull() ?: return
        areaJob = scope.launch {
            controller.windowAreaInfos.collect { infos ->
                Log.i(TAG, "window areas: ${infos.size}")
                infos.forEach { info ->
                    val present = info.getCapability(androidx.window.area.WindowAreaCapability.Operation.OPERATION_PRESENT_ON_AREA)
                    val transfer = info.getCapability(androidx.window.area.WindowAreaCapability.Operation.OPERATION_TRANSFER_ACTIVITY_TO_AREA)
                    Log.i(TAG, "area type=${info.type} metrics=${info.metrics.bounds} present=${present?.status} transfer=${transfer?.status}")
                }
                val area = infos.firstOrNull {
                    it.getCapability(androidx.window.area.WindowAreaCapability.Operation.OPERATION_PRESENT_ON_AREA)?.status ==
                        androidx.window.area.WindowAreaCapability.Status.WINDOW_AREA_STATUS_AVAILABLE
                } ?: return@collect
                if (session != null) return@collect
                session = Unit
                controller.presentContentOnWindowArea(
                    area.token, activity, { main.post(it) },
                    object : androidx.window.area.WindowAreaPresentationSessionCallback {
                        override fun onSessionStarted(s: androidx.window.area.WindowAreaSessionPresenter) {
                            Log.i(TAG, "present session started on ${s.context.display?.displayId}")
                            session = s
                            s.setContentView(glowView(s.context))
                        }
                        override fun onSessionEnded(t: Throwable?) {
                            Log.i(TAG, "present session ended: $t")
                            session = null
                        }
                        override fun onContainerVisibilityChanged(isVisible: Boolean) {
                            Log.i(TAG, "present container visible=$isVisible")
                        }
                    },
                )
            }
        }
    }

    @OptIn(androidx.window.core.ExperimentalWindowApi::class)
    private fun endWindowArea() {
        (session as? androidx.window.area.WindowAreaSessionPresenter)?.let { runCatching { it.close() } }
        session = null
        areaJob?.cancel()
        areaJob = null
    }

    private fun exit() {
        tent = false
        endWindowArea()
        hideGlow()
        request?.let { cancelRequest() }
        request = null
    }

    /** The posture with the cover screen leading and the inner one on as a second screen. */
    private fun requestBothScreens(): Any? = runCatching {
        val dsm = activity.getSystemService("device_state") ?: error("no device_state service")
        val cls = dsm.javaClass
        val states = cls.getMethod("getSupportedDeviceStates").invoke(dsm) as List<*>
        val target = states.firstOrNull { s ->
            val name = s!!.javaClass.getMethod("getName").invoke(s) as String
            name == "OPENED_REVERSE_PRESENTATION" || name.contains("REAR_DISPLAY_OUTER_DEFAULT")
        } ?: error("no both-screens posture among ${states.map { it.toString() }}")
        val id = target.javaClass.getMethod("getIdentifier").invoke(target) as Int
        val reqCls = Class.forName("android.hardware.devicestate.DeviceStateRequest")
        val builder = reqCls.getMethod("newBuilder", Int::class.javaPrimitiveType).invoke(null, id)
        val req = builder.javaClass.getMethod("build").invoke(builder)
        val cbCls = Class.forName("android.hardware.devicestate.DeviceStateRequest\$Callback")
        val cb = Proxy.newProxyInstance(cbCls.classLoader, arrayOf(cbCls)) { _, m, args ->
            Log.i(TAG, "posture request ${m.name}")
            if (m.name == "onRequestActivated") main.post { showIfReady() }
            if (m.name == "onRequestCanceled") main.post { hideGlow() }
            null
        }
        cls.getMethod("requestState", reqCls, Executor::class.java, cbCls)
            .invoke(dsm, req, Executor { main.post(it) }, cb)
        Log.i(TAG, "asked for posture $id")
        req
    }.onFailure { Log.w(TAG, "can't ask for both screens: ${it.cause ?: it}") }.getOrNull()

    private fun cancelRequest() = runCatching {
        val dsm = activity.getSystemService("device_state") ?: return@runCatching
        dsm.javaClass.getMethod("cancelStateRequest").invoke(dsm)
    }.onFailure { Log.w(TAG, "cancel failed: ${it.cause ?: it}") }

    /** Puts the glow on the second screen once it's there. */
    private fun showIfReady() {
        // Whoever switched the second screen on, glow on it while the phone stands as a tent.
        if (job == null || !tent || presentation != null) return
        val own = activity.display?.displayId ?: Display.DEFAULT_DISPLAY
        Log.i(TAG, "own display $own; presentation: " +
            displays?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)?.joinToString { "${it.displayId}/state${it.state}" } +
            "; all: " + displays?.displays?.joinToString { "${it.displayId}/state${it.state}/flags${it.flags}" } +
            "; byId(1): " + displays?.getDisplay(1)?.let { "${it.displayId}/state${it.state}/flags${it.flags}" })
        // A foldable's second screen may not be listed as a presentation display, so look at every display.
        val target = (displays?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).orEmpty().toList() + displays?.displays.orEmpty())
            .firstOrNull { it.displayId != own && it.state == Display.STATE_ON } ?: return
        Log.i(TAG, "glow on display ${target.displayId}")
        presentation = GlowPresentation(activity, target, brightness()).also {
            runCatching { it.show() }.onFailure { e -> Log.w(TAG, "glow failed: $e"); presentation = null }
        }
    }

    private fun hideGlow() {
        presentation?.let { runCatching { it.dismiss() } }
        presentation = null
    }
}

/** A soft warm light: brightest in the middle, fading to a deep amber at the edges. */
private class GlowPresentation(context: Context, display: Display, private val level: Float) : Presentation(context, display) {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window?.attributes = window?.attributes?.apply { screenBrightness = level.coerceIn(0.01f, 1f) }
        setContentView(glowView(context))
    }
}

/** A soft warm light: brightest in the middle, fading to a deep amber at the edges. */
private fun glowView(context: Context) = View(context).apply {
    background = GradientDrawable().apply {
        gradientType = GradientDrawable.RADIAL_GRADIENT
        colors = intArrayOf(Color.rgb(255, 176, 102), Color.rgb(255, 120, 40), Color.rgb(120, 40, 8))
        gradientRadius = 1400f
    }
}
