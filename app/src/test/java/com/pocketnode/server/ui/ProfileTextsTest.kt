package com.pocketnode.server.ui

import com.pocketnode.server.R
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineOptions
import com.pocketnode.server.profile.CandidateErrors
import com.pocketnode.server.profile.EngineChoice
import com.pocketnode.server.profile.ModelMeasurement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProfileTextsTest {
    @Test
    fun `known error codes map to localized texts`() {
        assertEquals(CandidateErrorDetail.Localized(R.string.opt_error_gpu_unavailable), candidateErrorDetail(CandidateErrors.GPU_UNAVAILABLE))
        assertEquals(
            CandidateErrorDetail.Localized(R.string.opt_error_npu_libraries_missing),
            candidateErrorDetail(CandidateErrors.NPU_LIBRARIES_MISSING),
        )
        assertEquals(CandidateErrorDetail.Localized(R.string.opt_error_too_few_tokens), candidateErrorDetail(CandidateErrors.TOO_FEW_TOKENS))
        assertEquals(
            CandidateErrorDetail.Localized(R.string.opt_error_insufficient_memory, listOf(1712L, 1700L)),
            candidateErrorDetail(CandidateErrors.insufficientMemory(1712, 1700)),
        )
    }

    @Test
    fun `too few tokens with a count maps to the counted text`() {
        assertEquals(
            CandidateErrorDetail.Localized(R.string.opt_error_too_few_tokens_count, listOf(1L)),
            candidateErrorDetail(CandidateErrors.tooFewTokens(1)),
        )
        assertEquals(
            CandidateErrorDetail.Localized(R.string.opt_error_too_few_tokens_count, listOf(0L)),
            candidateErrorDetail("too_few_tokens: 0 tokens"),
        )
    }

    @Test
    fun `plain too few tokens still maps`() {
        assertEquals(CandidateErrorDetail.Localized(R.string.opt_error_too_few_tokens), candidateErrorDetail("too_few_tokens"))
    }

    @Test
    fun `unknown or raw error text is shown as it is`() {
        val raw = "UnsupportedOperationException: NPU delegate failed"
        assertEquals(CandidateErrorDetail.Raw(raw), candidateErrorDetail(raw))
        // Older local profiles still contain German texts.
        assertEquals(CandidateErrorDetail.Raw("not present"), candidateErrorDetail("not present"))
        assertEquals(CandidateErrorDetail.Raw("insufficient_memory: lots"), candidateErrorDetail("insufficient_memory: lots"))
    }

    @Test
    fun `no error gives no detail`() {
        assertNull(candidateErrorDetail(null))
        assertNull(candidateErrorDetail("  "))
    }

    @Test
    fun `winner text lists the active engine options`() {
        assertEquals(emptyList(), winnerOptionTexts(EngineChoice(Accelerator.CPU, 4, 1.2)))
        assertEquals(
            listOf(R.string.opt_winner_speculative_adaptive),
            winnerOptionTexts(EngineChoice(Accelerator.GPU, 4, 1.2, speculativeDecoding = true, speculativeAdaptive = true)),
        )
        assertEquals(listOf(R.string.opt_winner_speculative_on), winnerOptionTexts(EngineChoice(Accelerator.GPU, 4, 1.2, speculativeDecoding = true)))
        assertEquals(
            listOf(R.string.opt_winner_speculative_on, R.string.opt_winner_ynnpack_on),
            winnerOptionTexts(EngineChoice(Accelerator.CPU, 4, 1.2, speculativeDecoding = true, ynnpack = true)),
        )
    }

    @Test
    fun `a skipped refinement shows a hint`() {
        val measured = ModelMeasurement("m.litertlm", 1, "2026-12-04", "0.20.0", EngineChoice(Accelerator.CPU, 4, 1.2), emptyList())
        assertNull(refinementHint(measured))
        assertEquals(R.string.opt_options_not_tested, refinementHint(measured.copy(refinementSkipped = true)))
    }

    @Test
    fun `refinement rows name their engine options`() {
        assertEquals(emptyList(), candidateOptionTexts(EngineOptions()))
        assertEquals(
            listOf(R.string.opt_candidate_speculative_adaptive),
            candidateOptionTexts(EngineOptions(speculativeDecoding = true, speculativeAdaptive = true)),
        )
        assertEquals(listOf(R.string.opt_candidate_speculative), candidateOptionTexts(EngineOptions(speculativeDecoding = true)))
        assertEquals(listOf(R.string.opt_candidate_ynnpack), candidateOptionTexts(EngineOptions(ynnpack = true)))
        assertEquals(
            listOf(R.string.opt_candidate_speculative, R.string.opt_candidate_ynnpack),
            candidateOptionTexts(EngineOptions(speculativeDecoding = true, ynnpack = true)),
        )
    }
}
