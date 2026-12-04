package com.pocketnode.server.engine.litert

import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.ToolChoice
import com.google.ai.edge.litertlm.ToolManager
import com.google.ai.edge.litertlm.tool
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.ToolChoiceSpec
import com.pocketnode.server.engine.ToolSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
}
