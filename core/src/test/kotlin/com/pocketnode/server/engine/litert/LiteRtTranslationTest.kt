package com.pocketnode.server.engine.litert

import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.ToolChoice
import com.google.ai.edge.litertlm.ToolManager
import com.google.ai.edge.litertlm.tool
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.api.toApiError
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.ImageInput
import com.pocketnode.server.engine.ToolChoiceSpec
import com.pocketnode.server.engine.ToolSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.google.ai.edge.litertlm.Role as LtRole
import com.google.ai.edge.litertlm.ToolCall as LtToolCall

/** The thin translation from the pure plan data to LiteRT-LM objects (no native code involved). */
class LiteRtTranslationTest {
    private fun texts(spec: LiteRtMessageSpec) = spec.toLiteRt().contents.contents.map { (it as Content.Text).text }

    @Test
    fun `plain messages keep role and text`() {
        val user = LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "Hi").toLiteRt()
        assertEquals(LtRole.USER, user.role)
        assertEquals(listOf("Hi"), texts(LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "Hi")))
        assertEquals(LtRole.SYSTEM, LiteRtMessageSpec(LiteRtMessageSpec.Kind.SYSTEM, "S").toLiteRt().role)
        val model = LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, "Hello").toLiteRt()
        assertEquals(LtRole.MODEL, model.role)
        assertEquals(listOf("Hello"), texts(LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, "Hello")))
        assertEquals(emptyList(), model.toolCalls)
    }

    @Test
    fun `model message carries its tool calls`() {
        val args = mapOf("city" to "Berlin", "days" to listOf(1L, 2L))
        val message = LiteRtMessageSpec(
            LiteRtMessageSpec.Kind.MODEL,
            "",
            listOf(LiteRtToolCallSpec("get_weather", args)),
        ).toLiteRt()
        assertEquals(LtRole.MODEL, message.role)
        assertEquals(listOf(LtToolCall("get_weather", args)), message.toolCalls)
        // An empty text is not sent as an empty text part.
        assertEquals(emptyList(), message.contents.contents)
        val withText = LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, "Checking.", listOf(LiteRtToolCallSpec("f", emptyMap())))
        assertEquals(listOf("Checking."), texts(withText))
    }

    @Test
    fun `tool message carries all tool responses`() {
        val message = LiteRtMessageSpec(
            LiteRtMessageSpec.Kind.TOOL,
            "",
            toolResponses = listOf(
                LiteRtToolResponseSpec("get_weather", mapOf("temp" to 21L)),
                LiteRtToolResponseSpec("get_time", "12:00"),
            ),
        ).toLiteRt()
        assertEquals(LtRole.TOOL, message.role)
        assertEquals(
            listOf<Content>(Content.ToolResponse("get_weather", mapOf("temp" to 21L)), Content.ToolResponse("get_time", "12:00")),
            message.contents.contents,
        )
    }

    @Test
    fun `tool choice maps to LiteRT`() {
        assertEquals(ToolChoice.Auto, ToolChoiceSpec.Auto.toLiteRt())
        assertEquals(ToolChoice.None, ToolChoiceSpec.None.toLiteRt())
        assertEquals(ToolChoice.Required, ToolChoiceSpec.Required.toLiteRt())
        assertEquals(ToolChoice.ForcedFunction("f"), ToolChoiceSpec.Function("f").toLiteRt())
    }

    @Test
    fun `client tool is accepted by LiteRT and never executes`() {
        val logs = CopyOnWriteArrayList<Pair<ServerLog.Level, String>>()
        val spec = ToolSpec("get_weather", "Weather", """{"type":"object","properties":{"city":{"type":"string"}}}""")
        val clientTool = ClientTool(spec) { level, message, _ -> logs += level to message }
        assertEquals(spec.toToolDescriptionJson(), clientTool.getToolDescriptionJsonString())
        // LiteRT's own tool manager reads the description (as it does for ConversationConfig.tools).
        val described = Json.parseToJsonElement(ToolManager(listOf(tool(clientTool))).getToolsDescription().toString()).jsonArray
        assertTrue("get_weather" in described.single().toString(), described.toString())
        val result = clientTool.execute("""{"city":"Berlin"}""")
        assertTrue("error" in Json.parseToJsonElement(result).jsonObject, result)
        assertEquals(ServerLog.Level.ERROR, logs.single().first)
        assertTrue("get_weather" in logs.single().second)
    }

    @Test
    fun `a reply with non-empty channel content is detected`() {
        assertTrue(Message.model(Contents.of("Hi"), emptyList(), mapOf("thought" to "Let me think.")).hasChannelContent())
        // Reasoning alone, before any text.
        assertTrue(Message.model(Contents.of(emptyList()), emptyList(), mapOf("thought" to "Hm")).hasChannelContent())
        assertFalse(Message.model(Contents.of("Hi"), emptyList(), mapOf("thought" to "")).hasChannelContent())
        assertFalse(Message.model("Hi").hasChannelContent())
    }

    @Test
    fun `images map to ImageBytes before the text`() {
        val a = ImageInput.of(byteArrayOf(1, 2, 3), "image/png")
        val b = ImageInput.of(byteArrayOf(4, 5), "image/jpeg")
        val images = mapOf(a.sha256 to a, b.sha256 to b)
        val spec = LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "What is this?", imageHashes = listOf(b.sha256, a.sha256))
        val message = spec.toLiteRt(images)
        assertEquals(LtRole.USER, message.role)
        val contents = message.contents.contents
        assertEquals(3, contents.size)
        // The client's order, images first, then the text.
        assertContentEquals(b.bytes, assertIs<Content.ImageBytes>(contents[0]).bytes)
        assertContentEquals(a.bytes, assertIs<Content.ImageBytes>(contents[1]).bytes)
        assertEquals("What is this?", assertIs<Content.Text>(contents[2]).text)
        // An image without text sends no empty text part.
        val imageOnly = LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "", imageHashes = listOf(a.sha256)).toLiteRt(images)
        assertEquals(1, imageOnly.contents.contents.size)
        assertIs<Content.ImageBytes>(imageOnly.contents.contents.single())
        // A message whose image bytes are missing is a bug: never sent without the image.
        assertFailsWith<IllegalStateException> { spec.toLiteRt(emptyMap()) }
        // Without images a user message is exactly what it was before.
        assertEquals(listOf("Hi"), texts(LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "Hi")))
    }

    @Test
    fun `LiteRT image errors map to unsupported_image and images_not_supported`() {
        val decode = assertIs<EngineException.ImageUnreadable>(imageErrorOf("INVALID_ARGUMENT: Failed to decode image. Reason: corrupt JPEG"))
        assertEquals("unsupported_image", decode.toApiError().code)
        assertEquals(400, decode.toApiError().status)
        assertIs<EngineException.ImageUnreadable>(imageErrorOf("Image format not supported"))
        assertIs<EngineException.ImageUnreadable>(imageErrorOf("Failed to load image data from item."))
        val noVision = assertIs<EngineException.ImagesNotSupported>(
            imageErrorOf("INVALID_ARGUMENT: Vision executor should not be null, please TryLoadingVisionExecutor() first."),
        )
        assertEquals("images_not_supported", noVision.toApiError().code)
        assertIs<EngineException.ImagesNotSupported>(imageErrorOf("Vision executor is not available for image input."))
        // Anything else stays what it was (500 or the existing mappings).
        assertNull(imageErrorOf("Input token ids are too long."))
        assertNull(imageErrorOf("INTERNAL: something broke"))
        assertNull(imageErrorOf(null))
    }
}
