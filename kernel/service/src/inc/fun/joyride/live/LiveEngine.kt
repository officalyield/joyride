package inc.`fun`.joyride.live

/** Common contract for the primary Gemini Live WebRTC engine and the OpenRouter :free fallback. */
internal interface LiveEngine : AutoCloseable {
    val muted: Boolean
    val isReady: Boolean
    fun connect()
    fun setMicrophoneMuted(value: Boolean)
    /** Gated on-demand JPEG frame (raw < 48 KiB); the engine decides how to attach it to the model call. */
    fun sendVideoFrame(jpeg: ByteArray): Boolean
    fun sendInputText(text: String): Boolean
}
