package inc.`fun`.joyride.live

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenRouterAudioTest {
    @Test fun ringBufferKeepsOnlyTheMostRecentBytesAcrossWraps() {
        val ring = OpenRouterAudio.PcmRingBuffer(capacityBytes = 10)
        ring.write(byteArrayOf(1, 2, 3, 4))
        assertEquals(4, ring.size)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), ring.lastBytes(10))
        ring.write(byteArrayOf(5, 6, 7, 8, 9, 10, 11, 12))
        assertEquals(10, ring.size)
        // Last 10 bytes written: 3..12
        assertArrayEquals(byteArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 12), ring.lastBytes(10))
        assertArrayEquals(byteArrayOf(9, 10, 11, 12), ring.lastBytes(4))
        assertEquals(0, ring.lastBytes(0).size)
        ring.clear()
        assertEquals(0, ring.size)
        assertArrayEquals(ByteArray(0), ring.lastBytes(10))
    }

    @Test fun wavHeaderIsValidRiffWavePcm16() {
        val pcm = ByteArray(3200) { (it % 256).toByte() } // 100 ms of 16 kHz PCM16
        val wav = OpenRouterAudio.wavFromPcm16(pcm)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        fun leInt(offset: Int): Int =
            (wav[offset].toInt() and 0xff) or ((wav[offset + 1].toInt() and 0xff) shl 8) or
                ((wav[offset + 2].toInt() and 0xff) shl 16) or ((wav[offset + 3].toInt() and 0xff) shl 24)
        fun leShort(offset: Int): Int = (wav[offset].toInt() and 0xff) or ((wav[offset + 1].toInt() and 0xff) shl 8)
        assertEquals(36 + pcm.size, leInt(4))
        assertEquals(1, leShort(20)) // PCM
        assertEquals(1, leShort(22)) // mono
        assertEquals(16_000, leInt(24))
        assertEquals(32_000, leInt(28)) // byte rate
        assertEquals(2, leShort(32)) // block align
        assertEquals(16, leShort(34))
        assertEquals(pcm.size, leInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
        val b64 = OpenRouterAudio.wavBase64(pcm)
        assertTrue(b64.startsWith("UklGR"))
    }

    @Test fun multimodalPartsUseOpenRouterShapes() {
        val img = OpenRouterAudio.imagePart("abc")
        assertEquals("image_url", img.getString("type"))
        assertEquals("data:image/jpeg;base64,abc", img.getJSONObject("image_url").getString("url"))
        val audio = OpenRouterAudio.audioPart("xyz")
        assertEquals("input_audio", audio.getString("type"))
        assertEquals("wav", audio.getJSONObject("input_audio").getString("format"))
        assertEquals("xyz", audio.getJSONObject("input_audio").getString("data"))
        val text = OpenRouterAudio.textPart("안녕")
        assertEquals("text", text.getString("type"))
        assertEquals("안녕", text.getString("text"))
    }
}
