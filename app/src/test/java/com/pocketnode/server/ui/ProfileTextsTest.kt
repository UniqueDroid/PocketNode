package com.pocketnode.server.ui

import com.pocketnode.server.R
import com.pocketnode.server.profile.CandidateErrors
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
    fun `unknown or raw error text is shown as it is`() {
        val raw = "UnsupportedOperationException: NPU delegate failed"
        assertEquals(CandidateErrorDetail.Raw(raw), candidateErrorDetail(raw))
        // Ältere lokale Profile enthalten noch deutsche Texte.
        assertEquals(CandidateErrorDetail.Raw("nicht vorhanden"), candidateErrorDetail("nicht vorhanden"))
        assertEquals(CandidateErrorDetail.Raw("insufficient_memory: viel"), candidateErrorDetail("insufficient_memory: viel"))
    }

    @Test
    fun `no error gives no detail`() {
        assertNull(candidateErrorDetail(null))
        assertNull(candidateErrorDetail("  "))
    }
}
