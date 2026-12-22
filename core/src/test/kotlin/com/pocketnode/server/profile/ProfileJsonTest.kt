package com.pocketnode.server.profile

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineOptions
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
                            CandidateResult(Accelerator.NPU, null, CandidateOutcome.UNAVAILABLE, error = "no NPU"),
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
    fun `profile json without option fields still parses (options off)`() {
        // A profile written before the engine options existed (stage 7): no option fields anywhere.
        val old = """
            {"schemaVersion": 1,
             "device": {"manufacturer": "Google", "model": "Pixel 7 Pro", "device": "cheetah", "socManufacturer": "Google", "socModel": "Tensor G2"},
             "ramMb": 12000, "androidApi": 35, "appVersion": "0.7.0", "litertlmVersion": "0.20.0", "measuredOn": "2026-12-01",
             "tasks": {"chat": {
               "default": {"accelerator": "CPU", "cpuThreads": 4, "memoryFactor": 1.3},
               "models": [{"modelName": "qwen.litertlm", "sizeBytes": 4000000000, "measuredOn": "2026-12-01", "litertlmVersion": "0.20.0",
                 "choice": {"accelerator": "CPU", "cpuThreads": 4, "memoryFactor": 1.3},
                 "candidates": [{"accelerator": "CPU", "cpuThreads": 4, "outcome": "OK", "loadMs": 900, "prefillTps": 23.0, "decodeTps": 8.0, "memoryMb": 4200}]}]}}}
        """.trimIndent()
        val profile = assertIs<ProfileParse.Ok>(ProfileJson.decode(old)).profile
        val model = profile.tasks.getValue(TASK_CHAT).models.single()
        assertEquals(EngineOptions(), model.choice?.options)
        assertEquals(EngineChoice(Accelerator.CPU, 4, 1.3), model.choice)
        assertEquals(EngineOptions(), model.candidates.single().options)
        assertEquals(EngineOptions(), profile.tasks.getValue(TASK_CHAT).default?.options)
    }

    @Test
    fun `profile json round trips options`() {
        val withOptions = profile().withChat { t ->
            t.withModel { m ->
                m.copy(
                    choice = EngineChoice(Accelerator.CPU, 6, 1.75, speculativeDecoding = true, ynnpack = true),
                    candidates = m.candidates + listOf(
                        CandidateResult(Accelerator.CPU, 6, CandidateOutcome.OK, 1300, 85.0, 15.5, 2600, speculativeDecoding = true),
                        CandidateResult(Accelerator.CPU, 6, CandidateOutcome.UNAVAILABLE, error = "IllegalStateException: no drafter", ynnpack = true),
                    ),
                )
            }
        }
        val text = ProfileJson.encode(withOptions)
        assertTrue("\"speculativeDecoding\": true" in text, text)
        assertTrue("\"ynnpack\": true" in text, text)
        val parsed = assertIs<ProfileParse.Ok>(ProfileJson.decode(text)).profile
        assertEquals(withOptions, parsed)
        val model = parsed.tasks.getValue(TASK_CHAT).models.single()
        assertEquals(EngineOptions(speculativeDecoding = true, ynnpack = true), model.choice?.options)
        assertEquals(PROFILE_SCHEMA_VERSION, parsed.schemaVersion)
        assertEquals(1, PROFILE_SCHEMA_VERSION)
    }

    @Test
    fun `adaptive mode and the extra rates survive a round trip and are checked`() {
        val rated = profile().withChat { chat ->
            chat.withModel { m ->
                m.copy(
                    choice = EngineChoice(Accelerator.CPU, 6, 1.75, speculativeDecoding = true, speculativeAdaptive = true),
                    candidates = m.candidates.map {
                        it.copy(speculativeDecoding = true, speculativeAdaptive = true, longPrefillTps = 320.5, codeDecodeTps = 31.25)
                    },
                )
            }
        }
        assertEquals(rated, assertIs<ProfileParse.Ok>(ProfileJson.decode(ProfileJson.encode(rated))).profile)
        fun broken(change: (CandidateResult) -> CandidateResult) =
            rated.withChat { c -> c.withModel { m -> m.copy(candidates = m.candidates.map(change)) } }
        assertTrue("longPrefillTps" in rejected(broken { it.copy(longPrefillTps = -1.0) }))
        assertTrue("codeDecodeTps" in rejected(broken { it.copy(codeDecodeTps = -1.0) }))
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
            assertTrue(field in reason, "$field missing in: $reason")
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
        // Missing values are allowed: no default, no choice, no tokens/s.
        val empty = profile().withChat { t -> t.copy(default = null).withModel { it.copy(choice = null) } }
        assertIs<ProfileParse.Ok>(ProfileJson.decode(ProfileJson.encode(empty)))
    }
}
