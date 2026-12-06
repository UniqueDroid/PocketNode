package com.pocketnode.server.engine.litert

import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.EngineOptions
import com.pocketnode.server.engine.InMemoryModelCatalog
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.profile.Candidate
import com.pocketnode.server.profile.CandidateOutcome
import com.pocketnode.server.profile.EngineOptimizer
import com.pocketnode.server.profile.OptimizationResult
import com.pocketnode.server.profile.typicalRequestSeconds
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Runs only with `POCKETNODE_TEST_MODEL=/path/to/model.litertlm`. The optimizer's refinement pass against the real
 * engine on the CPU: both options are measured (or recorded as unavailable) and the global YNNPACK flag is restored.
 * A class of its own so that only one engine is loaded at a time (classes run one after another).
 */
class LiteRtEngineOptionsRealModelTest {
    private val path: String? = System.getenv("POCKETNODE_TEST_MODEL")

    @OptIn(ExperimentalApi::class)
    @Test
    fun `real optimizer measures both options on the cpu and restores the ynnpack flag`() = runBlocking<Unit> {
        assumeTrue(path != null && File(path).isFile, "POCKETNODE_TEST_MODEL not set")
        val model = ModelFile("test", path!!, File(path).length())
        val backend = LiteRtLmBackend(cacheDir = System.getProperty("java.io.tmpdir"), log = ServerLog.Stderr)
        val engine = EngineManager(backend, InMemoryModelCatalog(listOf(model)))
        val optimizer = EngineOptimizer(engine, { HeatReading(ThermalLevel.NONE, null) }, { null }, "0.20.0", { "2026-12-04" })
        val before = ExperimentalFlags.enableYnnpack

        val result = optimizer.optimize(model, listOf(Candidate(Accelerator.CPU, 4)), emptyList()) {}

        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        measurement.candidates.forEach { c ->
            println(
                "Candidate ${c.accelerator}/${c.cpuThreads} ${c.options}: ${c.outcome} prefill=${c.prefillTps} decode=${c.decodeTps} " +
                    "typical=${typicalRequestSeconds(c)} error=${c.error}",
            )
        }
        println("Choice: ${measurement.choice}")
        assertEquals(
            listOf(EngineOptions(), EngineOptions(speculativeDecoding = true)),
            measurement.candidates.take(2).map { it.options },
        )
        assertEquals(CandidateOutcome.OK, measurement.candidates.first().outcome)
        // YNNPACK is measured on top of whatever speculative decoding left kept.
        val ynnpack = measurement.candidates.single { it.ynnpack }
        println("YNNPACK row outcome: ${ynnpack.outcome}")
        assertEquals(before, ExperimentalFlags.enableYnnpack)
        assertNull(engine.state.value.loaded)
    }

    @Test
    fun `serving load with options the model cannot use still loads`() = runBlocking<Unit> {
        assumeTrue(path != null && File(path).isFile, "POCKETNODE_TEST_MODEL not set")
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val log = ServerLog { level, message, error ->
            lines += "$level $message"
            ServerLog.Stderr.log(level, message, error)
        }
        val backend = LiteRtLmBackend(cacheDir = System.getProperty("java.io.tmpdir"), log = log)
        try {
            // Both options at once: a model without a drafter, or an engine without YNNPACK, fails with them.
            val loaded = backend.load(
                ModelFile("test", path!!, File(path).length()),
                Accelerator.CPU,
                4,
                options = EngineOptions(speculativeDecoding = true, ynnpack = true),
            )
            println("Serving load with options: $loaded log=${lines.filter { "loaded" in it }}")
            assertEquals(Accelerator.CPU, loaded.accelerator)
            if (lines.any { "trying again without engine options" in it }) {
                assertTrue("loaded on CPU with" in lines.last { "loaded on" in it } && "speculative" !in lines.last { "loaded on" in it }, lines.toString())
            }
        } finally {
            backend.unload()
        }
    }
}
