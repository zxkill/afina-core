package dev.afina.core.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.afina.core.events.CoreEvent
import dev.afina.core.events.EventBus
import dev.afina.core.storage.SettingsRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import kotlin.math.min
import kotlin.random.Random

enum class OledMode { ACTIVE, IDLE, NIGHT, OFF }

/**
 * Display state machine. It owns the panel brightness, the idle/Night
 * transitions, text dimming and the anti-burn-in pixel shift. All numbers come
 * from [SettingsRegistry]; nothing here is a magic constant.
 */
class OledController(
    private val settings: SettingsRegistry,
    private val events: SharedFlow<CoreEvent>,
    private val onBrightness: (Float) -> Unit,
    private val onKeepScreenOn: (Boolean) -> Unit,
    private val clock: () -> LocalDateTime = { LocalDateTime.now() },
) {
    var mode by mutableStateOf(OledMode.IDLE)
        private set
    var contentAlpha by mutableStateOf(1f)
        private set
    var shiftX by mutableStateOf(0)
        private set
    var shiftY by mutableStateOf(0)
        private set
    var anchorIndex by mutableStateOf(0)
        private set
    var listening by mutableStateOf(false)
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val random = Random(System.currentTimeMillis())
    private var started = false
    private var lastEventMs = System.currentTimeMillis()
    private var lastTouchMs = 0L
    private var lastShiftMs = 0L
    private var lastAnchorMs = 0L
    private var lastBrightness = -1f

    fun start() {
        if (started) return
        started = true
        scope.launch {
            events.collect { event ->
                if (event.type == EventBus.REQUEST_RECEIVED || event.type == EventBus.SKILL_STARTED) {
                    touch()
                }
            }
        }
        scope.launch {
            while (isActive) {
                tick()
                delay(1_000)
            }
        }
        tick(force = true)
    }

    fun stop() = scope.cancel()

    /** Any touch, request, wake or answer restarts the Active window. */
    fun touch() {
        val now = System.currentTimeMillis()
        // Pointer streams deliver dozens of events per swipe. Recomputing the
        // display state on every one of them is unnecessary and makes the UI
        // look nervous, so coalesce to a small frame budget.
        if (now - lastTouchMs < 200L) return
        lastTouchMs = now
        lastEventMs = now
        tick(force = true)
    }

    fun updateListening(value: Boolean) {
        listening = value
    }

    fun onResume() = touch()

    fun brightnessFor(mode: OledMode): Float = when (mode) {
        OledMode.ACTIVE -> settings.getFloat("brightness_active")
        OledMode.IDLE -> settings.getFloat("brightness_idle")
        OledMode.NIGHT -> settings.getFloat("brightness_night")
        OledMode.OFF -> 0f
    }

    private fun tick(force: Boolean = false) {
        val now = clock()
        val wall = System.currentTimeMillis()
        val idleMs = (wall - lastEventMs).coerceAtLeast(0)
        val idleAfterMs = settings.getInt("idle_after_s") * 1000L
        val night = settings.isNight(now)
        val screenOff = settings.getBool("screen_off_enabled") &&
            idleMs >= settings.getInt("screen_off_after_s") * 1000L

        val target = when {
            screenOff -> OledMode.OFF
            night && idleMs >= idleAfterMs -> OledMode.NIGHT
            idleMs >= idleAfterMs -> OledMode.IDLE
            else -> OledMode.ACTIVE
        }
        if (target != mode || force) {
            mode = target
            onKeepScreenOn(target != OledMode.OFF)
        }
        val brightness = brightnessFor(target)
        if (brightness != lastBrightness) {
            lastBrightness = brightness
            onBrightness(brightness)
        }

        val dim1 = settings.getInt("idle_dim_after_s") * 1000L
        val dim2 = settings.getInt("idle_dim2_after_s") * 1000L
        val stepAlpha = when {
            idleMs >= dim2 -> settings.getFloat("idle_dim2_alpha")
            idleMs >= dim1 -> settings.getFloat("idle_dim_alpha")
            else -> 1f
        }
        contentAlpha = when (target) {
            OledMode.ACTIVE -> stepAlpha
            OledMode.IDLE -> min(settings.getFloat("idle_alpha"), stepAlpha)
            OledMode.NIGHT -> settings.getFloat("night_alpha")
            OledMode.OFF -> 0f
        }

        if (settings.getBool("pixel_shift_enabled") && target != OledMode.OFF) {
            val period = settings.getInt("pixel_shift_period_s") * 1000L
            // A touch must reset idle/brightness, but must never re-randomize
            // the anti-burn-in offset. Doing that on every pointer event made
            // the whole scene jitter while the user was swiping.
            if (wall - lastShiftMs >= period) {
                val max = if (target == OledMode.ACTIVE) {
                    settings.getInt("pixel_shift_px")
                } else {
                    settings.getInt("pixel_shift_idle_px")
                }
                shiftX = if (max <= 0) 0 else random.nextInt(-max, max + 1)
                shiftY = if (max <= 0) 0 else random.nextInt(-max, max + 1)
                lastShiftMs = wall
            }
        } else {
            shiftX = 0
            shiftY = 0
        }

        if (target == OledMode.IDLE && settings.getBool("idle_anchor_rotate")) {
            val period = settings.getInt("idle_anchor_period_s") * 1000L
            if (wall - lastAnchorMs >= period) {
                anchorIndex = (anchorIndex + 1) % 3
                lastAnchorMs = wall
            }
        } else {
            anchorIndex = 0
            lastAnchorMs = wall
        }
    }
}
