package com.pocketnode.server.profile

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.Accelerator.CPU
import com.pocketnode.server.engine.Accelerator.GPU
import com.pocketnode.server.engine.Accelerator.NPU
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OptimizationRulesTest {
    private fun ok(a: Accelerator, tps: Double, threads: Int? = if (a == CPU) 4 else null) =
        CandidateResult(a, threads, CandidateOutcome.OK, decodeTps = tps)

    private fun oom(a: Accelerator) = CandidateResult(a, null, CandidateOutcome.OUT_OF_MEMORY)

    private fun model(
        name: String, on: String, choice: EngineChoice?, candidates: List<CandidateResult> = emptyList(), size: Long = 1000,
    ) = ModelMeasurement(name, size, on, "0.9.0", choice, candidates)

    private fun choice(a: Accelerator, threads: Int = 4, factor: Double = 1.0) = EngineChoice(a, threads, factor)

    private fun measured(a: Accelerator, prefill: Double, decode: Double, threads: Int? = if (a == CPU) 4 else null) =
        CandidateResult(a, threads, CandidateOutcome.OK, prefillTps = prefill, decodeTps = decode)

    @Test
    fun `typical request decides when prefill is known`() {
        // Pixel 7 Pro, gemma-4-E2B: CPU schreibt schneller, die GPU liest doppelt so schnell.
        // 1500 Token rein, 300 raus: CPU ≈ 24,8 s, GPU ≈ 22,5 s.
        val pixel = listOf(measured(CPU, 183.1, 18.1), measured(GPU, 376.3, 16.2))
        assertEquals(choice(GPU, 4), pickWinner(pixel, 1.0))
    }

    @Test
    fun `short prompts would not flip a clear decode lead`() {
        // GPU liest kaum schneller: die Decode-Stärke der CPU entscheidet weiterhin.
        val results = listOf(measured(CPU, 200.0, 20.0), measured(GPU, 220.0, 12.0))
        assertEquals(CPU, pickWinner(results, 1.0)?.accelerator)
    }

    @Test
    fun `missing prefill falls back to decode only for everyone`() {
        val results = listOf(measured(CPU, 183.1, 18.1), ok(GPU, 16.2))
        assertEquals(CPU, pickWinner(results, 1.0)?.accelerator)
    }

    @Test
    fun `npu tolerance applies to the typical request time`() {
        // NPU braucht für die Referenzanfrage höchstens 1/0,9 der besten Zeit → gewinnt.
        val results = listOf(measured(GPU, 400.0, 16.0), measured(NPU, 360.0, 14.5))
        assertEquals(NPU, pickWinner(results, 1.0)?.accelerator)
    }

    @Test
    fun `typical request time is shown per candidate`() {
        assertEquals(24.8, typicalRequestSeconds(measured(CPU, 183.1, 18.1))!!, 0.05)
        assertEquals(22.5, typicalRequestSeconds(measured(GPU, 376.3, 16.2))!!, 0.05)
        assertNull(typicalRequestSeconds(ok(GPU, 16.2)))
        assertNull(typicalRequestSeconds(CandidateResult(NPU, null, CandidateOutcome.UNAVAILABLE)))
    }

    @Test
    fun `fastest decode wins`() {
        assertEquals(choice(GPU, 4, 1.2), pickWinner(listOf(ok(GPU, 15.0), ok(CPU, 9.0)), 1.2))
    }

    @Test
    fun `npu wins within ten percent`() {
        assertEquals(NPU, pickWinner(listOf(ok(GPU, 15.0), ok(NPU, 13.6)), 1.0)?.accelerator)
    }

    @Test
    fun `npu loses beyond ten percent`() {
        assertEquals(GPU, pickWinner(listOf(ok(GPU, 15.0), ok(NPU, 13.4)), 1.0)?.accelerator)
    }

    @Test
    fun `gpu beats cpu within three percent`() {
        assertEquals(GPU, pickWinner(listOf(ok(CPU, 10.0), ok(GPU, 9.8)), 1.0)?.accelerator)
        val cpu = pickWinner(listOf(ok(CPU, 10.0, 6), ok(GPU, 9.6)), 1.0)
        assertEquals(choice(CPU, 6), cpu)
    }

    @Test
    fun `cpu winner takes the threads of its best result`() {
        val winner = pickWinner(listOf(ok(CPU, 8.0, 4), ok(CPU, 11.0, 8)), 1.0)
        assertEquals(choice(CPU, 8), winner)
    }

    @Test
    fun `no ok result gives no winner`() {
        val results = listOf(
            CandidateResult(CPU, 4, CandidateOutcome.FAILED), oom(GPU),
            CandidateResult(NPU, null, CandidateOutcome.UNAVAILABLE),
        )
        assertNull(pickWinner(results, 1.0))
    }

    @Test
    fun `default follows the majority`() {
        val models = listOf(
            model("a", "2026-11-01", choice(GPU)), model("b", "2026-11-02", choice(CPU)), model("c", "2026-11-03", choice(GPU)),
        )
        assertEquals(GPU, deriveDefault(models)?.accelerator)
    }

    @Test
    fun `tie goes to the latest measurement`() {
        val models = listOf(model("a", "2026-11-05", choice(CPU)), model("b", "2026-11-01", choice(GPU)))
        assertEquals(CPU, deriveDefault(models)?.accelerator)
        val sameDay = listOf(model("a", "2026-11-01", choice(CPU)), model("b", "2026-11-01", choice(GPU)))
        assertEquals(GPU, deriveDefault(sameDay)?.accelerator)
    }

    @Test
    fun `out of memory does not count against an accelerator`() {
        val models = listOf(
            model("a", "2026-11-01", choice(GPU)),
            model("b", "2026-11-02", choice(CPU), listOf(oom(GPU), ok(CPU, 5.0))),
        )
        assertEquals(GPU, deriveDefault(models)?.accelerator)
    }

    @Test
    fun `no models or no choices give no default`() {
        assertNull(deriveDefault(emptyList()))
        assertNull(deriveDefault(listOf(model("a", "2026-11-01", null))))
    }

    @Test
    fun `default memory factor is the highest measured`() {
        val models = listOf(model("a", "2026-11-01", choice(GPU, factor = 1.3)), model("b", "2026-11-02", choice(GPU, factor = 1.8)))
        assertEquals(1.8, deriveDefault(models)?.memoryFactor)
    }

    @Test
    fun `threads come from the latest cpu measurement`() {
        val models = listOf(
            model("a", "2026-11-01", choice(CPU, 4), listOf(ok(CPU, 9.0, 4))),
            model("b", "2026-11-02", choice(GPU, 4), listOf(ok(GPU, 15.0), ok(CPU, 8.0, 6), ok(CPU, 10.0, 8))),
            model("c", "2026-11-03", choice(GPU, 4), listOf(ok(GPU, 15.0))),
        )
        assertEquals(8, deriveDefault(models)?.cpuThreads)
    }

    @Test
    fun `memory factor is at least one`() {
        assertEquals(1.0, memoryFactor(500, 1000))
        assertEquals(1.5, memoryFactor(1500, 1000))
        assertEquals(1.0, memoryFactor(500, 0))
        // Nie über der Grenze, die ein Profil beim Einlesen haben darf: sonst ginge die eigene Messung verloren.
        assertEquals(MAX_MEMORY_FACTOR, memoryFactor(9000, 1000))
    }

    @Test
    fun `thread options`() {
        // Pixel 7 Pro: 4 little, 2 mid, 2 big cores.
        val pixel = List(4) { 1_803_000L } + List(2) { 2_348_000L } + List(2) { 2_850_000L }
        assertEquals(listOf(4, 8), cpuThreadOptions(pixel))
        // 10 cores: capped at 8.
        assertEquals(listOf(4, 8), cpuThreadOptions(listOf(1000L) + List(9) { 2000L }))
        assertEquals(listOf(4), cpuThreadOptions(List(4) { 2000L }))
        assertEquals(listOf(1), cpuThreadOptions(emptyList()))
    }

    @Test
    fun `candidates list only what is possible`() {
        assertEquals(listOf(Candidate(CPU, 4)), candidates(false, false, listOf(4)))
        assertEquals(
            listOf(Candidate(CPU, 4), Candidate(GPU, 4), Candidate(NPU, 4)),
            candidates(true, true, listOf(4)),
        )
    }

    @Test
    fun `unavailable results explain why`() {
        assertEquals(emptyList(), unavailableResults(true, true))
        val missing = unavailableResults(false, false)
        assertEquals(listOf(GPU, NPU), missing.map { it.accelerator })
        assertTrue(missing.all { it.outcome == CandidateOutcome.UNAVAILABLE && it.error != null })
    }

    @Test
    fun `auto optimization rules`() {
        assertTrue(autoOptimizationDue(null))
        assertFalse(autoOptimizationDue(AttemptRecord(AttemptOutcome.CANCELLED, 1)))
        assertFalse(autoOptimizationDue(AttemptRecord(AttemptOutcome.ALL_FAILED, 1)))
        assertFalse(autoOptimizationDue(AttemptRecord(AttemptOutcome.SUCCESS, 1)))
        for (o in listOf(AttemptOutcome.TOO_WARM, AttemptOutcome.INTERRUPTED)) {
            assertTrue(autoOptimizationDue(AttemptRecord(o, 1)))
            assertTrue(autoOptimizationDue(AttemptRecord(o, 2)))
            assertFalse(autoOptimizationDue(AttemptRecord(o, MAX_AUTO_ATTEMPTS)))
        }
    }

    @Test
    fun `litertlm version`() {
        assertFalse(litertlmVersionDiffers("0.20.0", "0.20.3"))
        assertTrue(litertlmVersionDiffers("0.20.0", "0.21.0"))
        assertTrue(litertlmVersionDiffers("1.0.0", "0.20.0"))
    }

    @Test
    fun `new measurement replaces the same model and recomputes default`() {
        val old = model("m.litertlm", "2026-11-01", choice(CPU))
        val other = model("o.litertlm", "2026-11-01", choice(CPU))
        val profile = TaskProfile(choice(CPU), listOf(old, other))
        val fresh = model("m.litertlm", "2026-11-02", choice(GPU))
        val result = withMeasurement(profile, fresh)
        assertEquals(listOf(fresh, other), result.models)
        assertEquals(GPU, result.default?.accelerator)
        val differentSize = model("m.litertlm", "2026-11-03", choice(GPU), size = 2000)
        assertEquals(3, withMeasurement(result, differentSize).models.size)
        assertEquals(listOf(fresh), withMeasurement(null, fresh).models)
    }
}
