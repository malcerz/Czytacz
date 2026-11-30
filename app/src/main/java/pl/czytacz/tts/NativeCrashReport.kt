package pl.czytacz.tts

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.ByteArrayOutputStream

/** Read only abort text and the crashing thread's backtrace from Android's tombstone protobuf.
 * Do not export raw memory, registers, other threads, file descriptors, or unrelated system logs.
 * Schema: AOSP system/core/debuggerd/proto/tombstone.proto.
 */
internal object NativeCrashReport {
    private const val LIMIT = 8 * 1024 * 1024
    private data class Field(val number: Int, val value: Long = 0, val bytes: ByteArray? = null)
    private fun fields(data: ByteArray, keep: Set<Int>): List<Field> {
        var p = 0
        fun varint(): Long {
            var v = 0L
            for (shift in 0..63 step 7) {
                require(p < data.size)
                val b = data[p++].toInt() and 255
                v = v or ((b and 127).toLong() shl shift)
                if (b and 128 == 0) return v
            }
            error("Invalid protobuf varint")
        }
        val out = ArrayList<Field>()
        while (p < data.size) {
            val tag = varint()
            val n = (tag ushr 3).toInt()
            require(n > 0)
            when ((tag and 7).toInt()) {
                0 -> { val value = varint(); if (n in keep) out += Field(n, value) }
                1 -> { require(data.size - p >= 8); p += 8 }
                2 -> {
                    val len = varint()
                    require(len in 0L..(data.size-p).toLong())
                    val end = p + len.toInt()
                    if (n in keep) out += Field(n, bytes = data.copyOfRange(p,end))
                    p = end
                }
                5 -> { require(data.size - p >= 4); p += 4 }
                else -> error("Unsupported protobuf wire type")
            }
        }
        return out
    }
    private fun List<Field>.number(n: Int) = firstOrNull { it.number == n }?.value
    private fun List<Field>.string(n: Int) = firstOrNull { it.number == n }?.bytes?.toString(Charsets.UTF_8).orEmpty()
    internal fun summarize(data: ByteArray): String {
        val top = fields(data, setOf(6,14,16))
        val tid = top.number(6)
        val abort = top.string(14)
        val lines = mutableListOf<String>()
        if (abort.isNotBlank()) lines += "Abort: " + abort.take(3000)
        val thread = top.filter { it.number == 16 }.firstNotNullOfOrNull { item ->
            val entry = fields(item.bytes ?: return@firstNotNullOfOrNull null, setOf(1,2))
            if (entry.number(1) == tid) entry.firstOrNull { it.number == 2 }?.bytes else null
        }
        if (thread != null) {
            fields(thread,setOf(4)).take(24).forEachIndexed { index, field ->
                val frame = fields(field.bytes ?: return@forEachIndexed,setOf(1,4,6,8))
                val pc = frame.number(1)?.toString(16).orEmpty()
                val lib = frame.string(6).substringAfterLast('/')
                val function = frame.string(4).take(300)
                val build = frame.string(8).take(64)
                lines += "#$index $lib pc=$pc $function build=$build"
            }
        }
        return lines.joinToString("\n").ifBlank { "Brak tekstu abort/backtrace w tombstone." }
    }

    fun describe(info: ApplicationExitInfo): String {
        if (Build.VERSION.SDK_INT < 31) return "Tombstone wymaga Androida 12."
        if (info.reason != ApplicationExitInfo.REASON_CRASH_NATIVE) return "Nie jest to awaria natywna."
        return runCatching {
            val data = info.traceInputStream?.use { input ->
                val out = ByteArrayOutputStream()
                val b = ByteArray(16384)
                while (true) {
                    val n = input.read(b)
                    if (n < 0) break
                    require(out.size() + n <= LIMIT) { "Tombstone przekracza limit" }
                    out.write(b,0,n)
                }
                out.toByteArray()
            } ?: return "Android nie udostępnił jeszcze tombstone. Użyj przycisku raportu po awarii."
            summarize(data)
        }.getOrElse { "Nie można odczytać tombstone: " + (it.message ?: it.javaClass.simpleName) }
    }
    fun latest(context: Context): String {
        val header = "Czytacz " + pl.czytacz.BuildConfig.VERSION_NAME + " · ET " +
            pl.czytacz.BuildConfig.ET_VERSION + " · " + Build.MODEL + " · Android " + Build.VERSION.RELEASE
        if (Build.VERSION.SDK_INT < 31) return header + "\nTombstone wymaga Androida 12."
        return runCatching {
            val am = context.getSystemService(ActivityManager::class.java)
            val exit = am.getHistoricalProcessExitReasons(context.packageName,0,20)
                .firstOrNull { it.processName == context.packageName + ":reverb" &&
                    it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE }
            if (exit == null) header + "\nBrak zarejestrowanej awarii natywnej Reverb."
            else header + "\nCzas awarii: " + java.util.Date(exit.timestamp) +
                "\nStatus: " + exit.status + "\n" + describe(exit)
        }.getOrElse { header + "\n" + (it.message ?: it.javaClass.simpleName) }
    }
}
