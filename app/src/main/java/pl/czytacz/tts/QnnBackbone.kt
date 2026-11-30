package pl.czytacz.tts

import org.pytorch.executorch.EValue
import org.pytorch.executorch.Module
import org.pytorch.executorch.Tensor
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/** Read only the static input shapes from the PTE execution-plan metadata.
 * Schema: ExecuTorch program.fbs (Program.execution_plan, ExecutionPlan.values/inputs).
 * This avoids guessing the compiled QNN prefix size or step buckets. */
internal object PteShapes {
    data class Method(val name: String, val shapes: List<IntArray>)
    fun read(file: File): List<Method> = RandomAccessFile(file, "r").use { raf ->
        require(raf.length() in 8..Int.MAX_VALUE.toLong()) { "Nieprawidłowy rozmiar PTE" }
        val buf = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length()).order(ByteOrder.LITTLE_ENDIAN)
        parse(buf)
    }
    fun parse(b: ByteBuffer): List<Method> {
        require(b.capacity() >= 8 && (4..7).map { b.get(it).toInt().toChar() }.joinToString("") == "ET12") { "Nieznany format PTE" }
        fun field(table: Int, index: Int): Int {
            val v = table - b.getInt(table)
            val n = b.getShort(v).toInt() and 65535
            if (4+index*2+2 > n) return -1
            val offset = b.getShort(v+4+index*2).toInt() and 65535
            return if (offset == 0) -1 else table+offset
        }
        fun indirect(p: Int): Int { require(p >= 0); return p + b.getInt(p) }
        fun vector(table: Int, index: Int): Int = indirect(field(table,index))
        fun size(v: Int): Int = b.getInt(v).also { require(it in 0..1_000_000) }
        fun item(v: Int, i: Int): Int { require(i in 0 until size(v)); return v+4+4*i }
        val plans = vector(b.getInt(0),1)
        require(size(plans) in 1..128)
        return (0 until size(plans)).mapNotNull { i ->
            val plan = indirect(item(plans,i))
            val n = indirect(field(plan,0)); val len = size(n)
            require(len in 1..128)
            val name = ByteArray(len).also { bytes -> for (j in bytes.indices) bytes[j] = b.get(n+4+j) }.toString(Charsets.UTF_8)
            if (name != "prefill" && !name.startsWith("step")) return@mapNotNull null
            val values = vector(plan,2); val inputs = vector(plan,3)
            require(size(inputs) <= 128)
            val shapes = (0 until size(inputs)).map { j ->
                val value = indirect(item(values,b.getInt(item(inputs,j))))
                val type = field(value,0)
                require(type >= 0 && b.get(type).toInt() == 5) { "QNN wymaga wejść tensorowych" }
                val tensor = indirect(field(value,1))
                val dims = vector(tensor,2)
                require(size(dims) in 1..8)
                IntArray(size(dims)) { k -> b.getInt(item(dims,k)).also { require(it in 1..65536) } }
            }
            Method(name,shapes)
        }
    }
}

/** Adapt the static INT32 / FP16 bucketed Reverb export to the existing sampler.
 * Reference layout and pass protocol documented by the upstream Reverb backbone.
 * No CPU fallback is selected automatically. */
