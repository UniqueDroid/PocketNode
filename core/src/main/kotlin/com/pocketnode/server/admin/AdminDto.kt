package com.pocketnode.server.admin

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

// Wire types of `/admin/api`. Every field has a snake_case wire name; null fields are left out (see ApiJson).

/** Answer of `GET /admin/api/state`; needs no session. */
@Serializable
data class AdminStateDto(
    @SerialName("signed_in") val signedIn: Boolean,
    @SerialName("password_set") val passwordSet: Boolean,
    val version: String,
)

@Serializable
data class AdminLoginRequest(val password: String)

/** Server and engine state for the overview. [heat] is `admit`, `reject_new` or `abort_running`. */
@Serializable
data class AdminStatus(
    val running: Boolean,
    val port: Int,
    /** Base URLs of the API, one per local address. */
    val endpoints: List<String>,
    val model: String?,
    val loading: String?,
    @SerialName("load_progress") val loadProgress: Float?,
    val accelerator: String?,
    val profile: String?,
    @SerialName("tokens_per_second") val tokensPerSecond: Double?,
    @SerialName("model_memory_mb") val modelMemoryMb: Long?,
    @SerialName("free_memory_mb") val freeMemoryMb: Long?,
    val queue: Int,
    @SerialName("running_requests") val runningRequests: Int,
    @SerialName("battery_c") val batteryC: Double?,
    val thermal: String?,
    val heat: String,
    @SerialName("reuse_share") val reuseShare: Double?,
    @SerialName("requests_today") val requestsToday: Int,
    @SerialName("active_keys") val activeKeys: Int,
    @SerialName("auth_disabled") val authDisabled: Boolean,
    @SerialName("context_tokens") val contextTokens: Int?,
    /** The loaded model's file fixes its context size; the context setting does not apply to it. */
    @SerialName("context_fixed") val contextFixed: Boolean = false,
)

/** A model file. [source] is `imported` or `folder`. */
@Serializable
data class AdminModel(
    val id: String,
    val name: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    val source: String,
    val loaded: Boolean,
    val profiled: Boolean,
    /** Whether the model can read images. */
    val vision: Boolean,
)

/** The settings the web admin may change. */
@Serializable
data class AdminSettings(
    val port: Int,
    @SerialName("auth_disabled") val authDisabled: Boolean,
    val accelerator: String,
    @SerialName("auto_switch") val autoSwitch: Boolean,
    @SerialName("cors_enabled") val corsEnabled: Boolean,
    val autostart: Boolean,
    @SerialName("idle_unload_minutes") val idleUnloadMinutes: Int,
    @SerialName("conversation_reuse") val conversationReuse: Boolean,
    @SerialName("internet_access") val internetAccess: Boolean,
    /** Context size for models with a dynamic context, one of [com.pocketnode.server.engine.CONTEXT_SIZES]. */
    @SerialName("context_tokens") val contextTokens: Int,
)

/** A partial settings change: null fields stay as they are. */
@Serializable
data class AdminSettingsPatch(
    val port: Int? = null,
    @SerialName("auth_disabled") val authDisabled: Boolean? = null,
    val accelerator: String? = null,
    @SerialName("auto_switch") val autoSwitch: Boolean? = null,
    @SerialName("cors_enabled") val corsEnabled: Boolean? = null,
    val autostart: Boolean? = null,
    @SerialName("idle_unload_minutes") val idleUnloadMinutes: Int? = null,
    @SerialName("conversation_reuse") val conversationReuse: Boolean? = null,
    @SerialName("internet_access") val internetAccess: Boolean? = null,
    @SerialName("context_tokens") val contextTokens: Int? = null,
)

/** Body of `POST /models/{id}/load`; an empty body is a normal load. [force] skips the memory check ("load anyway"). */
@Serializable
data class AdminLoadRequest(val force: Boolean = false)

/** Result of a settings change: whether the server restarts now, and the port it will listen on. */
@Serializable
data class SettingsChange(val restarting: Boolean, val port: Int)

/** State of the engine measurement; [result] is the profile as the app stores it, once there is one. */
@Serializable
data class AdminOptimization(
    val running: Boolean,
    @SerialName("model_id") val modelId: String?,
    val progress: String?,
    val result: JsonElement?,
)

@Serializable
data class AdminOptimizeRequest(@SerialName("model_id") val modelId: String? = null)

/** One entry of the app's event log. [seq] grows by one per entry; [level] is `info`, `warn` or `error`. */
@Serializable
data class AdminLogEntry(
    val seq: Long,
    @SerialName("time_millis") val timeMillis: Long,
    val level: String,
    val message: String,
    val detail: String?,
)

/** An API key as the web admin shows it. Never carries the hash or the secret. */
@Serializable
data class AdminKeyDto(
    val id: String,
    val name: String,
    val prefix: String,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("last_used_at") val lastUsedAt: Long?,
    val requests: Long,
    val blocked: Boolean,
)

/** A new key with its secret; the only answer that ever contains a secret. */
@Serializable
data class CreatedKeyDto(val key: AdminKeyDto, val secret: String)

@Serializable
data class AdminCreateKeyRequest(val name: String)

@Serializable
data class AdminKeyPatch(val name: String? = null, val blocked: Boolean? = null)

fun ApiKey.toAdminDto() = AdminKeyDto(id, name, prefix, createdAt, lastUsedAt, requests, blocked)
