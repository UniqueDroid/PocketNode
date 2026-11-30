package com.pocketnode.server.profile

import com.pocketnode.server.engine.Accelerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class ProfileJsonTest {
    private val identity = DeviceIdentity("Google", "Pixel 7 Pro", "cheetah", "Google", "Tensor G2")

    private fun profile(schemaVersion: Int = PROFILE_SCHEMA_VERSION, modelName: String = "gemma.litertlm") = DeviceProfile(
        schemaVersion = schemaVersion,
        device = identity,
        ramMb = 12_000,
        androidApi = 35,
        appVersion = "0.4.0",
        litertlmVersion = "0.9.0",
        measuredOn = "2026-11-30",
        tasks = mapOf(
            TASK_CHAT to TaskProfile(
                default = EngineChoice(Accelerator.GPU, 4, 0.5),
                models = listOf(
                    ModelMeasurement(
                        modelName = modelName,
                        sizeBytes = 3_000_000_000,
                        measuredOn = "2026-11-30",
                        litertlmVersion = "0.9.0",
                        choice = EngineChoice(Accelerator.CPU, 6, 0.75),
                        candidates = listOf(
                            CandidateResult(Accelerator.CPU, 6, CandidateOutcome.OK, 1200, 80.5, 12.25, 2500),
                            CandidateResult(Accelerator.NPU, null, CandidateOutcome.UNAVAILABLE, error = "kein NPU"),
                        ),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `round trip keeps every field`() {
        val original = profile()
        val parsed = ProfileJson.decode(ProfileJson.encode(original))
        assertIs<ProfileParse.Ok>(parsed)
        assertEquals(original, parsed.profile)
    }

    @Test
    fun `unknown schema version is rejected`() {
        val text = ProfileJson.encode(profile(schemaVersion = 2))
        assertIs<ProfileParse.Rejected>(ProfileJson.decode(text))
    }

    @Test
    fun `broken json is rejected`() {
        assertIs<ProfileParse.Rejected>(ProfileJson.decode("{kaputt"))
    }

    @Test
    fun `unknown fields are ignored`() {
        val text = ProfileJson.encode(profile()).replaceFirst("{", "{\"x\": 1,")
        assertIs<ProfileParse.Ok>(ProfileJson.decode(text))
    }

    @Test
    fun `encoded profile contains no path`() {
        assertFalse(ProfileJson.encode(profile(modelName = "gemma.litertlm")).contains("/"))
    }
}
