package com.pocketnode.server.engine.litert

import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.Role
import kotlin.random.Random

/** A request split the way LiteRT-LM needs it: system instruction, history, new user message. */
data class ConversationPlan(
    /** All system messages, joined with a blank line. */
    val systemInstruction: String?,
    /** All messages except system messages and the last user message, in order. */
    val history: List<ChatMessage>,
    val lastUserText: String,
    val sampler: SamplerValues,
    val maxOutputTokens: Int?,
)

data class SamplerValues(val topK: Int, val topP: Double, val temperature: Double, val seed: Int)

private const val DEFAULT_TOP_K = 40
private const val DEFAULT_TOP_P = 0.95
private const val DEFAULT_TEMPERATURE = 1.0

/**
 * Throws [IllegalArgumentException] if the last message is not from the user.
 * Every request gets a new seed, otherwise the same question would always produce the same answer.
 */
fun GenerationRequest.toConversationPlan(nextSeed: () -> Int = { Random.nextInt(1, Int.MAX_VALUE) }): ConversationPlan {
    val last = messages.lastOrNull()
    require(last != null && last.role == Role.USER) { "The last message must have the role 'user'" }
    val system = messages.filter { it.role == Role.SYSTEM }.map { it.text }
    val history = messages.dropLast(1).filter { it.role != Role.SYSTEM }
    // Sampling is applied even without client values: LiteRT-LM's defaults use a fixed seed,
    // so the same question would always give the same answer. temperature 1.0 matches the OpenAI default.
    val sampler = SamplerValues(
        topK = sampling.topK ?: DEFAULT_TOP_K,
        topP = sampling.topP ?: DEFAULT_TOP_P,
        temperature = sampling.temperature ?: DEFAULT_TEMPERATURE,
        seed = nextSeed(),
    )
    return ConversationPlan(
        systemInstruction = system.takeIf { it.isNotEmpty() }?.joinToString("\n\n"),
        history = history,
        lastUserText = last.text,
        sampler = sampler,
        maxOutputTokens = maxTokens,
    )
}
