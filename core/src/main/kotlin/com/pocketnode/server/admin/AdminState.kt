package com.pocketnode.server.admin

/**
 * Web admin state that outlives a server restart: one instance per app process, passed to every `ApiDeps`.
 * Keeping it outside `ApiDeps` is what lets sessions, the request log and the throttle survive a restart.
 */
class AdminState(
    val keys: ApiKeyStore,
    val requests: RequestLog = RequestLog(),
    val sessions: SessionStore = SessionStore(),
    val throttle: LoginThrottle = LoginThrottle(),
)
