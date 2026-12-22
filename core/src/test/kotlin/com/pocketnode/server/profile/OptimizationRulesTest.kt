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
        // Pixel 7 Pro, gemma-4-E2B: the CPU writes faster, the GPU reads twice as fast.
        // 1500 tokens in, 300 out: CPU ≈ 24.8 s, GPU ≈ 22.5 s.
        val pixel = listOf(measured(CPU, 183.1, 18.1), measured(GPU, 376.3, 16.2))
        assertEquals(choice(GPU, 4), pickWinner(pixel, 1.0))
    }

    @Test
    fun `short prompts would not flip a clear decode lead`() {
        // The GPU reads barely faster: the CPU's decode strength still decides.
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
        // The NPU needs at most 1/0.9 of the best time for the reference request → wins.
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
    fun `refinement rows do not take part in the winner`() {
        val fasterWithOption = ok(GPU, 30.0).copy(speculativeDecoding = true)
        assertEquals(choice(CPU), pickWinner(listOf(ok(CPU, 10.0), ok(GPU, 9.0), fasterWithOption), 1.0))
        // Only refinement rows: no plain winner.
        assertNull(pickWinner(listOf(fasterWithOption), 1.0))
    }

    @Test
    fun `option pays off only from 5 percent faster on the typical request`() {
        // 1500 / 100 + 300 / 10 = 45 s; 5 % faster means at most 42.75 s.
        val plain = measured(CPU, 100.0, 10.0)
        assertTrue(optionPaysOff(plain, measured(CPU, 100.0, 11.0).copy(ynnpack = true))) // 42.3 s
        assertFalse(optionPaysOff(plain, measured(CPU, 100.0, 10.5).copy(ynnpack = true))) // 43.6 s
        // Faster decode but slower reading can lose overall.
        assertFalse(optionPaysOff(plain, measured(CPU, 50.0, 20.0).copy(speculativeDecoding = true))) // 45 s
        // Without a prefill rate on either side only the write time counts: 30 s against 27.3 s.
        assertTrue(optionPaysOff(ok(CPU, 10.0), ok(CPU, 11.0).copy(ynnpack = true)))
        assertFalse(optionPaysOff(ok(CPU, 10.0), ok(CPU, 10.4).copy(ynnpack = true)))
        // A failed or unavailable option never pays off.
        assertFalse(optionPaysOff(plain, CandidateResult(CPU, 4, CandidateOutcome.UNAVAILABLE, error = "x", speculativeDecoding = true)))
    }

    @Test
    fun `prose and code count half each`() {
        val plain = measured(CPU, 100.0, 21.2).copy(codeDecodeTps = 23.0)
        // Prose slower, code much faster: 15 + 13.3 s against 15 + 13.6 s is not enough.
        assertFalse(optionPaysOff(plain, measured(CPU, 100.0, 18.3).copy(codeDecodeTps = 32.5, speculativeDecoding = true)))
        assertTrue(optionPaysOff(plain, measured(CPU, 100.0, 20.0).copy(codeDecodeTps = 40.0, speculativeDecoding = true)))
        assertFalse(optionPaysOff(plain, measured(CPU, 100.0, 23.0).copy(codeDecodeTps = 18.0, speculativeDecoding = true)))
        // 15 s reading + (30 s + 10 s) / 2.
        assertEquals(35.0, typicalRequestSeconds(measured(CPU, 100.0, 10.0).copy(codeDecodeTps = 30.0))!!, 0.001)
    }

    @Test
    fun `the long prompt replaces the short one if everyone has it`() {
        val gpu = measured(GPU, 100.0, 10.0).copy(longPrefillTps = 500.0)
        val cpu = measured(CPU, 200.0, 10.0).copy(longPrefillTps = 150.0)
        assertEquals(33.0, typicalRequestSeconds(gpu)!!, 0.001)
        assertEquals(GPU, pickWinner(listOf(cpu, gpu), 1.0)?.accelerator)
        // One result without the long prompt: all are compared by the short one.
        assertEquals(CPU, pickWinner(listOf(cpu.copy(longPrefillTps = null), gpu), 1.0)?.accelerator)
    }

    @Test
    fun `option exactly 5 percent faster is kept`() {
        // 1500 / 100 + 300 / 10 = 45 s; 1500 / 80 + 300 / 12.5 = 18.75 + 24 = 42.75 s = 0.95 × 45 s exactly.
        val plain = measured(CPU, 100.0, 10.0)
        assertTrue(optionPaysOff(plain, measured(CPU, 80.0, 12.5).copy(speculativeDecoding = true)))
        // Just above the boundary: 18.75 + 24.19 s.
        assertFalse(optionPaysOff(plain, measured(CPU, 80.0, 12.4).copy(speculativeDecoding = true)))
    }

    @Test
    fun `default ignores refinement rows and carries no options`() {
        val models = listOf(
            model(
                "a", "2026-11-01", EngineChoice(CPU, 6, 1.3, speculativeDecoding = true, ynnpack = true),
                listOf(ok(CPU, 9.0, 6), ok(CPU, 50.0, 2).copy(ynnpack = true)),
            ),
        )
        assertEquals(EngineChoice(CPU, 6, 1.3), deriveDefault(models))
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
        // Never above the limit a profile may have on reading: otherwise the own measurement would be lost.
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
