package com.pocketnode.server.admin

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.pocketnode.server.EventLog
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.FakeBackend
import com.pocketnode.server.engine.InMemoryModelCatalog
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.engine.ModelSource
import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.profile.DeviceIdentity
import com.pocketnode.server.profile.HardwareCapabilities
import com.pocketnode.server.profile.ProfileCoordinator
import com.pocketnode.server.profile.ProfileStore
import com.pocketnode.server.service.FailureCause
import com.pocketnode.server.service.ServerController
import com.pocketnode.server.service.ServerStatus
import com.pocketnode.server.settings.AcceleratorPreference
import com.pocketnode.server.settings.SettingsChanges
import com.pocketnode.server.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppAdminBackendTest {
    @TempDir
    lateinit var dir: File

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val catalog = InMemoryModelCatalog(
        listOf(
            ModelFile("m1", "/models/m1.litertlm", 1_000),
            ModelFile("m2", "/models/m2.litertlm", 2_000),
            ModelFile("big", "/storage/AI/big.litertlm", 3_000, ModelSource.FOLDER),
        ),
    )
    private val store by lazy { SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { File(dir, "s.preferences_pb") }) }
    private val heat = MutableStateFlow(HeatReading(ThermalLevel.NONE, 31.5))
    private val eventLog = EventLog()
    private val admin = AdminState(ApiKeyStore(InMemoryKeyPersistence())).also { runBlocking { it.keys.init() } }
    private val controllers = mutableListOf<ServerController>()
    private var restarts = 0

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun profiles() = ProfileCoordinator(
        store = ProfileStore(File(dir, "files"), File(dir, "cache"), { emptyList() }, ServerLog { _, _, _ -> }),
        identity = DeviceIdentity("Google", "Pixel 7 Pro", "cheetah", "Google", "Tensor G2"),
        capabilities = HardwareCapabilities(File(dir, "npu"), vendorLibDirs = emptyList()),
        threadOptions = listOf(2),
        litertlmVersion = "0.20.0",
        ramMb = 12000,
        androidApi = 36,
        appVersion = "0.1.0",
        today = { "2026-12-04" },
        log = ServerLog { _, _, _ -> },
        recommendedThreads = { 2 },
    )

    private fun setUp(
        backend: FakeBackend = FakeBackend(),
        profiles: ProfileCoordinator? = null,
        password: String? = "pbkdf2-sha256\$1\$c2FsdA==\$aGFzaA==",
        /** null: the real check of the controller. */
        portAvailable: ((Int) -> Boolean)? = null,
    ): Pair<ServerController, AppAdminBackend> {
        lateinit var adminBackend: AppAdminBackend
        val controller = ServerController(
            store, catalog, { backend }, { 2 }, eventLog, scope, admin,
            host = "127.0.0.1", heat = heat, profiles = profiles, adminBackend = { adminBackend },
        ).also { controllers += it }
        val changes = SettingsChanges(store, isRunning = { controller.status.value is ServerStatus.Running }, restart = { restarts++ })
        adminBackend = AppAdminBackend(
            controller = controller,
            settingsStore = store,
            settingsChanges = changes,
            catalog = catalog,
            state = admin,
            eventLog = eventLog,
            passwordHash = { password },
            heat = heat,
            scope = scope,
            profiles = profiles,
            addresses = { listOf("192.168.1.20", "100.64.0.7") },
            freeMemoryBytes = { 3L * 1024 * 1024 * 1024 },
            processMemoryBytes = { 2L * 1024 * 1024 * 1024 },
            portAvailable = portAvailable ?: controller::portAvailable,
        )
        return controller to adminBackend
    }

    @AfterTest
    fun tearDown() = runBlocking {
        controllers.forEach { it.stop() }
        scope.coroutineContext[Job]!!.cancelAndJoin()
    }

    @Test
    fun `app admin backend maps engine state, models and settings`() = runBlocking {
        val port = freePort()
        store.update { it.copy(port = port, accelerator = AcceleratorPreference.CPU, idleUnloadMinutes = 15) }
        admin.keys.create("Laptop")
        admin.keys.setBlocked(admin.keys.create("Old phone").key.id, true)
        val (controller, backend) = setUp()
        controller.start()
        backend.load("m2")

        val status = backend.status()
        assertTrue(status.running)
        assertEquals(port, status.port)
        assertEquals(listOf("http://192.168.1.20:$port/v1", "http://100.64.0.7:$port/v1"), status.endpoints)
        assertEquals("m2", status.model)
        assertNull(status.loading)
        assertNull(status.loadProgress)
        assertEquals("cpu", status.accelerator)
        assertEquals(4096, status.contextTokens)
        assertFalse(status.contextFixed)
        assertEquals(2048L, status.modelMemoryMb)
        assertEquals(3072L, status.freeMemoryMb)
        assertEquals(0, status.queue)
        assertEquals(0, status.runningRequests)
        assertEquals(31.5, status.batteryC)
        assertEquals("none", status.thermal)
        assertEquals("admit", status.heat)
        assertNull(status.profile)
        assertNull(status.reuseShare)
        assertEquals(0, status.requestsToday)
        assertEquals(1, status.activeKeys)
        assertFalse(status.authDisabled)

        val models = backend.models()
        assertEquals(listOf("m1", "m2", "big"), models.map { it.id })
        assertEquals(listOf("m1.litertlm", "m2.litertlm", "big.litertlm"), models.map { it.name })
        assertEquals(listOf(1_000L, 2_000L, 3_000L), models.map { it.sizeBytes })
        assertEquals(listOf("imported", "imported", "folder"), models.map { it.source })
        assertEquals(listOf(false, true, false), models.map { it.loaded })
        assertEquals(listOf(false, false, false), models.map { it.profiled })

        assertEquals(
            AdminSettings(
                port = port, authDisabled = false, accelerator = "cpu", autoSwitch = true, corsEnabled = false,
                autostart = false, idleUnloadMinutes = 15, conversationReuse = true, internetAccess = true,
                contextTokens = 16384,
            ),
            backend.settings(),
        )
        assertEquals("pbkdf2-sha256\$1\$c2FsdA==\$aGFzaA==", backend.passwordHash())

        backend.unload()
        assertNull(backend.status().model)
        assertNull(backend.status().contextTokens)
        assertNull(backend.status().modelMemoryMb)
        // The selection stays for the next start, like an idle unload.
        assertEquals("m2", store.current().selectedModel)
    }

    @Test
    fun `admin settings expose and patch internet_access`() = runBlocking {
        val (controller, backend) = setUp()
        store.update { it.copy(port = freePort()) }
        controller.start()
        assertTrue(backend.settings().internetAccess)
        val change = backend.updateSettings(AdminSettingsPatch(internetAccess = false))
        assertEquals(false, change.restarting)
        assertFalse(store.current().internetAccess)
        assertFalse(backend.settings().internetAccess)
        assertEquals(0, restarts)
        assertFalse(backend.updateSettings(AdminSettingsPatch(autostart = true)).restarting)
        assertFalse(backend.settings().internetAccess, "a patch without the field keeps it")
    }

    @Test
    fun `admin models report vision`() = runBlocking {
        store.update { it.copy(port = freePort()) }
        val (controller, backend) = setUp(FakeBackend(vision = true, textOnlyModels = setOf("m2")))
        controller.start()
        assertEquals(listOf(true, false, true), backend.models().map { it.vision })
        backend.load("m2")
        assertEquals(listOf(true, false, true), backend.models().map { it.vision })
    }

    @Test
    fun `status of a stopped server has no endpoints and the saved port`() = runBlocking {
        val port = freePort()
        store.update { it.copy(port = port, authDisabled = true) }
        val (_, backend) = setUp()
        val status = backend.status()
        assertFalse(status.running)
        assertEquals(port, status.port)
        assertEquals(emptyList(), status.endpoints)
        assertNull(status.model)
        assertTrue(status.authDisabled)
        assertEquals(0, status.activeKeys)
    }

    @Test
    fun `loading an unknown model fails with the engine error`() = runBlocking<Unit> {
        store.update { it.copy(port = freePort()) }
        val (controller, backend) = setUp()
        controller.start()
        assertIs<EngineException>(runCatching { backend.load("nope") }.exceptionOrNull())
    }

    @Test
    fun `settings change is saved and reports a restart without restarting`() = runBlocking {
        val port = freePort()
        store.update { it.copy(port = port) }
        val (controller, backend) = setUp()
        controller.start()
        val next = freePort()

        assertEquals(SettingsChange(restarting = true, port = next), backend.updateSettings(AdminSettingsPatch(port = next)))
        assertEquals(next, store.current().port)
        assertEquals(next, backend.settings().port)
        assertEquals(0, restarts, "the route restarts after answering")
        assertEquals(port, (controller.status.value as ServerStatus.Running).port)

        val change = backend.updateSettings(
            AdminSettingsPatch(autostart = true, authDisabled = true, conversationReuse = false, contextTokens = 65536),
        )
        assertEquals(SettingsChange(restarting = false, port = next), change)
        assertEquals(
            AdminSettings(
                port = next, authDisabled = true, accelerator = "auto", autoSwitch = true, corsEnabled = false,
                autostart = true, idleUnloadMinutes = 0, conversationReuse = false, internetAccess = true,
                contextTokens = 65536,
            ),
            backend.settings(),
        )
        assertTrue(backend.updateSettings(AdminSettingsPatch(accelerator = "GPU")).restarting)
        assertEquals(AcceleratorPreference.GPU, store.current().accelerator)
    }

    @Test
    fun `a port change from the browser answers, restarts on the new port and keeps the session`() = runBlocking {
        val port = freePort()
        store.update { it.copy(port = port) }
        val (controller, _) = setUp(password = PasswordHasher.hash("admin-password", 1_000))
        controller.start()
        val login = send(port, "POST", "/admin/api/login", """{"password":"admin-password"}""")
        assertEquals(200, login.statusCode(), login.body())
        val cookie = login.headers().firstValue("Set-Cookie").get().substringBefore(';')
        val next = freePort()

        val patch = send(port, "PATCH", "/admin/api/settings", """{"port":$next}""", cookie)
        assertEquals(200, patch.statusCode(), patch.body())
        assertEquals("""{"restarting":true,"port":$next}""", patch.body())

        // The restart runs after the answer. The new server can answer (same session, 200) a moment before the
        // controller reports Running with the new port, so poll until the status itself says so, within a generous deadline.
        var status: HttpResponse<String>? = null
        withTimeout(30_000) {
            while (true) {
                delay(50)
                status = runCatching { send(next, "GET", "/admin/api/status", cookie = cookie) }.getOrNull()
                val body = status?.body().orEmpty()
                if (status?.statusCode() == 200 && "\"running\":true" in body && "\"port\":$next" in body &&
                    (controller.status.value as? ServerStatus.Running)?.port == next
                ) break
            }
        }
        val body = assertNotNull(status).body()
        assertEquals(200, status!!.statusCode(), body)
        assertTrue("\"port\":$next" in body, body)
        assertTrue("\"running\":true" in body, body)
        assertEquals(next, (controller.status.value as ServerStatus.Running).port)
        assertTrue(runCatching { ServerSocket(port).close() }.isSuccess, "the old port is free again")
    }

    private val http = HttpClient.newHttpClient()

    private fun send(port: Int, method: String, path: String, body: String? = null, cookie: String? = null): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
                .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
                .header("Content-Type", "application/json")
                .header("X-PocketNode-Admin", "1")
                .apply { if (cookie != null) header("Cookie", cookie) }
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    @Test
    fun `a port change from the browser to a busy port is 409 port_in_use and changes nothing`() = runBlocking {
        val port = freePort()
        store.update { it.copy(port = port) }
        val (controller, _) = setUp(password = PasswordHasher.hash("admin-password", 1_000))
        controller.start()
        val login = send(port, "POST", "/admin/api/login", """{"password":"admin-password"}""")
        assertEquals(200, login.statusCode(), login.body())
        val cookie = login.headers().firstValue("Set-Cookie").get().substringBefore(';')
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { busy ->
            val patch = send(port, "PATCH", "/admin/api/settings", """{"port":${busy.localPort},"autostart":true}""", cookie)
            assertEquals(409, patch.statusCode(), patch.body())
            assertTrue("\"code\":\"port_in_use\"" in patch.body(), patch.body())
            assertEquals(port, store.current().port)
            assertFalse(store.current().autostart, "nothing of the change is saved")
            // No restart: the server keeps answering on the old port with the same session.
            delay(300)
            assertEquals(port, (controller.status.value as ServerStatus.Running).port)
            assertEquals(200, send(port, "GET", "/admin/api/status", cookie = cookie).statusCode())
            assertTrue(eventLog.entries.value.none { "could not start" in it.message }, eventLog.entries.value.toString())
        }
    }

    @Test
    fun `a restart that cannot bind the new port goes back to the old port`() = runBlocking {
        val port = freePort()
        store.update { it.copy(port = port) }
        // The check before saving passes; another program takes the port before the restart binds it.
        val (controller, backend) = setUp(portAvailable = { true })
        controller.start()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { busy ->
            val next = busy.localPort
            assertEquals(SettingsChange(restarting = true, port = next), backend.updateSettings(AdminSettingsPatch(port = next)))
            backend.restartInBackground()
            withTimeout(15_000) {
                while (eventLog.entries.value.none { it.message == "Port $next in use, back on port $port" }) delay(20)
                while ((controller.status.value as? ServerStatus.Running)?.port != port) delay(20)
            }
            val warning = eventLog.entries.value.single { it.message == "Port $next in use, back on port $port" }
            assertEquals(ServerLog.Level.WARN, warning.level)
            assertEquals(port, store.current().port)
            assertEquals(port, backend.settings().port)
            assertEquals(200, send(port, "GET", "/admin/api/state").statusCode())
        }
    }

    @Test
    fun `a failed restart on the old port after a fallback stays failed`() = runBlocking {
        val port = freePort()
        store.update { it.copy(port = port) }
        val (controller, backend) = setUp(portAvailable = { true })
        controller.start()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { busy ->
            val next = busy.localPort
            backend.updateSettings(AdminSettingsPatch(port = next))
            controller.stop()
            // The old port is taken too while the server is down.
            ServerSocket(port, 50, InetAddress.getByName("127.0.0.1")).use {
                controller.start()
                assertEquals(ServerStatus.Failed(FailureCause.PortInUse(next)), controller.status.value)
                backend.restartInBackground()
                withTimeout(15_000) {
                    while (eventLog.entries.value.none { it.message == "Port $next in use, back on port $port" }) delay(20)
                    while (controller.status.value != ServerStatus.Failed(FailureCause.PortInUse(port))) delay(20)
                }
                assertEquals(port, store.current().port)
                // One try on the old port, no loop.
                delay(300)
                assertEquals(1, eventLog.entries.value.count { it.message.startsWith("Port $next in use") })
                assertEquals(ServerStatus.Failed(FailureCause.PortInUse(port)), controller.status.value)
            }
        }
    }

    @Test
    fun `settings change on a stopped server needs no restart`() = runBlocking {
        val (_, backend) = setUp()
        assertEquals(SettingsChange(restarting = false, port = 9090), backend.updateSettings(AdminSettingsPatch(port = 9090, corsEnabled = true)))
        assertTrue(store.current().corsEnabled)
    }

    @Test
    fun `invalid settings are rejected and nothing is saved`() = runBlocking {
        val (_, backend) = setUp()
        val port = assertFailsWith<IllegalArgumentException> { backend.updateSettings(AdminSettingsPatch(port = 80, autostart = true)) }
        assertEquals("The port must be between 1024 and 65535", port.message)
        assertFailsWith<IllegalArgumentException> { backend.updateSettings(AdminSettingsPatch(idleUnloadMinutes = 500)) }
        assertFailsWith<IllegalArgumentException> { backend.updateSettings(AdminSettingsPatch(accelerator = "tpu")) }
        val saved = store.current()
        assertEquals(8080, saved.port)
        assertFalse(saved.autostart)
        assertEquals(AcceleratorPreference.AUTO, saved.accelerator)
    }

    @Test
    fun `restart in background restarts the running server without blocking`() = runBlocking {
        val port = freePort()
        store.update { it.copy(port = port) }
        val (controller, backend) = setUp()
        controller.start()
        val next = freePort()
        store.update { it.copy(port = next) }
        backend.restartInBackground()
        withTimeout(5_000) { while ((controller.status.value as? ServerStatus.Running)?.port != next) delay(20) }
    }

    @Test
    fun `log returns the entries after a sequence number`() {
        val (_, backend) = setUp()
        eventLog.log(ServerLog.Level.INFO, "first", null)
        eventLog.log(ServerLog.Level.WARN, "second", IllegalStateException("boom"))
        eventLog.log(ServerLog.Level.ERROR, "third", null)

        val all = backend.log(0).takeLast(3)
        assertEquals(listOf("first", "second", "third"), all.map { it.message })
        assertEquals(listOf("info", "warn", "error"), all.map { it.level })
        assertEquals("IllegalStateException: boom", all[1].detail)
        assertEquals(listOf(all[0].seq + 1, all[0].seq + 2), listOf(all[1].seq, all[2].seq))
        assertEquals(listOf("second", "third"), backend.log(all[0].seq).map { it.message })
        assertEquals(emptyList(), backend.log(all[2].seq))
    }

    @Test
    fun `log sequence keeps growing when old entries drop out`() {
        val small = EventLog(capacity = 2)
        repeat(5) { small.log(ServerLog.Level.INFO, "line $it", null) }
        assertEquals(listOf(4L, 5L), small.entries.value.map { it.seq })
    }

    @Test
    fun `optimization start, progress and result`() = runBlocking {
        val profiles = profiles()
        val (_, backend) = setUp(backend = FakeBackend(loadDelayMs = 300), profiles = profiles)
        val idle = backend.optimization()
        assertFalse(idle.running)
        assertNull(idle.modelId)
        assertNull(idle.result)

        assertTrue(backend.startOptimization("m1"))
        val running = backend.optimization()
        assertTrue(running.running)
        assertFalse(backend.startOptimization("m2"), "a second measurement is not started")
        withTimeout(5_000) { while (backend.optimization().progress?.startsWith("Candidate") != true) delay(10) }
        assertEquals("m1", backend.optimization().modelId)

        withTimeout(20_000) { while (backend.optimization().running) delay(20) }
        val done = backend.optimization()
        assertNull(done.modelId)
        assertNull(done.progress)
        val result = assertNotNull(done.result).jsonObject
        assertEquals("m1.litertlm", result.getValue("modelName").jsonPrimitive.content)
        assertTrue(result.containsKey("candidates"))
        assertEquals(listOf(true, false, false), backend.models().map { it.profiled })
    }

    @Test
    fun `without profiles no optimization starts`() {
        val (_, backend) = setUp()
        assertFalse(backend.startOptimization(null))
        backend.cancelOptimization()
        assertFalse(backend.optimization().running)
    }
}
