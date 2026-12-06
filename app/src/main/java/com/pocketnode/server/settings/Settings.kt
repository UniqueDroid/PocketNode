package com.pocketnode.server.settings

import com.pocketnode.server.engine.DEFAULT_CONTEXT_TOKENS

/** AUTO = GPU with fallback to the CPU. */
enum class AcceleratorPreference { AUTO, GPU, CPU }

data class Settings(
    val port: Int = DEFAULT_PORT,
    /** Turns off the API key check for `/v1` (never for the web admin). */
    val authDisabled: Boolean = false,
    val selectedModel: String? = null,
    val accelerator: AcceleratorPreference = AcceleratorPreference.AUTO,
    val autoSwitch: Boolean = true,
    val corsEnabled: Boolean = false,
    /** true as long as the user wants the server to keep running. */
    val serverWanted: Boolean = false,
    /** Start after booting if the server was running before. */
    val autostart: Boolean = false,
    /** Unload the model after this many minutes without a request; 0 = never. */
    val idleUnloadMinutes: Int = 0,
    /** Open the dark server mode screen when the server runs and the app is in the foreground. */
    val serverModeOnStart: Boolean = false,
    /** Absolute path of an extra folder with `.litertlm` files on the device storage; `null` = none. */
    val modelFolder: String? = null,
    /** Keep the last LiteRT conversation so follow-up requests do not re-read the whole history. */
    val conversationReuse: Boolean = true,
    /** Lets the server download images from links (and later search the web). `data:` images work without it. */
    val internetAccess: Boolean = true,
    /** Context size (tokens) for models with a dynamic context, one of `CONTEXT_SIZES`; applies from the next load. */
    val contextTokens: Int = DEFAULT_CONTEXT_TOKENS,
) {
    companion object {
        const val DEFAULT_PORT = 8080
        val PORT_RANGE = 1024..65535
        val IDLE_UNLOAD_RANGE = 0..240
    }
}
