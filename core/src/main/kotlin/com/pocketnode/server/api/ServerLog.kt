package com.pocketnode.server.api

/** The server's log. On the desktop it goes to stderr; in the app it goes to Logcat and the event list. */
fun interface ServerLog {
    fun log(level: Level, message: String, error: Throwable?)

    enum class Level { INFO, WARN, ERROR }

    companion object {
        val Stderr = ServerLog { level, message, error ->
            System.err.println("$level $message")
            error?.printStackTrace()
        }
    }
}
