package inc.`fun`.joyride.live

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/** Pure helpers for the OpenRouter free fallback's optional native-audio attachment (16 kHz PCM16 → WAV). */
object OpenRouterAudio {
    const val SAMPLE_RATE = 16_000
    const val BYTES_PER_SAMPLE = 2

    /** Fixed-size circular byte buffer keeping the most recent mic audio (default 12 s of 16 kHz PCM16). */
    class PcmRingBuffer(capacityBytes: Int = SAMPLE_RATE * BYTES_PER_SAMPLE * 12) {
        private val buffer = ByteArray(capacityBytes.coerceAtLeast(4))
        private var writePos = 0
        private var filled = 0

        val size: Int
            @Synchronized get() = filled

        @Synchronized
        fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
            var remaining = length.coerceAtMost(bytes.size - offset)
            var source = offset
            while (remaining > 0) {
                val chunk = minOf(remaining, buffer.size - writePos)
                System.arraycopy(bytes, source, buffer, writePos, chunk)
                writePos = (writePos + chunk) % buffer.size
                source += chunk
                remaining -= chunk
                filled = minOf(buffer.size, filled + chunk)
            }
        }

        @Synchronized
        fun lastBytes(maxBytes: Int): ByteArray {
            val count = minOf(maxBytes.coerceAtLeast(0), filled)
            val out = ByteArray(count)
            if (count == 0) return out
            val start = ((writePos - count) % buffer.size + buffer.size) % buffer.size
            val first = minOf(count, buffer.size - start)
            System.arraycopy(buffer, start, out, 0, first)
            if (first < count) System.arraycopy(buffer, 0, out, first, count - first)
            return out
        }

        @Synchronized
        fun clear() {
            writePos = 0
            filled = 0
        }
    }

    /** Wraps raw little-endian PCM16 mono in a standard 44-byte RIFF/WAVE header. */
    fun wavFromPcm16(pcm: ByteArray, sampleRate: Int = SAMPLE_RATE, channels: Int = 1): ByteArray {
        val blockAlign = channels * BYTES_PER_SAMPLE
        // A PCM16 frame is 2 bytes: drop a trailing odd byte so the data chunk stays frame-aligned.
        val dataSize = pcm.size - (pcm.size % blockAlign)
        val byteRate = sampleRate * blockAlign
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }.array()
        return if (dataSize == pcm.size) header + pcm else header + pcm.copyOfRange(0, dataSize)
    }

    fun wavBase64(pcm: ByteArray, sampleRate: Int = SAMPLE_RATE): String =
        Base64.getEncoder().encodeToString(wavFromPcm16(pcm, sampleRate))

    /** OpenRouter/OpenAI-compatible input_audio content part. */
    fun audioPart(wavBase64: String): JSONObject = JSONObject()
        .put("type", "input_audio")
        .put("input_audio", JSONObject().put("data", wavBase64).put("format", "wav"))

    fun imagePart(jpegBase64: String): JSONObject = JSONObject()
        .put("type", "image_url")
        .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$jpegBase64"))

    fun textPart(text: String): JSONObject = JSONObject().put("type", "text").put("text", text)
}
