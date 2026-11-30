package com.pocketnode.server.profile

import com.pocketnode.server.engine.Accelerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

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
                default = EngineChoice(Accelerator.GPU, 4, 1.5),
                models = listOf(
                    ModelMeasurement(
                        modelName = modelName,
                        sizeBytes = 3_000_000_000,
                        measuredOn = "2026-11-30",
                        litertlmVersion = "0.9.0",
                        choice = EngineChoice(Accelerator.CPU, 6, 1.75),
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

    private fun DeviceProfile.withChat(change: (TaskProfile) -> TaskProfile) =
        copy(tasks = tasks + (TASK_CHAT to change(tasks.getValue(TASK_CHAT))))

    private fun TaskProfile.withModel(change: (ModelMeasurement) -> ModelMeasurement) = copy(models = models.map(change))

    private fun rejected(profile: DeviceProfile): String =
        assertIs<ProfileParse.Rejected>(ProfileJson.decode(ProfileJson.encode(profile)), profile.toString()).reason

    @Test
    fun `out of range values are rejected`() {
        val base = profile()
        val cases = listOf(
            "cpuThreads" to base.withChat { it.copy(default = EngineChoice(Accelerator.CPU, 0, 1.2)) },
            "cpuThreads" to base.withChat { it.copy(default = EngineChoice(Accelerator.CPU, 17, 1.2)) },
            "memoryFactor" to base.withChat { it.copy(default = EngineChoice(Accelerator.GPU, 4, 0.99)) },
            "memoryFactor" to base.withChat { it.copy(default = EngineChoice(Accelerator.GPU, 4, 4.01)) },
            "cpuThreads" to base.withChat { t -> t.withModel { it.copy(choice = EngineChoice(Accelerator.CPU, -3, 1.2)) } },
            "memoryFactor" to base.withChat { t -> t.withModel { it.copy(choice = EngineChoice(Accelerator.CPU, 4, 100.0)) } },
            "sizeBytes" to base.withChat { t -> t.withModel { it.copy(sizeBytes = -1) } },
            "decodeTps" to base.withChat { t ->
                t.withModel { m -> m.copy(candidates = listOf(CandidateResult(Accelerator.CPU, 4, CandidateOutcome.OK, decodeTps = -1.0))) }
            },
            "prefillTps" to base.withChat { t ->
                t.withModel { m -> m.copy(candidates = listOf(CandidateResult(Accelerator.CPU, 4, CandidateOutcome.OK, prefillTps = -0.5))) }
            },
        )
        for ((field, profile) in cases) {
            val reason = rejected(profile)
            assertTrue(field in reason, "$field fehlt in: $reason")
        }
    }

    @Test
    fun `numbers beyond double range are rejected`() {
        val text = ProfileJson.encode(profile()).replace("\"memoryFactor\": 1.5", "\"memoryFactor\": 1e400")
        assertTrue("1e400" in text)
        assertIs<ProfileParse.Rejected>(ProfileJson.decode(text))
    }

    @Test
    fun `boundary values are accepted`() {
        val edges = profile()
            .withChat { it.copy(default = EngineChoice(Accelerator.CPU, 1, 1.0)) }
            .withChat { t -> t.withModel { it.copy(sizeBytes = 0, choice = EngineChoice(Accelerator.CPU, 16, 4.0)) } }
        assertEquals(edges, assertIs<ProfileParse.Ok>(ProfileJson.decode(ProfileJson.encode(edges))).profile)
        // Fehlende Werte sind erlaubt: keine Vorgabe, keine Wahl, keine Token/s.
        val empty = profile().withChat { t -> t.copy(default = null).withModel { it.copy(choice = null) } }
        assertIs<ProfileParse.Ok>(ProfileJson.decode(ProfileJson.encode(empty)))
    }
}
