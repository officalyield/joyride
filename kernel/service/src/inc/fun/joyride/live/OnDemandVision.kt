package inc.`fun`.joyride.live

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Perceptual screen-frame hash used to never spend a DataChannel frame on an identical screen. */
object FrameHash {
    const val GRID = 16
    const val CELLS = GRID * GRID

    /** 16×16 average-luma thumbnail from 16×16 ARGB pixels (row-major). */
    fun signature(pixels: IntArray): ByteArray {
        require(pixels.size == CELLS) { "Expected $CELLS pixels" }
        val out = ByteArray(CELLS)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xff
            val g = (c shr 8) and 0xff
            val b = c and 0xff
            out[i] = ((r * 299 + g * 587 + b * 114) / 1000).coerceIn(0, 255).toByte()
        }
        return out
    }

    /** Mean absolute luma difference, 0..255. */
    fun difference(a: ByteArray, b: ByteArray): Int {
        if (a.size != CELLS || b.size != CELLS) return 255
        var total = 0L
        for (i in 0 until CELLS) total += abs((a[i].toInt() and 0xff) - (b[i].toInt() and 0xff))
        return (total / CELLS).toInt()
    }

    fun changed(previous: ByteArray?, next: ByteArray, threshold: Int): Boolean {
        if (previous == null) return true
        if (previous contentEquals next) return false
        return difference(previous, next) > threshold
    }

    /** Downscale screen width×height to fit maxSide, keeping aspect ratio with even edges (>= 2). */
    fun fitWithin(maxSide: Int, width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 2 to 2
        val side = maxSide.coerceAtLeast(64)
        val longEdge = max(width, height)
        val scale = if (longEdge <= side) 1.0 else side.toDouble() / longEdge
        fun even(value: Int) = max(2, (value * scale).roundToInt() / 2 * 2)
        return min(even(width), side + 1) to min(even(height), side + 1)
    }
}

enum class VisionTrigger { SPEECH_ONSET, SPEECH_DELTA, ACTION_SETTLE, REFRESH_SCREEN, WAIT_CHANGED, CONTINUOUS }

data class VisionDecision(
    val send: Boolean,
    val trigger: VisionTrigger,
    val retryAfterMs: Long = 0L,
)

/**
 * Pure state machine for Continuous 1 FPS (default) and optional On-Demand Burst Vision.
 *
 *  CONTINUOUS (default): [onContinuousTick] sends a fresh frame every 1000 ms regardless of speech or
 *    tool state, and the capture layer never hash-skips a continuous frame (1 FPS heartbeat).
 *
 *  ON_DEMAND (optional quota saver):
 *  IDLE (0 FPS, 0 frames)
 *    ── user starts speaking ──▶ SPEECH_ONSET: allow exactly one frame (debounced per utterance +
 *        2 s cooldown across utterances) ──▶ SPEAKING (deltas of the same utterance never send)
 *    ── function_call starts ──▶ TASK_ACTIVE: one fresh frame per UI action (capture layer skips
 *        unchanged frames via FrameHash) and refresh_screen (forced)
 *    ── interaction idle & no pending function_call ──▶ IDLE again (0 FPS)
 */
