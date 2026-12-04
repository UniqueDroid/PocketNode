package com.pocketnode.server.diagnosis

import com.pocketnode.server.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Clock
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class TestChatMetrics(
    val httpStatus: Int,
    val model: String?,
    val firstTokenMs: Long?,
    val totalMs: Long,
    val completionTokens: Int?,
    val tokensPerSecond: Double?,
)

sealed interface TestChatEvent {
    data class Text(val delta: String) : TestChatEvent
    /** The model called the tool [name]; the app answered it locally. */
    data class ToolCalled(val name: String) : TestChatEvent

    /** The answer after the tool result called a tool again; the round trip was stopped. */
    data object ToolLoopStopped : TestChatEvent
    data class Finished(val metrics: TestChatMetrics) : TestChatEvent
    data class Failed(val code: String, val message: String, val httpStatus: Int?) : TestChatEvent
}

/** Generation rate from the first token on; null if values are missing or no time passed. */
fun tokensPerSecond(tokens: Int?, firstTokenNs: Long?, endNs: Long): Double? {
    if (tokens == null || firstTokenNs == null || endNs <= firstTokenNs) return null
    return tokens / ((endNs - firstTokenNs) / 1e9)
}

/** A tool call the model made, with arguments as the JSON string the server sent. */
data class ToolCallData(val id: String, val name: String, val arguments: String)

/** Name of the one sample tool the test chat offers and executes locally. */
const val SAMPLE_TOOL_NAME = "get_current_time"

/**
 * Queries the own API via 127.0.0.1, exactly like a client on the Wi-Fi: API key, JSON, streaming. The key is the
 * key store's internal [secret], which is never listed or saved, so the test chat works without any user key.
 * Cancelling the flow closes the connection; the server then ends the generation on its own.
 *
 * With `useTool` the request carries the sample tool [SAMPLE_TOOL_NAME]. If the model calls it, the call is answered
 * locally and the conversation continues with at most ONE follow-up request.
 */
