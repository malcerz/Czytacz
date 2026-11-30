package pl.czytacz.npu

import org.junit.Assume.assumeTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** Run with -Dreverb.qnn=/path/to/reverb_qnn_int4_v73.pte to check the schema reader on the real program. */
class PteShapesTest {
    @Test fun readsReverbQnnSchema() {
        val path = System.getProperty("reverb.qnn") ?: System.getenv("REVERB_QNN_PTE")
        assumeTrue(path != null && File(path).isFile)
        val methods = PteShapes.read(File(path!!)).associateBy { it.name }
        assertEquals(setOf("prefill", "step", "step_t128", "step_t256"), methods.keys)
        assertEquals(listOf(1024), methods.getValue("prefill").shapes[0].toList())
        assertEquals(listOf(8, 128), methods.getValue("step_t128").shapes[0].toList())
        assertEquals(51, methods.getValue("step").shapes.size)
    }
}
