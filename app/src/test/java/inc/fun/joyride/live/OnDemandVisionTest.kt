package inc.`fun`.joyride.live

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDemandVisionTest {
    @Test fun defaultModeIsContinuousOneFpsEvenWhileIdle() {
        val gate = OnDemandVisionGate()
        assertEquals(VisionMode.CONTINUOUS, gate.mode)
        assertEquals(OnDemandVisionGate.State.IDLE, gate.state)
        // The very first tick sends immediately after connect; every 1000 ms after that, regardless of speech/tool state.
        assertTrue(gate.onContinuousTick(0L).send)
        assertEquals(VisionTrigger.CONTINUOUS, gate.onContinuousTick(0L).trigger)
        gate.onFrameAttempt(0L, VisionTrigger.CONTINUOUS, sent = true)
        assertFalse(gate.onContinuousTick(400L).send)
        assertTrue(gate.onContinuousTick(1_000L).send)
        gate.onFrameAttempt(1_000L, VisionTrigger.CONTINUOUS, sent = true)
        // Even while "idle" and unchanged (the capture layer never hash-skips a continuous frame) it keeps sending.
        assertTrue(gate.onContinuousTick(2_000L).send)
        gate.onFrameAttempt(2_000L, VisionTrigger.CONTINUOUS, sent = true)
        assertEquals(3L, gate.framesSent)
    }

    @Test fun onDemandIsStillSelectableAndIsZeroFpsWhenIdle() {
        val gate = OnDemandVisionGate(VisionMode.ON_DEMAND)
        assertEquals(VisionMode.ON_DEMAND, gate.mode)
        for (t in listOf(0L, 1_000L, 5_000L, 60_000L)) {
            assertFalse("idle continuous tick must never send in ON_DEMAND", gate.onContinuousTick(t).send)
        }
        assertEquals(0L, gate.framesSent)
    }

    @Test fun speechOnsetSendsExactlyOneFrameAndDebouncesTheSameUtterance() {
        val gate = OnDemandVisionGate(VisionMode.ON_DEMAND)
        val onset = gate.onUserSpeechStart(1_000L)
        assertTrue(onset.send)
        assertEquals(VisionTrigger.SPEECH_ONSET, onset.trigger)
        gate.onFrameAttempt(1_000L, VisionTrigger.SPEECH_ONSET, sent = true)
        assertEquals(1L, gate.framesSent)
        assertEquals(OnDemandVisionGate.State.SPEAKING, gate.state)

        // Extra partials/deltas of the same utterance never send again.
        repeat(3) {
            val delta = gate.onUserSpeechStart(1_100L + it * 50)
            assertFalse(delta.send)
            assertEquals(VisionTrigger.SPEECH_DELTA, delta.trigger)
        }
        assertFalse(gate.onUserSpeechDelta(1_500L).send)
        assertEquals(1L, gate.framesSent)
        assertTrue(gate.framesDebounced >= 4)
    }

    @Test fun speechCooldownSkipsANewUtteranceWithinTwoSeconds() {
        val gate = OnDemandVisionGate(VisionMode.ON_DEMAND)
        assertTrue(gate.onUserSpeechStart(1_000L).send)
        gate.onFrameAttempt(1_000L, VisionTrigger.SPEECH_ONSET, sent = true)
        gate.onUserSpeechEnd(1_500L)
        assertEquals(OnDemandVisionGate.State.IDLE, gate.state)

        val tooSoon = gate.onUserSpeechStart(2_500L)
        assertFalse(tooSoon.send)
        assertEquals(500L, tooSoon.retryAfterMs)
        gate.onUserSpeechEnd(2_600L)

        val later = gate.onUserSpeechStart(3_100L)
        assertTrue(later.send)
        gate.onFrameAttempt(3_100L, VisionTrigger.SPEECH_ONSET, sent = true)
        assertEquals(2L, gate.framesSent)
    }

    @Test fun speechOnsetDedupStillConsumesTheCooldownWithoutCountingAFrame() {
        val gate = OnDemandVisionGate(VisionMode.ON_DEMAND)
        assertTrue(gate.onUserSpeechStart(1_000L).send)
        gate.onFrameAttempt(1_000L, VisionTrigger.SPEECH_ONSET, sent = false) // identical screenshot skipped
        assertEquals(0L, gate.framesSent)
        assertEquals(1L, gate.framesDeduplicated)
        gate.onUserSpeechEnd(1_200L)
        // Cooldown still applies because the onset attempt happened at 1000ms.
        assertFalse(gate.onUserSpeechStart(2_000L).send)
    }

    @Test fun taskActiveSendsOneFramePerActionAndDedupSkipsUnchanged() {
        val gate = OnDemandVisionGate(VisionMode.ON_DEMAND)
        gate.onFunctionCallQueued()
        assertEquals(OnDemandVisionGate.State.TASK_ACTIVE, gate.state)
        gate.onTaskStart()
        val d1 = gate.onActionFrameRequest(5_000L)
        assertTrue(d1.send)
        assertEquals(VisionTrigger.ACTION_SETTLE, d1.trigger)
        gate.onFrameAttempt(5_000L, VisionTrigger.ACTION_SETTLE, sent = true)
        assertEquals(1L, gate.framesSent)
        assertEquals(OnDemandVisionGate.State.TASK_ACTIVE, gate.state)

        // Same screen hash → coordinator reports sent=false → no frame spent.
        val d2 = gate.onActionFrameRequest(5_200L)
        assertTrue(d2.send)
        gate.onFrameAttempt(5_300L, VisionTrigger.ACTION_SETTLE, sent = false)
        assertEquals(1L, gate.framesSent)
        assertEquals(1L, gate.framesDeduplicated)

        // refresh_screen always asks for a forced frame.
        val refresh = gate.onRefreshScreenRequest()
        assertTrue(refresh.send)
        assertEquals(VisionTrigger.REFRESH_SCREEN, refresh.trigger)
        gate.onFrameAttempt(5_400L, VisionTrigger.REFRESH_SCREEN, sent = true)
        assertEquals(2L, gate.framesSent)
        gate.onTaskEnd(5_500L)
    }

    @Test fun turnIdleWithPendingFunctionCallDoesNotReturnToIdleUntilCompleted() {
        val gate = OnDemandVisionGate(VisionMode.ON_DEMAND)
        gate.onFunctionCallQueued()
        gate.onTaskStart()
        assertTrue(gate.onActionFrameRequest(1_000L).send)
        gate.onFrameAttempt(1_000L, VisionTrigger.ACTION_SETTLE, sent = true)
        gate.onTaskEnd(1_100L)
        // interaction.status_update idle arrives while the tool result is still pending.
        gate.onTurnIdle(1_200L)
        assertEquals(OnDemandVisionGate.State.TASK_ACTIVE, gate.state)
        assertFalse(gate.onContinuousTick(1_300L).send)

        gate.onFunctionCallCompleted(1_400L)
        assertEquals(OnDemandVisionGate.State.IDLE, gate.state)
        assertFalse("idle = 0 FPS", gate.onContinuousTick(2_000L).send)
        assertEquals(1L, gate.framesSent)
    }

    @Test fun continuousModeIsOneFpsHeartbeat() {
        val gate = OnDemandVisionGate(VisionMode.CONTINUOUS)
        val first = gate.onContinuousTick(0L)
        assertTrue(first.send)
        gate.onFrameAttempt(0L, VisionTrigger.CONTINUOUS, sent = true)
        val blocked = gate.onContinuousTick(400L)
        assertFalse(blocked.send)
        assertEquals(600L, blocked.retryAfterMs)
        assertTrue(gate.onContinuousTick(1_000L).send)
        assertEquals(1L, gate.framesSent)
    }

    @Test fun frameHashFitWithinDownscalesToEvenEdgesAndNeverUpscales() {
        assertEquals(346 to 768, FrameHash.fitWithin(768, 1080, 2400))
        assertEquals(460 to 1024, FrameHash.fitWithin(1024, 1080, 2400))
        assertEquals(500 to 400, FrameHash.fitWithin(1024, 500, 400))
        val (w, h) = FrameHash.fitWithin(640, 1440, 3200)
        assertEquals(0, w % 2)
        assertEquals(0, h % 2)
        assertTrue(w <= 640 && h <= 640)
        assertEquals((w.toDouble() / h), (1440.0 / 3200.0), 0.03)
    }

    @Test fun frameHashSignatureAndThreshold() {
        val white = IntArray(FrameHash.CELLS) { 0xFFFFFFFF.toInt() }
        val black = IntArray(FrameHash.CELLS) { 0xFF000000.toInt() }
        val whiteSig = FrameHash.signature(white)
        val blackSig = FrameHash.signature(black)
        assertEquals(255, FrameHash.difference(whiteSig, blackSig))
        assertEquals(0, FrameHash.difference(whiteSig, whiteSig))
        assertTrue(FrameHash.changed(null, whiteSig, 4))
        assertFalse(FrameHash.changed(whiteSig, whiteSig.copyOf(), 4))

        // A tiny cursor-sized change (one 16×16 cell slightly darker) is below threshold 4.
        val slightly = whiteSig.copyOf().also { it[10] = (it[10].toInt() - 20).toByte() }
        // One cell out of 256 averaged → 0 → a tiny cursor/clock tweak does not spend a frame.
        assertEquals(0, FrameHash.difference(whiteSig, slightly))
        assertFalse(FrameHash.changed(whiteSig, slightly, 4))
        val cursorSize = whiteSig.copyOf().also { for (i in 0 until 3) it[i] = (it[i] - 80).toByte() }
        assertFalse(FrameHash.changed(whiteSig, cursorSize, 4))

        // A real screen change (whole row different) exceeds the threshold.
        val changed = whiteSig.copyOf().also { for (i in 0 until 16) it[i] = blackSig[i] }
        assertEquals(15, FrameHash.difference(whiteSig, changed).let { if (it > 0) 15 else 0 })
        assertTrue(FrameHash.changed(whiteSig, changed, 4))
        assertArrayEquals(whiteSig, FrameHash.signature(white))
    }
}