class TestChatClient(
    private val settings: suspend () -> Settings,
    private val secret: String,
    private val host: String = "127.0.0.1",
    private val nanoTime: () -> Long = System::nanoTime,
    private val clock: Clock = Clock.systemDefaultZone(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Reading blocks in a separate IO job. If the flow is cancelled, `awaitClose` closes
     * the connection immediately; that also tears out a read that is still waiting for the first token
     * (the server sends the headers only with the first token, i.e. after loading and queueing).
     */
    fun ask(prompt: String, useTool: Boolean = false): Flow<TestChatEvent> = channelFlow {
        val current = try {
            settings()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            send(TestChatEvent.Failed("invalid_settings", e.message ?: e.javaClass.simpleName, null))
            return@channelFlow
        }
        val open = AtomicReference<HttpURLConnection?>(null)
        val closed = AtomicBoolean(false)
        launch(Dispatchers.IO) {
            try {
                exchange(current, prompt, useTool, { c ->
                    open.set(c)
                    // The flow may have been cancelled between two requests.
                    if (closed.get()) {
                        c.disconnect()
                        throw CancellationException("Stopped between two requests")
                    }
                }) { send(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // After a cancel the error is only a consequence of closing, not worth a message.
                if (isActive) send(failureFor(e))
            } finally {
                channel.close()
            }
        }
        awaitClose {
            closed.set(true)
            open.get()?.disconnect()
        }
    }

    /** What one streamed response contained. */
    private class Round(
        val status: Int,
        val model: String?,
        val tokens: Int?,
        val firstToken: Long?,
        val toolCalls: List<ToolCallData>,
    )

    private suspend fun exchange(
        current: Settings,
        prompt: String,
        useTool: Boolean,
        register: (HttpURLConnection) -> Unit,
        emit: suspend (TestChatEvent) -> Unit,
    ) {
        val start = nanoTime()
        val messages = mutableListOf<JsonObject>(buildJsonObject {
            put("role", "user")
            put("content", prompt)
        })
        val first = round(current, messages, useTool, register, emit) ?: return
        var round = first
        var tokens = first.tokens
        var firstToken = first.firstToken
        if (useTool && first.toolCalls.isNotEmpty()) {
            first.toolCalls.forEach { emit(TestChatEvent.ToolCalled(it.name)) }
            messages += assistantToolCalls(first.toolCalls)
            first.toolCalls.forEachIndexed { i, call -> messages += toolMessage(call, i) }
            val second = round(current, messages, useTool, register, emit) ?: return
            if (second.toolCalls.isNotEmpty()) emit(TestChatEvent.ToolLoopStopped)
            round = second
            if (first.firstToken == null) {
                // The first round produced no text; its tokens were not generated in the measured time span.
                tokens = second.tokens
                firstToken = second.firstToken
            } else {
                tokens = sum(first.tokens, second.tokens)
                firstToken = first.firstToken
            }
        }
        val end = nanoTime()
        emit(
            TestChatEvent.Finished(
                TestChatMetrics(
                    httpStatus = round.status,
                    model = first.model ?: round.model,
                    firstTokenMs = firstToken?.let { (it - start) / 1_000_000 },
                    totalMs = (end - start) / 1_000_000,
                    completionTokens = tokens,
                    tokensPerSecond = tokensPerSecond(tokens, firstToken, end),
                ),
            ),
        )
    }

    private fun sum(a: Int?, b: Int?): Int? = if (a == null && b == null) null else (a ?: 0) + (b ?: 0)

    /** One request; `null` if it failed (the failure has been emitted). */
    private suspend fun round(
        current: Settings,
        messages: List<JsonObject>,
        useTool: Boolean,
        register: (HttpURLConnection) -> Unit,
        emit: suspend (TestChatEvent) -> Unit,
    ): Round? {
        val connection = URL("http://$host:${current.port}/v1/chat/completions").openConnection() as HttpURLConnection
        register(connection)
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.setRequestProperty("Content-Type", "application/json")
        // Sent with auth off too: the server ignores it then.
        connection.setRequestProperty("Authorization", "Bearer $secret")
        val status = try {
            connection.outputStream.use { it.write(body(messages, useTool).toByteArray()) }
            connection.responseCode
        } catch (e: ConnectException) {
            emit(TestChatEvent.Failed("server_not_running", "Server not running", null))
            return null
        }
        if (status != HttpURLConnection.HTTP_OK) {
            val text = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            emit(failure(text, status) ?: TestChatEvent.Failed("http_$status", text.take(200), status))
            return null
        }
        var model: String? = null
        var tokens: Int? = null
        var firstToken: Long? = null
        val calls = sortedMapOf<Int, PendingCall>()
        connection.inputStream.bufferedReader().use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data == "[DONE]") break
                val obj = json.parseToJsonElement(data).jsonObject
                failure(obj, status)?.let { emit(it); return null }
                if (model == null) model = (obj["model"] as? JsonPrimitive)?.contentOrNull
                (obj["usage"] as? JsonObject)?.let { tokens = (it["completion_tokens"] as? JsonPrimitive)?.intOrNull }
                val delta = ((obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("delta") as? JsonObject
                val text = (delta?.get("content") as? JsonPrimitive)?.contentOrNull
                if (!text.isNullOrEmpty()) {
                    if (firstToken == null) firstToken = nanoTime()
                    emit(TestChatEvent.Text(text))
                }
                if (useTool) (delta?.get("tool_calls") as? JsonArray)?.forEachIndexed { position, element ->
                    (element as? JsonObject)?.let { accumulate(calls, position, it) }
                }
            }
        }
        return Round(status, model, tokens, firstToken, calls.values.map { it.toData() })
    }

    /** A tool call being assembled from stream deltas. */
    private class PendingCall {
        var id = ""
        var name = ""
        val arguments = StringBuilder()

        fun toData() = ToolCallData(id, name, arguments.toString().ifBlank { "{}" })
    }

    /** Merges one `delta.tool_calls` entry by its `index`; id and name may repeat or arrive in pieces, arguments are concatenated. */
    private fun accumulate(calls: MutableMap<Int, PendingCall>, position: Int, entry: JsonObject) {
        val index = (entry["index"] as? JsonPrimitive)?.intOrNull ?: position
        val call = calls.getOrPut(index) { PendingCall() }
        (entry["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() && call.id.isEmpty() }?.let { call.id = it }
        val function = entry["function"] as? JsonObject ?: return
        (function["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { part ->
            if (call.name.isEmpty()) call.name = part else if (part != call.name) call.name += part
        }
        (function["arguments"] as? JsonPrimitive)?.contentOrNull?.let { call.arguments.append(it) }
    }

    private fun assistantToolCalls(calls: List<ToolCallData>): JsonObject = buildJsonObject {
        put("role", "assistant")
        put("content", JsonNull)
        putJsonArray("tool_calls") {
            calls.forEachIndexed { i, call ->
                addJsonObject {
                    put("id", callId(call, i))
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", call.name)
                        put("arguments", call.arguments)
                    }
                }
            }
        }
    }

    private fun callId(call: ToolCallData, index: Int) = call.id.ifEmpty { "call_$index" }

    private fun toolMessage(call: ToolCallData, index: Int): JsonObject = buildJsonObject {
        put("role", "tool")
        put("tool_call_id", callId(call, index))
        put("content", execute(call.name))
    }

    /** Runs a tool locally; the result is a JSON string. */
    private fun execute(name: String): String = when (name) {
        SAMPLE_TOOL_NAME -> buildJsonObject {
            put("time", OffsetDateTime.now(clock).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            put("timezone", clock.zone.id)
        }.toString()
        else -> buildJsonObject { put("error", "unknown tool") }.toString()
    }

    /** Network error → `connection_lost`, everything else (broken JSON, foreign service on the port) → `invalid_response`. */
    private fun failureFor(e: Exception): TestChatEvent.Failed = when (e) {
        is IOException -> TestChatEvent.Failed("connection_lost", e.message ?: e.javaClass.simpleName, null)
        else -> TestChatEvent.Failed("invalid_response", e.message?.take(200) ?: e.javaClass.simpleName, null)
    }

    private fun body(messages: List<JsonObject>, useTool: Boolean): String = buildJsonObject {
        putJsonArray("messages") { messages.forEach { add(it) } }
        if (useTool) putJsonArray("tools") {
            addJsonObject {
                put("type", "function")
                putJsonObject("function") {
                    put("name", SAMPLE_TOOL_NAME)
                    put("description", "Returns the current date and time of the device")
                    putJsonObject("parameters") {
                        put("type", "object")
                        putJsonObject("properties") {}
                    }
                }
            }
        }
        put("stream", true)
        putJsonObject("stream_options") { put("include_usage", true) }
        put("max_tokens", MAX_TOKENS)
    }.toString()

    private fun failure(text: String, status: Int): TestChatEvent.Failed? =
        runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()?.let { failure(it, status) }

    /** OpenAI error format `{"error":{"code","message"}}`. */
    private fun failure(obj: JsonObject, status: Int): TestChatEvent.Failed? {
        val error = obj["error"] as? JsonObject ?: return null
        val code = (error["code"] as? JsonPrimitive)?.contentOrNull ?: "unknown"
        val message = (error["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return TestChatEvent.Failed(code, message, status)
    }

    private companion object {
        const val MAX_TOKENS = 2048
        const val CONNECT_TIMEOUT_MS = 3_000
        const val READ_TIMEOUT_MS = 120_000
    }
}
