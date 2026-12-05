package com.pocketnode.server.api

import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.Sampling
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.ToolChoiceSpec
import com.pocketnode.server.engine.ToolSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RequestMapperTest {
    private val user = """{"role":"user","content":"Hi"}"""

    private fun map(json: String): GenerationRequest =
        ApiJson.decodeFromString<ChatCompletionRequest>(json).toParsedRequest().generation

    private fun parse(json: String): ParsedChatRequest = ApiJson.decodeFromString<ChatCompletionRequest>(json).toParsedRequest()

    private fun assertBadRequest(json: String, code: String) {
        val error = assertFailsWith<ApiError> { map(json) }
        assertEquals(400, error.status)
        assertEquals("invalid_request_error", error.type)
        assertEquals(code, error.code)
    }

    @Test
    fun `maps roles and sampling into GenerationRequest`() {
        val result = map(
            """{"model":"m1","messages":[
                {"role":"system","content":"Be brief."},
                {"role":"user","content":"Hi"},
                {"role":"assistant","content":"Hello"},
                {"role":"user","content":"How are you?"}],
               "max_tokens":64,"temperature":0.7,"top_p":0.9,"top_k":40,"stop":"\n\n"}""",
        )
        assertEquals(
            GenerationRequest(
                messages = listOf(
                    ChatMessage(Role.SYSTEM, "Be brief."),
                    ChatMessage(Role.USER, "Hi"),
                    ChatMessage(Role.ASSISTANT, "Hello"),
                    ChatMessage(Role.USER, "How are you?"),
                ),
                maxTokens = 64,
                sampling = Sampling(temperature = 0.7, topP = 0.9, topK = 40),
                stop = listOf("\n\n"),
            ),
            result,
        )
    }

    @Test
    fun `ignores unknown fields`() {
        val result = map("""{"messages":[$user],"frequency_penalty":0.5,"user":"jan","metadata":{"a":1}}""")
        assertEquals(GenerationRequest(listOf(ChatMessage(Role.USER, "Hi"))), result)
    }

    @Test
    fun `empty messages are rejected`() = assertBadRequest("""{"messages":[]}""", "messages_required")

    @Test
    fun `missing messages are rejected`() = assertBadRequest("""{"model":"m1"}""", "messages_required")

    @Test
    fun `unknown role is rejected`() =
        assertBadRequest("""{"messages":[{"role":"function","content":"x"}]}""", "unsupported_role")

    @Test
    fun `content array of text parts is joined with newlines`() {
        val result = map(
            """{"messages":[{"role":"user","content":[{"type":"text","text":"eins"},{"type":"text","text":"zwei"}]}]}""",
        )
        assertEquals(listOf(ChatMessage(Role.USER, "eins\nzwei")), result.messages)
    }

    @Test
    fun `image_url parts become image sources as object or plain string and detail is ignored`() {
        val parsed = parse(
            """{"messages":[{"role":"user","content":[
                {"type":"image_url","image_url":{"url":"http://x.example/a.png","detail":"high"}},
                {"type":"image_url","image_url":"https://x.example/b.png"},
                {"type":"image_url","image_url":{"url":"data:image/png;base64,AQID"}}]}]}""",
        )
        assertEquals(listOf(ChatMessage(Role.USER, "")), parsed.generation.messages)
        assertEquals(
            listOf(
                listOf(
                    ImageSource.Link("http://x.example/a.png"),
                    ImageSource.Link("https://x.example/b.png"),
                    ImageSource.Inline(byteArrayOf(1, 2, 3), "image/png"),
                ),
            ),
            parsed.imageSources,
        )
        assertEquals(3, parsed.imageCount)
    }

    @Test
    fun `text parts are joined as before and images come first`() {
        val parsed = parse(
            """{"messages":[{"role":"user","content":[
                {"type":"text","text":"eins"},
                {"type":"image_url","image_url":{"url":"http://x.example/1.png"}},
                {"type":"text","text":"zwei"},
                {"type":"image_url","image_url":{"url":"http://x.example/2.png"}}]}]}""",
        )
        // The text stays as it was without images; the images keep their order and go before it.
        assertEquals("eins\nzwei", parsed.generation.messages.single().text)
        assertEquals(
            listOf(ImageSource.Link("http://x.example/1.png"), ImageSource.Link("http://x.example/2.png")),
            parsed.imageSources.single(),
        )
    }

    @Test
    fun `a request without images has no image sources`() {
        val parsed = parse("""{"messages":[{"role":"system","content":"S"},$user]}""")
        assertEquals(listOf(emptyList<ImageSource>(), emptyList()), parsed.imageSources)
        assertEquals(0, parsed.imageCount)
    }

    @Test
    fun `unknown content part types stay unsupported_content`() {
        assertBadRequest(
            """{"messages":[{"role":"user","content":[{"type":"input_audio","input_audio":{"data":"AAAA","format":"wav"}}]}]}""",
            "unsupported_content",
        )
        assertBadRequest("""{"messages":[{"role":"user","content":[{"type":"text"}]}]}""", "unsupported_content")
        assertBadRequest("""{"messages":[{"role":"user","content":["text"]}]}""", "unsupported_content")
    }

    @Test
    fun `image in a system or assistant message is image_not_allowed_here`() {
        val image = """{"type":"image_url","image_url":{"url":"http://x.example/a.png"}}"""
        assertBadRequest("""{"messages":[{"role":"system","content":[$image]},$user]}""", "image_not_allowed_here")
        assertBadRequest("""{"messages":[{"role":"developer","content":[$image]},$user]}""", "image_not_allowed_here")
        assertBadRequest("""{"messages":[$user,{"role":"assistant","content":[$image]},$user]}""", "image_not_allowed_here")
        assertBadRequest(
            """{"messages":[$user,{"role":"assistant","content":[$image],"tool_calls":[{"id":"c1","type":"function","function":{"name":"f","arguments":"{}"}}]},
               {"role":"tool","tool_call_id":"c1","content":"ok"}]}""",
            "image_not_allowed_here",
        )
        assertBadRequest(
            """{"messages":[$user,{"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"f","arguments":"{}"}}]},
               {"role":"tool","tool_call_id":"c1","content":[$image]}]}""",
            "image_not_allowed_here",
        )
    }

    @Test
    fun `broken image parts are unsupported_image`() {
        fun part(imageUrl: String) = """{"messages":[{"role":"user","content":[{"type":"image_url","image_url":$imageUrl}]}]}"""
        assertBadRequest(part("""{"detail":"low"}"""), "unsupported_image")
        assertBadRequest(part("""{"url":5}"""), "unsupported_image")
        assertBadRequest(part("null"), "unsupported_image")
        assertBadRequest(part(""""ftp://x.example/a.png""""), "unsupported_image")
        assertBadRequest(part(""""data:image/png;base64,not base64!""""), "unsupported_image")
        assertBadRequest(part(""""data:image/svg+xml,<svg/>""""), "unsupported_image")
    }

    @Test
    fun `missing content is rejected`() =
        assertBadRequest("""{"messages":[{"role":"assistant"}]}""", "unsupported_content")

    @Test
    fun `numeric content is rejected`() =
        assertBadRequest("""{"messages":[{"role":"user","content":5}]}""", "unsupported_content")

    @Test
    fun `n greater than one is rejected`() =
        assertBadRequest("""{"messages":[$user],"n":2}""", "unsupported_parameter")

    @Test
    fun `n equal to one is accepted`() {
        assertEquals(1, map("""{"messages":[$user],"n":1}""").messages.size)
    }

    private val weather = """{"type":"function","function":{"name":"get_weather","description":"Weather","parameters":{"type":"object","properties":{"city":{"type":"string"}}}}}"""

    @Test
    fun `tools are mapped`() {
        val result = map(
            """{"messages":[$user],"tools":[$weather,{"type":"function","function":{"name":"now"}}]}""",
        )
        assertEquals(
            listOf(
                ToolSpec(
                    "get_weather",
                    "Weather",
                    """{"type":"object","properties":{"city":{"type":"string"}}}""",
                ),
                ToolSpec("now", null, null),
            ),
            result.tools,
        )
        assertEquals(ToolChoiceSpec.Auto, result.toolChoice)
    }

    @Test
    fun `tool choice variants are mapped`() {
        fun choice(value: String) = map("""{"messages":[$user],"tools":[$weather],"tool_choice":$value}""").toolChoice
        assertEquals(ToolChoiceSpec.Auto, choice("\"auto\""))
        assertEquals(ToolChoiceSpec.None, choice("\"none\""))
        assertEquals(ToolChoiceSpec.Required, choice("\"required\""))
        assertEquals(
            ToolChoiceSpec.Function("get_weather"),
            choice("""{"type":"function","function":{"name":"get_weather"}}"""),
        )
    }

    @Test
    fun `assistant tool calls and tool results are mapped`() {
        val result = map(
            """{"messages":[$user,
                {"role":"assistant","content":null,"tool_calls":[
                  {"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{\"city\":\"Berlin\"}"}}]},
                {"role":"tool","tool_call_id":"call_1","content":"sunny"}],
               "tools":[$weather]}""",
        )
        assertEquals(
            listOf(
                ChatMessage(Role.USER, "Hi"),
                ChatMessage(
                    Role.ASSISTANT,
                    "",
                    toolCalls = listOf(ToolCall("call_1", "get_weather", """{"city":"Berlin"}""")),
                ),
                ChatMessage(Role.TOOL, "sunny", toolCallId = "call_1", toolName = "get_weather"),
            ),
            result.messages,
        )
    }

    @Test
    fun `tool message with null or missing content becomes empty text`() {
        for (content in listOf(""","content":null""", "")) {
            val result = map(
                """{"messages":[$user,
                    {"role":"assistant","tool_calls":[{"id":"c","type":"function","function":{"name":"f","arguments":"{}"}}]},
                    {"role":"tool","tool_call_id":"c"$content}]}""",
            )
            assertEquals(ChatMessage(Role.TOOL, "", toolCallId = "c", toolName = "f"), result.messages.last())
        }
    }

    @Test
    fun `history tool call without id is rejected`() {
        for (id in listOf("", ",\"id\":null", ",\"id\":\"\"")) {
            assertBadRequest(
                """{"messages":[$user,
                    {"role":"assistant","tool_calls":[{"type":"function"$id,"function":{"name":"f","arguments":"{}"}}]},
                    {"role":"user","content":"x"}]}""",
                "invalid_tool_call",
            )
        }
    }

    @Test
    fun `last message may be a tool result`() {
        val result = map(
            """{"messages":[$user,
                {"role":"assistant","tool_calls":[{"id":"c","type":"function","function":{"name":"f","arguments":"{}"}}]},
                {"role":"tool","tool_call_id":"c","content":"x"}]}""",
        )
        assertEquals(Role.TOOL, result.messages.last().role)
    }

    @Test
    fun `unknown tool call id is rejected`() = assertBadRequest(
        """{"messages":[$user,{"role":"tool","tool_call_id":"nope","content":"x"}]}""",
        "invalid_tool_call_id",
    )

    @Test
    fun `tool call id of a later assistant message is rejected`() = assertBadRequest(
        """{"messages":[$user,{"role":"tool","tool_call_id":"c","content":"x"},
            {"role":"assistant","tool_calls":[{"id":"c","type":"function","function":{"name":"f","arguments":"{}"}}]}]}""",
        "invalid_tool_call_id",
    )

    @Test
    fun `invalid tool name is rejected`() {
        assertBadRequest("""{"messages":[$user],"tools":[{"type":"function","function":{"name":"bad name"}}]}""", "invalid_tool")
        assertBadRequest("""{"messages":[$user],"tools":[{"type":"function","function":{"name":""}}]}""", "invalid_tool")
        assertBadRequest(
            """{"messages":[$user],"tools":[{"type":"function","function":{"name":"${"a".repeat(65)}"}}]}""",
            "invalid_tool",
        )
    }

    @Test
    fun `non object parameters are rejected`() = assertBadRequest(
        """{"messages":[$user],"tools":[{"type":"function","function":{"name":"f","parameters":"x"}}]}""",
        "invalid_tool",
    )

    @Test
    fun `tool choice for an unknown function is rejected`() = assertBadRequest(
        """{"messages":[$user],"tools":[$weather],"tool_choice":{"type":"function","function":{"name":"other"}}}""",
        "invalid_tool_choice",
    )

    @Test
    fun `unknown tool choice string is rejected`() = assertBadRequest(
        """{"messages":[$user],"tools":[$weather],"tool_choice":"sometimes"}""",
        "invalid_tool_choice",
    )

    @Test
    fun `non function tool type is rejected`() = assertBadRequest(
        """{"messages":[$user],"tools":[{"type":"retrieval"}]}""",
        "invalid_tool",
    )

    @Test
    fun `parallel tool calls is ignored`() {
        assertEquals(1, map("""{"messages":[$user],"tools":[$weather],"parallel_tool_calls":false}""").tools.size)
    }

    @Test
    fun `tool choice without tools is neutral`() {
        val result = map("""{"messages":[$user],"tool_choice":"required"}""")
        assertEquals(GenerationRequest(listOf(ChatMessage(Role.USER, "Hi"))), result)
    }

    @Test
    fun `tool choice without tools is not validated`() {
        val plain = GenerationRequest(listOf(ChatMessage(Role.USER, "Hi")))
        assertEquals(plain, map("""{"messages":[$user],"tool_choice":"sometimes"}"""))
        assertEquals(plain, map("""{"messages":[$user],"tool_choice":{"type":"function","function":{"name":"unknown"}}}"""))
        assertEquals(plain, map("""{"messages":[$user],"tool_choice":{"type":"retrieval"}}"""))
        assertEquals(plain, map("""{"messages":[$user],"tools":[],"tool_choice":42}"""))
    }

    @Test
    fun `tool call arguments string must be valid JSON`() = assertBadRequest(
        """{"messages":[$user,
            {"role":"assistant","tool_calls":[{"id":"c","type":"function","function":{"name":"f","arguments":"{\"city\": Berl"}}]},
            {"role":"tool","tool_call_id":"c","content":"x"}]}""",
        "invalid_tool_call",
    )

    @Test
    fun `tool call arguments that are a bare word are rejected`() = assertBadRequest(
        """{"messages":[$user,
            {"role":"assistant","tool_calls":[{"id":"c","type":"function","function":{"name":"f","arguments":"sunny"}}]},
            {"role":"tool","tool_call_id":"c","content":"x"}]}""",
        "invalid_tool_call",
    )

    @Test
    fun `tool call arguments that are not a JSON object are rejected`() {
        fun request(arguments: String) = """{"messages":[$user,
            {"role":"assistant","tool_calls":[{"id":"c","type":"function","function":{"name":"f","arguments":$arguments}}]},
            {"role":"tool","tool_call_id":"c","content":"x"}]}"""
        assertBadRequest(request("\"[1,2]\""), "invalid_tool_call")
        assertBadRequest(request("\"42\""), "invalid_tool_call")
        assertBadRequest(request("\"\\\"text\\\"\""), "invalid_tool_call")
        assertBadRequest(request("[1,2]"), "invalid_tool_call")
        assertBadRequest(request("true"), "invalid_tool_call")
    }

    @Test
    fun `tool call arguments as JSON object or blank are accepted`() {
        fun args(arguments: String) = map(
            """{"messages":[$user,
                {"role":"assistant","tool_calls":[{"id":"c","type":"function","function":{"name":"f","arguments":$arguments}}]},
                {"role":"tool","tool_call_id":"c","content":"x"}]}""",
        ).messages[1].toolCalls.single().argumentsJson
        assertEquals("""{"a":1}""", args("""{"a":1}"""))
        assertEquals("""{"a":[1,"ü"]}""", args("\"{\\\"a\\\":[1,\\\"ü\\\"]}\""))
        assertEquals("{}", args("\"  \""))
        assertEquals("{}", args("null"))
    }

    @Test
    fun `empty tools array is accepted`() {
        assertEquals(1, map("""{"messages":[$user],"tools":[]}""").messages.size)
    }

    @Test
    fun `max_completion_tokens wins over max_tokens`() {
        assertEquals(7, map("""{"messages":[$user],"max_tokens":99,"max_completion_tokens":7}""").maxTokens)
    }

    @Test
    fun `negative token limit is rejected`() =
        assertBadRequest("""{"messages":[$user],"max_tokens":-1}""", "invalid_max_tokens")

    @Test
    fun `stop array is mapped and empty strings are dropped`() {
        assertEquals(listOf("a", "b"), map("""{"messages":[$user],"stop":["a","","b"]}""").stop)
    }

    @Test
    fun `more than four stop sequences are rejected`() =
        assertBadRequest("""{"messages":[$user],"stop":["a","b","c","d","e"]}""", "invalid_stop")

    @Test
    fun `non string stop is rejected`() =
        assertBadRequest("""{"messages":[$user],"stop":[1,2]}""", "invalid_stop")

    @Test
    fun `temperature out of range is rejected`() =
        assertBadRequest("""{"messages":[$user],"temperature":2.5}""", "invalid_sampling")

    @Test
    fun `top_p out of range is rejected`() =
        assertBadRequest("""{"messages":[$user],"top_p":1.5}""", "invalid_sampling")

    @Test
    fun `n below one is rejected`() {
        assertBadRequest("""{"messages":[$user],"n":0}""", "unsupported_parameter")
        assertBadRequest("""{"messages":[$user],"n":-3}""", "unsupported_parameter")
    }

    @Test
    fun `developer role maps to SYSTEM`() {
        val result = map("""{"messages":[{"role":"developer","content":"Be brief."},$user]}""")
        assertEquals(ChatMessage(Role.SYSTEM, "Be brief."), result.messages.first())
    }

    @Test
    fun `last message from assistant is rejected`() = assertBadRequest(
        """{"messages":[$user,{"role":"assistant","content":"Hello"}]}""",
        "last_message_must_be_user",
    )

    @Test
    fun `only system message is rejected`() = assertBadRequest(
        """{"messages":[{"role":"system","content":"Be brief."}]}""",
        "last_message_must_be_user",
    )
}
