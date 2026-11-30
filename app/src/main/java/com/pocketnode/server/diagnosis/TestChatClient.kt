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
    data class Finished(val metrics: TestChatMetrics) : TestChatEvent
    data class Failed(val code: String, val message: String, val httpStatus: Int?) : TestChatEvent
}

/** Erzeugungsrate ab dem ersten Token; null, wenn Werte fehlen oder keine Zeit verging. */
fun tokensPerSecond(tokens: Int?, firstTokenNs: Long?, endNs: Long): Double? {
    if (tokens == null || firstTokenNs == null || endNs <= firstTokenNs) return null
    return tokens / ((endNs - firstTokenNs) / 1e9)
}

/**
 * Fragt die eigene API über 127.0.0.1 ab, genau wie ein Client im WLAN: API-Key, JSON, Streaming.
 * Abbrechen des Flows trennt die Verbindung; der Server beendet die Generierung dann von selbst.
 */
class TestChatClient(
    private val settings: suspend () -> Settings,
    private val host: String = "127.0.0.1",
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Das Lesen blockiert in einem eigenen IO-Job. Wird der Flow abgebrochen, schließt `awaitClose`
     * die Verbindung sofort; das reißt auch ein Lesen heraus, das noch auf den ersten Token wartet
     * (der Server schickt die Kopfzeilen erst mit dem ersten Token, also nach Laden und Warteschlange).
     */
    fun ask(prompt: String): Flow<TestChatEvent> = channelFlow {
        val current = try {
            settings()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            send(TestChatEvent.Failed("invalid_settings", e.message ?: e.javaClass.simpleName, null))
            return@channelFlow
        }
        val connection = URL("http://$host:${current.port}/v1/chat/completions").openConnection() as HttpURLConnection
        launch(Dispatchers.IO) {
            try {
                exchange(connection, current, prompt) { send(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Nach einem Abbruch ist der Fehler nur die Folge des Schließens, keine Meldung wert.
                if (isActive) send(failureFor(e))
            } finally {
                channel.close()
            }
        }
        awaitClose { connection.disconnect() }
    }

    private suspend fun exchange(
        connection: HttpURLConnection,
        current: Settings,
        prompt: String,
        emit: suspend (TestChatEvent) -> Unit,
    ) {
        val start = nanoTime()
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.setRequestProperty("Content-Type", "application/json")
        if (!current.authDisabled) connection.setRequestProperty("Authorization", "Bearer ${current.apiKey}")
        val status = try {
            connection.outputStream.use { it.write(body(prompt).toByteArray()) }
            connection.responseCode
        } catch (e: ConnectException) {
            emit(TestChatEvent.Failed("server_not_running", "Server läuft nicht", null))
            return
        }
        if (status != HttpURLConnection.HTTP_OK) {
            val text = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            emit(failure(text, status) ?: TestChatEvent.Failed("http_$status", text.take(200), status))
            return
        }
        var model: String? = null
        var tokens: Int? = null
        var firstToken: Long? = null
        connection.inputStream.bufferedReader().use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data == "[DONE]") break
                val obj = json.parseToJsonElement(data).jsonObject
                failure(obj, status)?.let { emit(it); return }
                if (model == null) model = (obj["model"] as? JsonPrimitive)?.contentOrNull
                (obj["usage"] as? JsonObject)?.let { tokens = (it["completion_tokens"] as? JsonPrimitive)?.intOrNull }
                val delta = ((obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)
                    ?.let { it["delta"] as? JsonObject }
                    ?.let { (it["content"] as? JsonPrimitive)?.contentOrNull }
                if (!delta.isNullOrEmpty()) {
                    if (firstToken == null) firstToken = nanoTime()
                    emit(TestChatEvent.Text(delta))
                }
            }
        }
        val end = nanoTime()
        emit(
            TestChatEvent.Finished(
                TestChatMetrics(
                    httpStatus = status,
                    model = model,
                    firstTokenMs = firstToken?.let { (it - start) / 1_000_000 },
                    totalMs = (end - start) / 1_000_000,
                    completionTokens = tokens,
                    tokensPerSecond = tokensPerSecond(tokens, firstToken, end),
                ),
            ),
        )
    }

    /** Netzfehler → `connection_lost`, alles andere (kaputtes JSON, fremder Dienst am Port) → `invalid_response`. */
    private fun failureFor(e: Exception): TestChatEvent.Failed = when (e) {
        is IOException -> TestChatEvent.Failed("connection_lost", e.message ?: e.javaClass.simpleName, null)
        else -> TestChatEvent.Failed("invalid_response", e.message?.take(200) ?: e.javaClass.simpleName, null)
    }

    private fun body(prompt: String): String = buildJsonObject {
        putJsonArray("messages") {
            addJsonObject {
                put("role", "user")
                put("content", prompt)
            }
        }
        put("stream", true)
        putJsonObject("stream_options") { put("include_usage", true) }
        put("max_tokens", MAX_TOKENS)
    }.toString()

    private fun failure(text: String, status: Int): TestChatEvent.Failed? =
        runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()?.let { failure(it, status) }

    /** OpenAI-Fehlerformat `{"error":{"code","message"}}`. */
    private fun failure(obj: JsonObject, status: Int): TestChatEvent.Failed? {
        val error = obj["error"] as? JsonObject ?: return null
        val code = (error["code"] as? JsonPrimitive)?.contentOrNull ?: "unknown"
        val message = (error["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return TestChatEvent.Failed(code, message, status)
    }

    private companion object {
        const val MAX_TOKENS = 512
        const val CONNECT_TIMEOUT_MS = 3_000
        const val READ_TIMEOUT_MS = 120_000
    }
}