class OnDemandVisionGate(
    mode: VisionMode = VisionMode.DEFAULT,
    private val speechCooldownMs: Long = 2_000L,
    private val continuousIntervalMs: Long = 1_000L,
) {
    enum class State { IDLE, SPEECH_ONSET, SPEAKING, TASK_ACTIVE }

    var mode: VisionMode = mode
        private set
    var state: State = State.IDLE
        private set
    var taskDepth: Int = 0
        private set
    var pendingCalls: Int = 0
        private set
    var utteranceActive: Boolean = false
        private set
    var lastSentAtMs: Long = -1L
        private set
    var lastSpeechFrameAtMs: Long = -1L
        private set

    var framesSent: Long = 0L
        private set
    var framesDeduplicated: Long = 0L
        private set
    var framesDebounced: Long = 0L
        private set

    fun updateMode(next: VisionMode) {
        mode = next
        if (mode == VisionMode.ON_DEMAND && taskDepth == 0 && pendingCalls == 0 && !utteranceActive) {
            state = State.IDLE
        }
    }

    /** A new user utterance started (from user transcript start / output.interrupted). */
    fun onUserSpeechStart(nowMs: Long): VisionDecision {
        if (utteranceActive) return onUserSpeechDelta(nowMs)
        utteranceActive = true
        if (mode == VisionMode.CONTINUOUS) {
            state = if (taskDepth > 0) State.TASK_ACTIVE else State.SPEAKING
            return VisionDecision(false, VisionTrigger.SPEECH_ONSET)
        }
        val sinceLast = if (lastSpeechFrameAtMs < 0L) Long.MAX_VALUE else nowMs - lastSpeechFrameAtMs
        if (sinceLast < speechCooldownMs) {
            framesDebounced++
            state = if (taskDepth > 0) State.TASK_ACTIVE else State.SPEAKING
            return VisionDecision(false, VisionTrigger.SPEECH_ONSET, speechCooldownMs - sinceLast)
        }
        if (taskDepth == 0) state = State.SPEECH_ONSET
        return VisionDecision(true, VisionTrigger.SPEECH_ONSET)
    }

    /** Extra transcript deltas within the same utterance are debounced — never send again. */
    fun onUserSpeechDelta(nowMs: Long): VisionDecision {
        if (mode == VisionMode.ON_DEMAND) framesDebounced++
        return VisionDecision(false, VisionTrigger.SPEECH_DELTA)
    }

    fun onUserSpeechEnd(nowMs: Long) {
        utteranceActive = false
        if (taskDepth == 0 && pendingCalls == 0) state = State.IDLE
    }

    fun onFunctionCallQueued() {
        pendingCalls++
        if (pendingCalls > 0 && mode == VisionMode.ON_DEMAND) state = State.TASK_ACTIVE
    }

    fun onFunctionCallCompleted(nowMs: Long) {
        if (pendingCalls > 0) pendingCalls--
        if (pendingCalls == 0 && taskDepth == 0 && !utteranceActive) state = State.IDLE
    }

    fun onTaskStart() {
        taskDepth++
        if (mode == VisionMode.ON_DEMAND) state = State.TASK_ACTIVE
    }

    fun onTaskEnd(nowMs: Long) {
        if (taskDepth > 0) taskDepth--
        state = when {
            taskDepth > 0 || pendingCalls > 0 -> State.TASK_ACTIVE
            utteranceActive -> State.SPEAKING
            else -> State.IDLE
        }
    }

    /** One frame per UI-mutating tool action (dedup happens in the capture layer). */
    fun onActionFrameRequest(nowMs: Long): VisionDecision = VisionDecision(true, VisionTrigger.ACTION_SETTLE)

    fun onRefreshScreenRequest(): VisionDecision = VisionDecision(true, VisionTrigger.REFRESH_SCREEN)

    fun onWaitChangedRequest(): VisionDecision = VisionDecision(true, VisionTrigger.WAIT_CHANGED)

    /** CONTINUOUS (default): 1 FPS heartbeat — true every 1000 ms regardless of speech/tool state. In ON_DEMAND this is always false. */
    fun onContinuousTick(nowMs: Long): VisionDecision {
        if (mode != VisionMode.CONTINUOUS) return VisionDecision(false, VisionTrigger.CONTINUOUS)
        val since = if (lastSentAtMs < 0L) Long.MAX_VALUE else nowMs - lastSentAtMs
        if (since < continuousIntervalMs) {
            return VisionDecision(false, VisionTrigger.CONTINUOUS, continuousIntervalMs - since)
        }
        return VisionDecision(true, VisionTrigger.CONTINUOUS)
    }

    /**
     * interaction.status_update == "idle": the turn finished on the server. With no pending
     * function_call the gate returns to IDLE → 0 FPS, 0 frames.
     */
    fun onTurnIdle(nowMs: Long) {
        if (pendingCalls == 0 && taskDepth == 0) {
            utteranceActive = false
            state = State.IDLE
        }
    }

    /** Called after a reconnect or session reset: drop stale pending calls/utterance state so the gate cannot stick in TASK_ACTIVE. */
    fun reset() {
        taskDepth = 0
        pendingCalls = 0
        utteranceActive = false
        state = State.IDLE
    }

    /** Called after the capture layer tried to send for a granted request. */
    fun onFrameAttempt(nowMs: Long, trigger: VisionTrigger, sent: Boolean) {
        if (trigger == VisionTrigger.SPEECH_ONSET) lastSpeechFrameAtMs = nowMs
        if (sent) {
            framesSent++
            lastSentAtMs = nowMs
            state = when {
                taskDepth > 0 || pendingCalls > 0 -> State.TASK_ACTIVE
                utteranceActive -> State.SPEAKING
                else -> if (mode == VisionMode.ON_DEMAND) State.IDLE else state
            }
        } else {
            framesDeduplicated++
            if (taskDepth == 0 && pendingCalls == 0 && !utteranceActive) state = State.IDLE
        }
    }

    /** A granted capture attempt failed (screenshot error) without spending a frame. */
    fun onCaptureFailed() {
        if (taskDepth == 0 && pendingCalls == 0 && !utteranceActive) state = State.IDLE
    }
}
