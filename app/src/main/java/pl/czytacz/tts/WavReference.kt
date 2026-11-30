package pl.czytacz.tts

import java.io.InputStream
import java.io.ByteArrayOutputStream
import kotlin.math.*

internal object WavReference {
    data class Clip(val samples: FloatArray, val rate: Int)
    private const val MAX_BYTES = 48 * 1024 * 1024
    fun read(input: InputStream): Clip {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            require(n <= MAX_BYTES - out.size()) { "Plik WAV jest zbyt duży" }
            out.write(buf, 0, n)
        }
        val b = out.toByteArray()
        fun u8(i: Int) = b[i].toInt() and 255
        fun u16(i: Int) = u8(i) or (u8(i+1) shl 8)
        fun u32(i: Int): Long = u16(i).toLong() or (u16(i+2).toLong() shl 16)
        fun tag(i: Int, s: String) = i >= 0 && i <= b.size - s.length && s.indices.all { u8(i+it) == s[it].code }
        require(b.size >= 12 && tag(0,"RIFF") && tag(8,"WAVE")) { "Wybierz plik RIFF WAV" }
        var fmt = -1; var fmtSize = 0; var data = -1; var dataSize = 0
        var pos = 12
        while (pos <= b.size - 8) {
            val len = u32(pos+4)
            require(len <= b.size - pos - 8) { "Uszkodzony WAV" }
            val n = len.toInt()
            if (tag(pos,"fmt ")) { fmt = pos + 8; fmtSize = n }
            if (tag(pos,"data") && data < 0) { data = pos + 8; dataSize = n }
            pos += 8 + n + (n and 1)
        }
        require(fmt >= 0 && fmtSize >= 16 && data >= 0) { "Brak danych PCM WAV" }
        var format = u16(fmt)
        if (format == 0xfffe && fmtSize >= 40) format = u16(fmt+24)
        val channels = u16(fmt+2)
        val rate = u32(fmt+4).toInt()
        val align = u16(fmt+12)
        val bits = u16(fmt+14)
        require(channels in 1..8 && rate in 8000..192000 && ((format == 1 && bits in listOf(8,16,24,32)) || (format == 3 && bits == 32))) { "Nieobsługiwany format PCM WAV" }
        val stride = bits / 8
        require(align == channels * stride && dataSize % align == 0) { "Nieprawidłowe ramki WAV" }
        val frames = dataSize / align
        require(frames.toLong() >= rate.toLong()*3 && frames.toLong() <= rate.toLong()*20) { "Próbka musi mieć 3–20 sekund" }
        val mono = FloatArray(frames) { i ->
            var sum = 0.0
            for (c in 0 until channels) {
                val p = data+i*align+c*stride
                val x = when {
                    format == 3 -> Float.fromBits(u32(p).toInt()).toDouble()
                    bits == 8 -> (u8(p)-128)/128.0
                    bits == 16 -> u16(p).toShort()/32768.0
                    bits == 24 -> ((u8(p) or (u8(p+1) shl 8) or (u8(p+2) shl 16)) shl 8)/2147483648.0
                    else -> u32(p).toInt()/2147483648.0
                }
                require(x.isFinite()) { "Nieprawidłowa próbka WAV" }
                sum += x.coerceIn(-1.0,1.0)
            }
            (sum/channels).toFloat()
        }
        require(mono.maxOf { abs(it) } > 0.001f) { "Nagranie jest niemal bezgłośne" }
        return Clip(mono, rate)
    }
    fun resample(input: FloatArray, source: Int, target: Int): FloatArray {
        if (source == target) return input.copyOf()
        val ratio = source.toDouble()/target
        val cutoff = min(1.0, 1.0/ratio)*0.94
        val radius = ceil(16/cutoff).toInt()
        return FloatArray((input.size/ratio).roundToInt()) { i ->
            val t = i*ratio
            val center = floor(t).toInt()
            var value = 0.0; var weight = 0.0
            for (j in max(0,center-radius+1)..min(input.lastIndex,center+radius)) {
                val d = t-j
                if (abs(d)>=radius) continue
                val x = PI*d*cutoff
                val w = cutoff*(if (abs(x)<1e-10) 1.0 else sin(x)/x)*(0.5+0.5*cos(PI*d/radius))
                value += input[j]*w; weight += w
            }
            (if (abs(weight)>1e-9) value/weight else 0.0).coerceIn(-1.0,1.0).toFloat()
        }
    }
}
