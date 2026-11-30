package pl.czytacz.tts

import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File
import java.util.concurrent.TimeUnit

/** Capture diagnostics from this app's own native worker, never the whole device log. */
internal object BackendReport {
    private const val REPORT = "reverb-backend-report.txt"

    fun capture(context: Context, error: String, cause: Throwable) {
        val temp = File(context.cacheDir, "reverb-backend-log.tmp")
        var process: java.lang.Process? = null
        try {
            val head = buildString {
                appendLine("Czytacz " + pl.czytacz.BuildConfig.VERSION_NAME + " · ET " + pl.czytacz.BuildConfig.ET_VERSION)
                appendLine("SoC: " + if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE)
                appendLine("Model: " + Build.MODEL + " · Android " + Build.VERSION.RELEASE)
                appendLine("PID: " + Process.myPid())
                appendLine("Błąd: " + error)
                appendLine("ADSP_LIBRARY_PATH: " + System.getenv("ADSP_LIBRARY_PATH"))
                appendLine("Biblioteki: " + File(context.applicationInfo.nativeLibraryDir).list()?.filter {
                    it.contains("Qnn",true) || it.contains("executorch",true)
                }?.sorted()?.joinToString())
                appendLine("DSP: " + File(context.filesDir,"qnn-dsp").listFiles()?.joinToString { it.name + " (" + it.length() + " B)" })
                appendLine(cause.stackTraceToString().take(5000))
            }
            File(context.cacheDir, REPORT).writeText(head)
            process = ProcessBuilder("/system/bin/logcat", "-d", "--pid=" + Process.myPid(), "-t", "500", "-v", "brief")
                .redirectErrorStream(true).redirectOutput(temp).start()
            val complete = process.waitFor(4, TimeUnit.SECONDS)
            if (!complete) process.destroyForcibly()
            val raw = temp.inputStream().buffered().use { input ->
                val out = java.io.ByteArrayOutputStream()
                val b = ByteArray(4096)
                while (out.size() < 524288) {
                    val n = input.read(b,0,minOf(b.size,524288-out.size()))
                    if (n < 0) break
                    out.write(b,0,n)
                }
                out.toString("UTF-8")
            }
            val lines = raw.lineSequence().filter {
                it.contains("QNN",true) || it.contains("HTP",true) || it.contains("FastRPC",true) ||
                    it.contains("fastrpc",true) || it.contains("ExecuTorch",true) ||
                    it.contains("CzytaczReverb",true) || it.contains("Vulkan",true) ||
                    it.startsWith("E/") || it.startsWith("F/")
            }.toList().takeLast(140).joinToString("\n").takeLast(24000)
            File(context.cacheDir, REPORT).appendText("\nLog natywny własnego procesu:\n" +
                lines.ifBlank { "Brak dostępnych wpisów QNN/ExecuTorch. Wymagany adb logcat." })
        } catch (e: Exception) {
            runCatching { File(context.cacheDir, REPORT).appendText("\nNie udało się odczytać logcat: " + e.message) }
        } finally {
            process?.destroy()
            temp.delete()
        }
    }

    fun latest(context: Context): String =
        runCatching { File(context.cacheDir, REPORT).readText().take(32000) }.getOrElse {
            "Brak zapisanego raportu backendu. Najpierw uruchom próbkę."
        }
}