internal class QnnBackbone(private val module: Module, file: File) {
    data class Pass(val conf: FloatArray, val best: LongArray, val held: FloatArray)
    private data class Bucket(val name: String, val frames: Int)
    private val methods = PteShapes.read(file)
    private val prefill = methods.single { it.name == "prefill" }.shapes
    private val prefix = prefill[0].single()
    private val half = prefix / 2
    private val buckets = methods.filter { it.name.startsWith("step") }.map {
        require(it.shapes.size == 51 && it.shapes[0].size == 2 && it.shapes[0][0] == 8) { "Niezgodna metoda QNN: " + it.name }
        val frames = it.shapes[0][1]
        require(frames in 1..2048 && it.shapes.last().contentEquals(intArrayOf(frames,4,1024))) { "Niezgodny rozmiar QNN" }
        Bucket(it.name,frames)
    }.sortedBy { it.frames }
    init {
        require(prefill.size == 3 && prefix in 2..2048 && prefix % 2 == 0 &&
            prefill[1].contentEquals(intArrayOf(8,prefix)) && prefill[2].contentEquals(intArrayOf(2)) && buckets.isNotEmpty()) { "Niezgodny prefill QNN" }
    }
    val maxPrompt: Int get() = half
    val maxFrames: Int get() = buckets.last().frames
    private fun ints(data: IntArray,vararg dims: Long) = EValue.from(Tensor.fromBlob(data,dims))
    fun open(ids: LongArray, ref: LongArray, frames: Int): Session {
        val references = ref.size/8
        require(ids.size <= half && references <= half) { "QNN: prompt lub głos przekracza limit $half tokenów/ramek" }
        val bucket = buckets.firstOrNull { it.frames >= frames } ?: error("QNN: długość przekracza limit " + buckets.last().frames)
        val prompt = IntArray(prefix)
        ids.forEachIndexed { i,v -> prompt[i] = v.toInt() }
        val reference = IntArray(8*prefix)
        for (c in 0 until 8) for (i in 0 until references) reference[c*prefix+half+i] = ref[c*references+i].toInt()
        android.util.Log.i("CzytaczReverb", "QNN prefill: INT32[$prefix], INT32[8,$prefix], INT32[2]; lengths=${ids.size},$references; bucket=${bucket.name}")
        val out = module.execute("prefill",ints(prompt,prefix.toLong()),ints(reference,8,prefix.toLong()),ints(intArrayOf(ids.size,references),2))
        require(out.size == 48) { "QNN: nieprawidłowy cache prefill" }
        // Copy FP16 cache out of native method-owned memory before later execute calls.
        val cache = out.map { e ->
            val t = e.toTensor()
            require(t.shape().contentEquals(longArrayOf(6,prefix.toLong(),128))) { "QNN: nieprawidłowy tensor cache" }
            EValue.from(Tensor.fromBlob(t.dataAsShortArray,t.shape()))
        }.toTypedArray()
        return Session(bucket.name,bucket.frames,frames,ids.size,references,cache)
    }
    inner class Session(private val method: String, private val padded: Int, private val frames: Int,
                        private val ids: Int, private val refs: Int, private val cache: Array<EValue>) {
        private var logits = ShortArray(padded*4*1024)
        private fun run(tokens: LongArray, lean: Int): Array<EValue> {
            val x = IntArray(8*padded) { 1024 }
            for (c in 0 until 8) for (i in 0 until frames) x[c*padded+i] = tokens[c*frames+i].toInt()
            val prior = if (lean == 0) ShortArray(logits.size) else logits
            val output = module.execute(method,ints(x,8,padded.toLong()),*cache,
                ints(intArrayOf(ids,refs,frames,lean),4),
                EValue.from(Tensor.fromBlob(prior,longArrayOf(padded.toLong(),4,1024))))
            require(output.size == 5) { "QNN: nieprawidłowa liczba wyjść" }
            logits = output[4].toTensor().dataAsShortArray
            require(logits.size == padded*4*1024)
            return output
        }
        fun step(tokens: LongArray): Pass {
            val y = run(tokens,0)
            val c = y[0].toTensor().dataAsFloatArray
            val p = y[1].toTensor().dataAsIntArray
            val h = y[2].toTensor().dataAsFloatArray
            require(c.size == 2*padded && p.size == c.size && h.size == c.size)
            fun index(i: Int) = (i/frames)*padded+i%frames
            return Pass(FloatArray(2*frames){c[index(it)]},LongArray(2*frames){p[index(it)].toLong()},FloatArray(2*frames){h[index(it)]})
        }
        fun polish(tokens: LongArray) {
            fun take(y: Array<EValue>, from: Int, to: Int) {
                val fine = y[3].toTensor().dataAsIntArray
                require(fine.size == 6*padded)
                for(c in from until to) for(i in 0 until frames) tokens[(c+2)*frames+i] = fine[c*padded+i].toLong()
            }
            take(run(tokens,refs),0,2)
            take(run(tokens,refs),2,6)
        }
    }
}
