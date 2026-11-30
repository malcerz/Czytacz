package pl.czytacz.tts

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Process
import android.os.SystemClock
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CancellationException

data class BenchmarkResult(val label: String, val seconds: Double, val audioSeconds: Double,
                           val powerW: Double?, val energyMwh: Double?, val energyCounterMwh: Double?,
                           val cpuMs: Long, val tempStart: Double?, val tempEnd: Double?,
                           val runs: Int, val powerSamples: Int) {
    fun report(): String {
        fun n(x: Double?) = x?.let { String.format(Locale.US, "%.2f",it) } ?: "n/d"
        val energyPerMinute = energyMwh?.let { it * 60 / audioSeconds }
        return "$label · ET " + pl.czytacz.BuildConfig.ET_VERSION +
            "\nSynteza: " + n(seconds) + " s, audio: " + n(audioSeconds) + " s, " + n(audioSeconds/seconds) + "× realtime (" + runs + " cykli)" +
            "\nŚrednia moc telefonu: " + n(powerW) + " W; energia: " + n(energyMwh) + " mWh" +
            "\nEnergia/min audio: " + n(energyPerMinute) + " mWh (próbki prądu: $powerSamples)" +
            "\nLicznik energii baterii: " + n(energyCounterMwh) + " mWh; CPU procesu/procesów: " + n(cpuMs/1000.0) + " s" +
            "\nTemperatura baterii: " + n(tempStart) + " → " + n(tempEnd) + " °C"
    }
}

internal object TtsBenchmark {
    private val texts = listOf(
        "Wczesnym rankiem miasto budziło się powoli. Nad dachami pojawiło się pierwsze światło.",
        "Przez otwarte okno wpadał chłodny wiatr, a w oddali słychać było śpiew ptaków.",
        "Podróżnik zatrzymał się na chwilę, spojrzał na mapę i ruszył dalej w stronę lasu."
    )
    private data class Battery(val voltage: Double?, val temp: Double?, val plugged: Boolean)
    private fun battery(c: Context): Battery {
        val i = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val v = i?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val t = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        return Battery(v.takeIf { it in 2000..6000 }?.div(1000.0), t.takeIf { it in -300..900 }?.div(10.0),
            (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1) != 0)
    }
    private fun energy(bm: BatteryManager): Long? = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER).takeIf { it > 0 }
    fun run(c: Context, label: String, cancelled: () -> Boolean,
            generate: (String, () -> Boolean) -> Synthesized?): BenchmarkResult {
        require(!battery(c).plugged) { "Odłącz ładowarkę przed benchmarkiem" }
        fun checkCancelled() { if (cancelled()) throw CancellationException() }
        fun render(text: String): Synthesized {
            checkCancelled()
            val a = generate(text,cancelled)
            checkCancelled()
            require(a != null && a.samples.isNotEmpty() && a.sampleRate > 0) { "Silnik nie wygenerował dźwięku" }
            return a
        }
        // Warm up outside the measured interval (model initialization is also excluded).
        render(texts.first())
        val bm = c.getSystemService(BatteryManager::class.java)
        val startBat = battery(c)
        require(!startBat.plugged) { "Odłącz ładowarkę" }
        val e0 = energy(bm)
        val stop = AtomicBoolean(false)
        val samples = mutableListOf<Pair<Long,Double>>()
        var connected = false
        val sampler = Thread {
            while (!stop.get()) {
                val b = battery(c)
                if (b.plugged) connected = true
                val ua = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                if (!b.plugged && ua in -20_000_000L..-1L && b.voltage != null) {
                    samples.add(SystemClock.elapsedRealtimeNanos() to (-ua/1_000_000.0*b.voltage))
                }
                try { Thread.sleep(500) } catch (_: InterruptedException) { break }
            }
        }
        var audioSeconds = 0.0
        var workerCpu = 0L
        var runs = 0
        val start = SystemClock.elapsedRealtimeNanos()
        val cpu0 = Process.getElapsedCpuTime()
        sampler.start()
        val end: Long
        val cpuEnd: Long
        try {
            // Fixed corpus; repeat complete cycles for >=45 s, at most 30 cycles.
            do {
                for (text in texts) {
                    val a = render(text)
                    audioSeconds += a.samples.size.toDouble()/a.sampleRate
                    workerCpu += a.workerCpuMs
                }
                runs++
            } while (runs < 30 && (SystemClock.elapsedRealtimeNanos()-start) < 45_000_000_000L)
            end = SystemClock.elapsedRealtimeNanos()
            cpuEnd = Process.getElapsedCpuTime()
        } finally {
            stop.set(true)
            sampler.interrupt()
            sampler.join()
        }
        val last = battery(c)
        require(!connected && !last.plugged) { "Podczas benchmarku podłączono ładowarkę" }
        val duration = (end-start)/1e9
        val s = samples.filter { it.first in start..end }
        val coverage = if (s.size >= 2) (s.last().first-s.first().first)/1e9 else 0.0
        val watts = if (s.size >= 3 && coverage >= duration*0.75 && s.zipWithNext().all { (a,b) -> b.first-a.first <= 2_000_000_000L }) {
            s.zipWithNext().sumOf { (a,b) -> (a.second+b.second)*0.5*(b.first-a.first)/1e9 }/coverage
        } else null
        val e1 = energy(bm)
        val counter = if (e0 != null && e1 != null && e0 > e1) (e0-e1)/1_000_000.0 else null
        return BenchmarkResult(label,duration,audioSeconds,watts,watts?.let { it*duration/3.6 },counter,
            cpuEnd-cpu0+workerCpu,startBat.temp,last.temp,runs,s.size)
    }
}
