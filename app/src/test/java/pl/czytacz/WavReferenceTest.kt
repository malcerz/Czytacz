package pl.czytacz

import org.junit.Assert.*
import org.junit.Test
import pl.czytacz.tts.WavReference
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavReferenceTest {
    @Test fun stereoPcmAndResample() {
        val rate = 8000; val frames = rate*3; val length = frames*4
        val buf = ByteBuffer.allocate(44+length).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray()).putInt(36+length).put("WAVEfmt ".toByteArray()).putInt(16)
        buf.putShort(1).putShort(2).putInt(rate).putInt(rate*4).putShort(4).putShort(16)
        buf.put("data".toByteArray()).putInt(length)
        repeat(frames) { buf.putShort(8192).putShort(16384) }
        val clip = WavReference.read(buf.array().inputStream())
        assertEquals(rate, clip.rate)
        assertEquals(0.375f, clip.samples[0], 0.0001f)
        val resampled = WavReference.resample(clip.samples, rate, 24000)
        assertEquals(72000, resampled.size)
        assertEquals(0.375f, resampled[100], 0.0001f)
    }
    @Test fun rejectsBadWav() {
        assertThrows(IllegalArgumentException::class.java) { WavReference.read(ByteArray(20).inputStream()) }
    }
}
