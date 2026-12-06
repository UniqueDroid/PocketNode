package com.pocketnode.server.api

import com.pocketnode.server.engine.GenerationEvent
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString

/** Generation failed after the stream had already started. */
private class GenerationFailed(cause: Throwable) : Exception(cause)

/**
 * Answers a chat request as an SSE stream.
 *
 * Errors before the first event (queue full, model missing) are thrown and produce
 * a normal error response with a status code. Errors after that are written into the stream as
 * `data: {"error":…}`, and the stream then ends without `[DONE]`. If the client disconnects or does not
 * accept an event for longer than [writeTimeoutMs], the generation is aborted.
 *
 * The model name comes from the [GenerationEvent.Started] event. The response only begins with the
 * first event after that, so that even an error before the first token still gets a status code.
 */
suspend fun ApplicationCall.respondChatStream(
    events: Flow<GenerationEvent>,
    completionId: String,
    includeUsage: Boolean,
    writeTimeoutMs: Long = 30_000,
    log: ServerLog = ServerLog.Stderr,
): Unit = coroutineScope {
    val channel = Channel<GenerationEvent>(Channel.RENDEZVOUS)
    val producer = launch {
        try {
            events.collect { channel.send(it) }
            channel.close()
        } catch (e: CancellationException) {
            channel.close(e)
            throw e
        } catch (e: Throwable) {
            channel.close(e)
        }
    }

    var modelName = "unknown"
    var first = channel.receiveCatching()
    while (true) {
        first.exceptionOrNull()?.let { throw it }
        val event = first.getOrNull()
        if (event !is GenerationEvent.Started) break
        modelName = event.model.id
        first = channel.receiveCatching()
    }

    val created = nowSeconds()
    fun chunk(delta: Delta, finishReason: String? = null) = ApiJson.encodeToString(
        ChatCompletionChunk(
            id = completionId,
            created = created,
            model = modelName,
            choices = listOf(ChunkChoice(delta = delta, finishReason = finishReason)),
        ),
    )

    // The web chat's stream already has "no-store" from the admin headers; one Cache-Control is enough.
    if (response.headers[HttpHeaders.CacheControl] == null) response.header(HttpHeaders.CacheControl, "no-cache")
    response.header("X-Accel-Buffering", "no")
    try {
        respondBytesWriter(contentType = ContentType.Text.EventStream) {
            suspend fun send(data: String) = withTimeout(writeTimeoutMs) {
                writeStringUtf8("data: $data\n\n")
                flush()
            }
            try {
                send(chunk(Delta(role = "assistant", content = "")))
                var event = first.getOrNull()
                while (event != null) {
                    when (event) {
                        is GenerationEvent.Started -> Unit
                        is GenerationEvent.Token -> send(chunk(Delta(content = event.text)))
                        is GenerationEvent.ToolCalls -> send(
                            chunk(
                                Delta(
                                    toolCalls = event.calls.mapIndexed { index, call ->
                                        DeltaToolCall(index, call.id, function = FunctionCallDto(call.name, call.argumentsJson))
                                    },
                                ),
                            ),
                        )
                        is GenerationEvent.Done -> {
                            send(chunk(Delta(), event.reason.wireName()))
                            val usage = event.usage
                            if (includeUsage && usage != null) {
                                send(
                                    ApiJson.encodeToString(
                                        ChatCompletionChunk(
                                            id = completionId,
                                            created = created,
                                            model = modelName,
                                            choices = emptyList(),
                                            usage = usage.toDto(),
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                    val next = channel.receiveCatching()
                    next.exceptionOrNull()?.let { throw GenerationFailed(it) }
                    event = next.getOrNull()
                }
                send("[DONE]")
            } catch (e: GenerationFailed) {
                val cause = e.cause!!
                if (cause is CancellationException) throw cause
                val error = cause.toApiError()
                // The chat handler logs its failures itself, once per request.
                if (error.code == "internal_error" && !logsOwnFailure) {
                    log.log(ServerLog.Level.ERROR, "Generation failed in a running stream", cause)
                }
                send(ApiJson.encodeToString(error.toBody()))
            } catch (e: TimeoutCancellationException) {
                // The client is no longer reading. The stream is abandoned so the engine is freed.
                log.log(ServerLog.Level.WARN, "Stream abandoned: client accepted nothing for $writeTimeoutMs ms", null)
            } finally {
                // Also applies when writing fails because the client has disconnected.
                producer.cancel()
            }
        }
    } catch (e: Throwable) {
        // Depending on the engine, the writer only runs after respondBytesWriter returns.
        // That is why the producer is stopped here only on failure, otherwise in the writer itself.
        producer.cancel()
        throw e
    }
}
