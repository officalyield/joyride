package inc.`fun`.joyride.skydive

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log

/**
 * Pure speakerphone routing policy (JVM-testable).
 * The session should force the built-in loudspeaker ONLY when no Bluetooth/wired/USB/BLE headset is
 * available for communication — connected headsets always win.
 */
object AudioRoutePolicy {
    private val EXTERNAL_HEADSET_TYPES = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_HEARING_AID,
    )

    fun isExternalHeadset(type: Int): Boolean = type in EXTERNAL_HEADSET_TYPES

    /** True when no external headset is present → force speakerphone output instead of the earpiece. */
    fun shouldForceSpeaker(availableDeviceTypes: Iterable<Int>): Boolean =
        availableDeviceTypes.none { isExternalHeadset(it) }
}

/**
 * Shared voice-audio router for all three engines (paid WebRTC, free Bidi WebSocket, OpenRouter TTS).
 *
 *  - Sets MODE_IN_COMMUNICATION and requests transient voice-communication audio focus so hardware AEC
 *    works and the system stops treating the session as plain media.
 *  - API 31+: picks BUILTIN_SPEAKER via `setCommunicationDevice()` when no external headset is present
 *    (also sets the legacy `isSpeakerphoneOn` flag as a belt-and-braces fallback on One UI).
 *    API < 31: sets `isSpeakerphoneOn = true` only when no headset is connected.
 *  - Restores the previous mode / speakerphone / communication device / audio focus in [stop].
 */
internal class AudioRouter(context: Context) {
    companion object {
        private const val TAG = "Joyride"
    }

    private val app = context.applicationContext
    private val manager: AudioManager? = app.getSystemService(AudioManager::class.java)

    private var savedMode: Int? = null
    private var savedSpeakerphone: Boolean? = null
    private var focusRequest: AudioFocusRequest? = null
    private var applied = false

    /** Starts communication audio + speakerphone routing. Call when a voice session starts. */
    @Synchronized
    fun start() {
        val am = manager ?: return
        if (!applied) {
            savedMode = am.mode
            savedSpeakerphone = isSpeakerphone(am)
            applied = true
        }
        requestFocus(am)
        applyRoute(am)
    }

    /** Re-applies the speaker route after playback/record starts or after a WebRTC reconnect. */
    @Synchronized
    fun reapply() {
        val am = manager ?: return
        if (!applied) {
            start()
            return
        }
        applyRoute(am)
    }

    /** Restores audio mode, speakerphone, communication device and audio focus cleanly on session end. */
    @Synchronized
    fun stop() {
        val am = manager ?: return
        if (!applied) return
        applied = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { am.clearCommunicationDevice() }
        } else {
            val spk = savedSpeakerphone
            if (spk != null) setSpeakerphone(am, spk)
        }
        val mode = savedMode
        if (mode != null) runCatching { am.mode = mode }
        val spk = savedSpeakerphone
        if (spk != null) setSpeakerphone(am, spk)
        focusRequest?.let { req -> runCatching { am.abandonAudioFocusRequest(req) } }
        focusRequest = null
        savedMode = null
        savedSpeakerphone = null
    }

    private fun requestFocus(am: AudioManager) {
        if (focusRequest != null) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { }
            .build()
        focusRequest = request
        val result = runCatching { am.requestAudioFocus(request) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        Log.i(TAG, "AudioRouter: audio focus request=$result")
    }

    private fun applyRoute(am: AudioManager) {
        // Communication mode is what enables hardware AEC/reference routing and the speakerphone path.
        runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
            .onFailure { Log.w(TAG, "AudioRouter: setMode failed (${it.javaClass.simpleName})") }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = runCatching { am.availableCommunicationDevices }.getOrDefault(emptyList())
            val types = devices.map { it.type }
            if (!AudioRoutePolicy.shouldForceSpeaker(types)) {
                // Wired / Bluetooth / USB headset connected → respect it, drop any forced speaker override.
                runCatching { am.clearCommunicationDevice() }
                setSpeakerphone(am, false)
                Log.i(TAG, "AudioRouter: external headset connected → keeping headset route (types=$types)")
                return
            }
            val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            val setOk = speaker?.let { dev ->
                runCatching { am.setCommunicationDevice(dev) }.getOrDefault(false)
            } ?: false
            // Belt-and-braces for One UI: also set the legacy speakerphone flag.
            setSpeakerphone(am, true)
            Log.i(TAG, "AudioRouter: speakerphone ON (setCommunicationDevice=$setOk)")
        } else {
            val devices = runCatching {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) + am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            }.getOrDefault(emptyArray())
            val force = AudioRoutePolicy.shouldForceSpeaker(devices.map { it.type })
            setSpeakerphone(am, force)
            Log.i(TAG, "AudioRouter: legacy speakerphone=$force")
        }
    }

    @Suppress("DEPRECATION")
    private fun isSpeakerphone(am: AudioManager): Boolean = runCatching { am.isSpeakerphoneOn }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun setSpeakerphone(am: AudioManager, on: Boolean) {
        runCatching { am.isSpeakerphoneOn = on }
    }
}
