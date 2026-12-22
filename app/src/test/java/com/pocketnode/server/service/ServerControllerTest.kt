package com.pocketnode.server.service

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.pocketnode.server.admin.AdminBackend
import com.pocketnode.server.admin.AdminSettingsPatch
import com.pocketnode.server.admin.AdminState
import com.pocketnode.server.admin.ApiKey
import com.pocketnode.server.admin.ApiKeyStore
import com.pocketnode.server.admin.InMemoryKeyPersistence
import com.pocketnode.server.admin.sha256Hex
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineOptions
import com.pocketnode.server.engine.FakeBackend
import com.pocketnode.server.engine.InMemoryModelCatalog
import com.pocketnode.server.engine.LoadedModel
import com.pocketnode.server.engine.ModelCatalog
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.settings.AcceleratorPreference
import com.pocketnode.server.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.hardware.ThermalAction
import com.pocketnode.server.hardware.ThermalLevel
import kotlinx.coroutines.launch
import com.pocketnode.server.engine.InferenceBackend
import com.pocketnode.server.profile.AttemptOutcome
import com.pocketnode.server.profile.AttemptRecord
import com.pocketnode.server.profile.OptimizationProblem
import com.pocketnode.server.profile.DeviceIdentity
import com.pocketnode.server.profile.HardwareCapabilities
import com.pocketnode.server.profile.ProfileCoordinator
import com.pocketnode.server.profile.ProfileSource
import com.pocketnode.server.profile.ProfileStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerControllerTest {
    @TempDir
    lateinit var dir: File

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val http = HttpClient.newHttpClient()
    private val catalog = InMemoryModelCatalog(listOf(ModelFile("m1", "/m1", 1), ModelFile("m2", "/m2", 1)))
    private var backend = FakeBackend()
    private val controllers = mutableListOf<ServerController>()
    private val settings by lazy { SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { File(dir, "s.preferences_pb") }) }

    /** The app-wide admin state: one key whose secret is "pn-test". */
    private val keyPersistence = InMemoryKeyPersistence(listOf(ApiKey("test", "Test", sha256Hex("pn-test"), "pn-test", 0)))
    private val admin = AdminState(ApiKeyStore(keyPersistence)).also { runBlocking { it.keys.init() } }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private val heat = MutableStateFlow(HeatReading(ThermalLevel.NONE, null))
    private var freeMemory: Long? = null

    private val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val leveledLogs = java.util.concurrent.CopyOnWriteArrayList<Pair<ServerLog.Level, String>>()

    private fun heatLines() = leveledLogs.filter { "too hot" in it.second || "Heat back" in it.second }

    // The controller publishes heatAction under its lock and writes the log line after releasing it,
    // so a test that saw the action must still wait for the line itself.
    private suspend fun awaitHeatLines(count: Int): List<Pair<ServerLog.Level, String>> {
        withTimeout(3_000) { while (heatLines().size < count) delay(10) }
        return heatLines()
    }

    /** Waits for [count] heat lines, then lets a late extra line show up so "exactly N" assertions stay strict. */
    private suspend fun settledHeatLines(count: Int): List<Pair<ServerLog.Level, String>> {
        awaitHeatLines(count)
        delay(100)
        return heatLines()
    }

    private fun controller(
        profiles: ProfileCoordinator? = null,
        usedLibraries: (InferenceBackend) -> String = { "" },
        catalog: ModelCatalog = this.catalog,
        backendFactory: () -> InferenceBackend = { backend },
        logHook: (String) -> Unit = {},
        adminBackend: AdminBackend? = null,
        measurements: com.pocketnode.server.engine.MemoryMeasurements = com.pocketnode.server.engine.InMemoryMeasurements(),
        adminReady: suspend () -> Unit = {},
    ): ServerController =
        ServerController(
            settings, catalog, backendFactory, { 2 }, ServerLog { level, message, _ -> logs += message; leveledLogs += level to message; logHook(message) }, scope,
            admin,
            host = "127.0.0.1",
            heat = heat,
            availableMemoryBytes = { freeMemory },
            profiles = profiles,
            usedLibraries = usedLibraries,
            adminBackend = { adminBackend },
            adminReady = adminReady,
            memoryMeasurements = measurements,
        )
            .also { controllers += it }

    private val pixel = DeviceIdentity("Google", "Pixel 7 Pro", "cheetah", "Google", "Tensor G2")

    private fun profileStore() = ProfileStore(File(dir, "files"), File(dir, "cache"), { emptyList() }, ServerLog { _, _, _ -> })

    /** Unknown device without GPU and NPU: the optimization measures only the CPU with 2 threads. */
    private val recordedLibraries = mutableListOf<String>()

    private fun coordinator(store: ProfileStore = profileStore(), thermalPollMs: Long = 5_000, thermalMaxWaitMs: Long = 120_000) = ProfileCoordinator(
        store = store,
        identity = pixel,
        capabilities = HardwareCapabilities(File(dir, "npu"), vendorLibDirs = emptyList()),
        threadOptions = listOf(2),
        litertlmVersion = "0.20.0",
        ramMb = 12000,
        androidApi = 36,
        appVersion = "0.1.0",
        today = { "2026-11-30" },
        log = ServerLog { _, _, _ -> },
        recommendedThreads = { 2 },
        recordFingerprint = { recordedLibraries += it },
        thermalPollMs = thermalPollMs,
        thermalMaxWaitMs = thermalMaxWaitMs,
    )

    private fun health(port: Int) = get(port, "/health", key = null).body()

    private fun get(port: Int, path: String, key: String? = "pn-test"): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .apply { if (key != null) header("Authorization", "Bearer $key") }
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun chat(port: Int, key: String? = "pn-test"): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/chat/completions"))
            .apply { if (key != null) header("Authorization", "Bearer $key") }
            .POST(HttpRequest.BodyPublishers.ofString("""{"messages":[{"role":"user","content":"Hi"}]}"""))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private suspend fun ServerController.awaitStatus(predicate: (ServerStatus) -> Boolean): ServerStatus =
        withTimeout(5_000) { status.first(predicate) }

    @AfterTest
    fun tearDown() = runBlocking {
        controllers.forEach { it.stop() }
        scope.coroutineContext[Job]!!.cancelAndJoin()
    }

    @Test
    fun `start runs the server and answers health`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller()
        assertEquals(ServerStatus.Stopped, controller.status.value)
        controller.start()
        assertEquals(port, (controller.status.value as ServerStatus.Running).port)
        assertEquals(200, get(port, "/health", key = null).statusCode())
    }

    @Test
    fun `start twice keeps one server`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller()
        controller.start()
        controller.start()
        assertEquals(200, get(port, "/health").statusCode())
    }

    @Test
    fun `start uses stored settings not defaults`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port, autoSwitch = false) }
        val controller = controller()
        controller.start()
        assertEquals(401, get(port, "/v1/models", key = "wrong").statusCode())
        assertEquals(200, get(port, "/v1/models").statusCode())
    }

    @Test
    fun `taken port yields Failed and leaves nothing running`() = runBlocking {
        ServerSocket(0).use { blocker ->
            settings.update { it.copy(port = blocker.localPort) }
            val controller = controller()
            controller.start()
            val failed = assertIs<ServerStatus.Failed>(controller.status.value)
            assertEquals(FailureCause.PortInUse(blocker.localPort), failed.cause)
        }
        assertEquals(0, backend.loadCalls.size)
    }

    @Test
    fun `stop releases the port and unloads the model`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller()
        controller.start()
        assertEquals(200, chat(port).statusCode())
        controller.stop()
        assertEquals(ServerStatus.Stopped, controller.status.value)
        assertTrue(backend.unloadCalls >= 1)
        ServerSocket(port).close()
    }

    @Test
    fun `selected model is loaded after start`() = runBlocking {
        settings.update { it.copy(port = freePort(), selectedModel = "m2") }
        val controller = controller()
        controller.start()
        val running = controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.loaded != null } as ServerStatus.Running
        assertEquals(LoadedModel("m2", Accelerator.GPU, 4096), running.engine.loaded)
    }

    @Test
    fun `cpu preference loads on the cpu`() = runBlocking {
        settings.update { it.copy(port = freePort(), selectedModel = "m1", accelerator = AcceleratorPreference.CPU) }
        val controller = controller()
        controller.start()
        val running = controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.loaded != null } as ServerStatus.Running
        assertEquals(Accelerator.CPU, running.engine.loaded?.accelerator)
    }

    @Test
    fun `failing selected model keeps the server running`() = runBlocking {
        backend = FakeBackend(failLoadFor = setOf("m2"))
        val port = freePort()
        settings.update { it.copy(port = port, selectedModel = "m2") }
        val controller = controller()
        controller.start()
        controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.lastError != null }
        assertEquals(200, get(port, "/health").statusCode())
    }

    @Test
    fun `missing selected model is ignored`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port, selectedModel = "does-not-exist") }
        val controller = controller()
        controller.start()
        assertIs<ServerStatus.Running>(controller.status.value)
        assertEquals(0, backend.loadCalls.size)
        assertEquals(200, chat(port).statusCode())
    }

    @Test
    fun `a key created or blocked in the store applies without restart`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller()
        controller.start()
        val created = admin.keys.create("Laptop")
        assertEquals(200, get(port, "/v1/models", key = created.secret).statusCode())
        admin.keys.setBlocked("test", true)
        assertEquals(401, get(port, "/v1/models", key = "pn-test").statusCode())
        assertEquals(200, get(port, "/v1/models", key = created.secret).statusCode())
    }

    @Test
    fun `the auth switch applies without restart`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller()
        controller.start()
        assertEquals(401, get(port, "/v1/models", key = null).statusCode())
        settings.update { it.copy(authDisabled = true) }
        withTimeout(5_000) { while (get(port, "/v1/models", key = null).statusCode() != 200) delay(20) }
    }

    @Test
    fun `key usage is saved when the server stops`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller()
        controller.start()
        assertEquals(200, chat(port).statusCode())
        assertEquals(200, chat(port).statusCode())
        assertEquals(0, keyPersistence.saved.single().requests)
        controller.stop()
        assertEquals(2, keyPersistence.saved.single().requests)
    }

    @Test
    fun `start waits until the keys are ready`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val controller = controller(adminReady = { ready.await() })
        val start = scope.async { controller.start() }
        controller.awaitStatus { it == ServerStatus.Starting }
        delay(200)
        // Nothing listens yet, so no request can meet a key store that is still empty.
        assertTrue(runCatching { ServerSocket(port).close() }.isSuccess)
        ready.complete(Unit)
        start.await()
        assertEquals(200, get(port, "/v1/models").statusCode())
    }

    @Test
    fun `every server shares the admin state, so sessions and request counts survive a restart`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller(adminBackend = PasswordOnlyBackend)
        controller.start()
        assertEquals(200, chat(port).statusCode())
        val token = admin.sessions.create(PasswordOnlyBackend.passwordHash())
        controller.restart()
        val response = http.send(
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port/admin/api/requests")).header("Cookie", "pn_admin=$token").build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(200, response.statusCode())
        assertEquals(1, admin.requests.recent().size)
        assertTrue("\"caller\":\"key\"" in response.body(), response.body())
    }

    @Test
    fun `without an admin backend the server has no web admin`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port) }
        controller().start()
        assertEquals(404, get(port, "/admin/api/state", key = null).statusCode())
    }

    /** Has a password, so a session is enough to sign in; everything else is unused by these tests. */
    private object PasswordOnlyBackend : AdminBackend {
        override fun passwordHash() = "set"
        override fun status() = error("unused")
        override fun models() = error("unused")
        override suspend fun load(modelId: String, force: Boolean) = error("unused")
        override suspend fun unload() = error("unused")
        override fun settings() = error("unused")
        override suspend fun updateSettings(patch: AdminSettingsPatch) = error("unused")
        override fun restartInBackground() = error("unused")
        override fun startOptimization(modelId: String?) = error("unused")
        override fun cancelOptimization() = error("unused")
        override fun optimization() = error("unused")
        override fun log(afterSeq: Long) = error("unused")
    }

    @Test
    fun `authDisabled allows requests without key`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port, authDisabled = true) }
        controller().start()
        assertEquals(200, get(port, "/v1/models", key = null).statusCode())
    }

    @Test
    fun `restart applies a changed port`() = runBlocking {
        val first = freePort()
        settings.update { it.copy(port = first) }
        val controller = controller()
        controller.start()
        val second = freePort()
        settings.update { it.copy(port = second) }
        controller.restart()
        assertEquals(second, (controller.status.value as ServerStatus.Running).port)
        assertEquals(200, get(second, "/health").statusCode())
        ServerSocket(first).close()
    }

    @Test
    fun `loadModel switches the model and stores the selection`() = runBlocking {
        settings.update { it.copy(port = freePort()) }
        val controller = controller()
        controller.start()
        controller.loadModel("m2")
        assertEquals("m2", (controller.status.value as ServerStatus.Running).engine.loaded?.id)
        assertEquals("m2", settings.current().selectedModel)
    }

    /** Records the thread of every `find(id)` for [watched] while delegating to [catalog]. */
    private class ThreadRecordingCatalog(private val inner: ModelCatalog, private val watched: String) : ModelCatalog {
        val findThreads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        override fun list() = inner.list()
        override fun find(id: String): ModelFile? {
            if (id == watched) findThreads += Thread.currentThread()
            return inner.find(id)
        }
    }

    /** Runs [body] on a single-threaded stand-in for the main thread and returns that thread. */
    private fun <T> withMainLike(body: suspend (Thread) -> T): T {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "main-like") }
        try {
            val dispatcher = executor.asCoroutineDispatcher()
            return runBlocking(dispatcher) { body(Thread.currentThread()) }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `loadModel without a coordinator looks the model up off the calling thread`() = runBlocking<Unit> {
        settings.update { it.copy(port = freePort()) }
        val recording = ThreadRecordingCatalog(catalog, "m2")
        val controller = controller(catalog = recording)
        controller.start()
        val caller = withMainLike { main -> controller.loadModel("m2"); main }
        assertEquals("m2", (controller.status.value as ServerStatus.Running).engine.loaded?.id)
        assertTrue(recording.findThreads.isNotEmpty())
        assertTrue(recording.findThreads.none { it === caller }, "catalog.find ran on the calling thread")
    }

    @Test
    fun `loadModel with an existing profile looks the model up off the calling thread`() = runBlocking<Unit> {
        val store = profileStore()
        store.recordAttempt(pixel, "m2", 1, AttemptOutcome.CANCELLED)
        settings.update { it.copy(port = freePort()) }
        val recording = ThreadRecordingCatalog(catalog, "m2")
        val profiles = coordinator(store)
        assertTrue(!profiles.shouldAutoOptimize(catalog.find("m2")!!))
        val controller = controller(profiles = profiles, catalog = recording)
        controller.start()
        recording.findThreads.clear()
        val caller = withMainLike { main -> controller.loadModel("m2"); main }
        assertEquals("m2", (controller.status.value as ServerStatus.Running).engine.loaded?.id)
        assertTrue(recording.findThreads.isNotEmpty())
        assertTrue(recording.findThreads.none { it === caller }, "catalog.find ran on the calling thread")
    }

    @Test
    fun `startOptimization on a running server looks the target up off the calling thread`() = runBlocking<Unit> {
        // A load delay makes the run really suspend, so its continuation resumes on the pool and not inline on the caller.
        backend = FakeBackend(loadDelayMs = 100)
        settings.update { it.copy(port = freePort()) }
        val recording = ThreadRecordingCatalog(catalog, "m2")
        val controller = controller(profiles = coordinator(), catalog = recording)
        controller.start()
        // Let the automatic optimization of the unknown device (m1) finish, so a manual run is accepted.
        controller.awaitStatus { val e = (it as? ServerStatus.Running)?.engine; e?.loaded != null && !e.optimizing }
        recording.findThreads.clear()
        val (caller, job) = withMainLike { main -> main to controller.startOptimization("m2") }
        job?.join()
        assertTrue(recording.findThreads.isNotEmpty())
        assertTrue(recording.findThreads.none { it === caller }, "catalog.find ran on the calling thread")
    }

    @Test
    fun `loadModel requires a running server`() = runBlocking<Unit> {
        assertFailsWith<IllegalStateException> { controller().loadModel("m1") }
    }

    @Test
    fun `status mirrors engine state`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller()
        controller.start()
        assertEquals(200, chat(port).statusCode())
        val running = controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.loaded != null } as ServerStatus.Running
        assertEquals("m1", running.engine.loaded?.id)
    }

    @Test
    fun `start completes even when the caller is cancelled`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val controller = controller {
            entered.countDown()
            release.await()
            backend
        }
        val caller = launch(Dispatchers.Default) { controller.start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        caller.cancel()
        release.countDown()
        caller.join()
        controller.awaitStatus { it is ServerStatus.Running }
        assertEquals(200, get(port, "/health").statusCode())
        controller.stop()
        ServerSocket(port).close()
    }

    @Test
    fun `restartInBackground applies changes without a caller scope`() = runBlocking {
        val first = freePort()
        settings.update { it.copy(port = first) }
        val controller = controller()
        controller.start()
        val second = freePort()
        settings.update { it.copy(port = second) }
        controller.restartInBackground().join()
        assertEquals(second, (controller.status.value as ServerStatus.Running).port)
    }

    private fun chatStatus(port: Int): Pair<Int, String> = chat(port).let { it.statusCode() to it.body() }

    private fun setHeat(level: ThermalLevel = ThermalLevel.NONE, batteryC: Double? = null) {
        heat.value = HeatReading(level, batteryC)
    }

    @Test
    fun `severe level no longer rejects`() = runBlocking<Unit> {
        val port = freePort()
        settings.update { it.copy(port = port) }
        controller().start()
        setHeat(ThermalLevel.SEVERE, null)
        assertEquals(200, chat(port).statusCode())
    }

    @Test
    fun `critical level rejects with too_hot and Retry-After`() = runBlocking<Unit> {
        val port = freePort()
        settings.update { it.copy(port = port) }
        controller().start()
        setHeat(ThermalLevel.CRITICAL, null)
        val response = chat(port)
        assertEquals(503, response.statusCode())
        assertTrue("too_hot" in response.body(), response.body())
    }

    @Test
    fun `hot battery rejects with too_hot`() = runBlocking<Unit> {
        val port = freePort()
        settings.update { it.copy(port = port) }
        controller().start()
        setHeat(ThermalLevel.NONE, 46.0)
        val response = chat(port)
        assertEquals(503, response.statusCode())
        assertTrue("too_hot" in response.body(), response.body())
        assertEquals("30", response.headers().firstValue("Retry-After").orElse(null))
    }

    @Test
    fun `battery must cool to 42 before requests are admitted again`() = runBlocking<Unit> {
        val port = freePort()
        settings.update { it.copy(port = port) }
        controller().start()
        setHeat(ThermalLevel.NONE, 46.0)
        assertEquals(503, chat(port).statusCode())
        setHeat(ThermalLevel.NONE, 43.0)
        assertEquals(503, chat(port).statusCode())
        setHeat(ThermalLevel.NONE, 42.0)
        assertEquals(200, chat(port).statusCode())
    }

    @Test
    fun `battery at 50 aborts a running answer`() = runBlocking<Unit> {
        backend = FakeBackend(tokens = List(50) { "x" }, tokenDelayMs = 100)
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller()
        controller.start()
        val response = async(Dispatchers.IO) { chatStatus(port) }
        controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.running == true }
        setHeat(ThermalLevel.NONE, 50.0)
        val (code, body) = withTimeout(3_000) { response.await() }
        assertEquals(503, code)
        assertTrue("too_hot" in body, body)
        setHeat(ThermalLevel.NONE, 30.0)
        assertEquals(200, chat(port).statusCode())
    }

    @Test
    fun `emergency level aborts a running generation`() = runBlocking<Unit> {
        backend = FakeBackend(tokens = List(50) { "x" }, tokenDelayMs = 100)
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller()
        controller.start()
        val response = async(Dispatchers.IO) { chatStatus(port) }
        controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.running == true }
        setHeat(ThermalLevel.EMERGENCY, null)
        val (code, body) = withTimeout(3_000) { response.await() }
        assertEquals(503, code)
        assertTrue("too_hot" in body, body)
        assertEquals(ThermalAction.ABORT_RUNNING, controller.heatAction.value)
    }

    @Test
    fun `heat transitions are logged once`() = runBlocking<Unit> {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller()
        controller.start()
        setHeat(ThermalLevel.LIGHT, 46.0)
        assertEquals(503, chat(port).statusCode())
        assertEquals(503, chat(port).statusCode())
        withTimeout(3_000) { controller.heatAction.first { it == ThermalAction.REJECT_NEW } }
        val rejected = settledHeatLines(1)
        assertEquals(1, rejected.size, rejected.toString())
        assertEquals(ServerLog.Level.WARN, rejected[0].first)
        assertTrue("LIGHT" in rejected[0].second && "46.0" in rejected[0].second, rejected[0].second)

        setHeat(ThermalLevel.NONE, 40.0)
        assertEquals(200, chat(port).statusCode())
        assertEquals(200, chat(port).statusCode())
        withTimeout(3_000) { controller.heatAction.first { it == ThermalAction.ADMIT } }
        val admitted = settledHeatLines(2)
        assertEquals(2, admitted.size, admitted.toString())
        assertEquals(ServerLog.Level.INFO, admitted[1].first)
        assertEquals(ThermalAction.ADMIT, controller.heatAction.value)
    }

    @Test
    fun `battery hovering at the abort boundary logs three lines only`() = runBlocking<Unit> {
        val controller = controller()
        suspend fun step(batteryC: Double, expected: ThermalAction) {
            setHeat(ThermalLevel.NONE, batteryC)
            withTimeout(3_000) { controller.heatAction.first { it == expected } }
        }
        step(46.0, ThermalAction.REJECT_NEW)
        step(50.0, ThermalAction.ABORT_RUNNING)
        step(49.9, ThermalAction.REJECT_NEW)
        step(50.0, ThermalAction.ABORT_RUNNING)
        step(49.9, ThermalAction.REJECT_NEW)
        step(42.0, ThermalAction.ADMIT)
        val lines = settledHeatLines(3)
        assertEquals(3, lines.size, lines.toString())
        assertEquals(listOf(ServerLog.Level.WARN, ServerLog.Level.WARN, ServerLog.Level.INFO), lines.map { it.first })
        assertTrue("rejecting" in lines[0].second && "46.0" in lines[0].second, lines[0].second)
        assertTrue("aborting" in lines[1].second && "50.0" in lines[1].second, lines[1].second)
    }

    @Test
    fun `a new heat period logs its first abort again`() = runBlocking<Unit> {
        val controller = controller()
        suspend fun step(batteryC: Double, expected: ThermalAction) {
            setHeat(ThermalLevel.NONE, batteryC)
            withTimeout(3_000) { controller.heatAction.first { it == expected } }
        }
        step(51.0, ThermalAction.ABORT_RUNNING)
        step(40.0, ThermalAction.ADMIT)
        step(46.0, ThermalAction.REJECT_NEW)
        step(50.5, ThermalAction.ABORT_RUNNING)
        // abort-from-admit (1), back (2), reject (3), first abort of the second period (4)
        val lines = settledHeatLines(4)
        assertEquals(4, lines.size, lines.toString())
    }

    @Test
    fun `health shows battery temperature and the heat action`() = runBlocking<Unit> {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller()
        controller.start()
        setHeat(ThermalLevel.NONE, 46.0)
        withTimeout(3_000) { controller.heatAction.first { it == ThermalAction.REJECT_NEW } }
        val body = get(port, "/health", key = null).body()
        assertTrue("\"heat\":\"reject_new\"" in body, body)
        assertTrue("\"battery_c\":46.0" in body, body)
        assertTrue("\"thermal\":\"none\"" in body, body)
    }

    @Test
    fun `restart never publishes stopped`() = runBlocking<Unit> {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller()
        controller.start()
        val seen = java.util.concurrent.CopyOnWriteArrayList<ServerStatus>()
        val watcher = scope.launch(Dispatchers.Unconfined) { controller.status.collect { seen += it } }
        controller.restart()
        watcher.cancelAndJoin()
        assertTrue(seen.none { it == ServerStatus.Stopped }, seen.toString())
        assertTrue(seen.any { it == ServerStatus.Starting }, seen.toString())
        assertIs<ServerStatus.Running>(controller.status.value)
    }

    @Test
    fun `heat action follows heat while the server is stopped`() = runBlocking<Unit> {
        val controller = controller()
        setHeat(ThermalLevel.NONE, 46.0)
        withTimeout(3_000) { controller.heatAction.first { it == ThermalAction.REJECT_NEW } }
        setHeat(ThermalLevel.NONE, 42.0)
        withTimeout(3_000) { controller.heatAction.first { it == ThermalAction.ADMIT } }
    }

    @Test
    fun `heat action recovers after stop`() = runBlocking<Unit> {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller()
        controller.start()
        setHeat(ThermalLevel.NONE, 46.0)
        withTimeout(3_000) { controller.heatAction.first { it == ThermalAction.REJECT_NEW } }
        controller.stop()
        setHeat(ThermalLevel.NONE, 40.0)
        withTimeout(3_000) { controller.heatAction.first { it == ThermalAction.ADMIT } }
    }

    @Test
    fun `unknown battery is logged as unknown`() = runBlocking<Unit> {
        val port = freePort()
        settings.update { it.copy(port = port) }
        controller().start()
        setHeat(ThermalLevel.CRITICAL, null)
        assertEquals(503, chat(port).statusCode())
        withTimeout(3_000) { while (leveledLogs.none { "unknown" in it.second }) delay(10) }
        assertTrue(leveledLogs.any { it.first == ServerLog.Level.WARN && "unknown" in it.second }, leveledLogs.toString())
    }

    @Test
    fun `optimizer still waits below moderate`() = runBlocking<Unit> {
        val port = freePort()
        settings.update { it.copy(port = port) }
        val profiles = coordinator()
        setHeat(ThermalLevel.MODERATE, 30.0)
        val controller = controller(profiles = profiles)
        controller.start()
        withTimeout(5_000) { profiles.status.first { it.optimizing != null } }
        delay(500)
        assertTrue(backend.loadCalls.isEmpty(), "the measurement must wait while the level is MODERATE or above")
        controller.cancelOptimization()
    }

    @Test
    fun `health reports the thermal level`() = runBlocking {
        val port = freePort()
        settings.update { it.copy(port = port) }
        controller().start()
        setHeat(ThermalLevel.MODERATE)
        assertTrue("\"thermal\":\"moderate\"" in get(port, "/health", key = null).body())
    }

    @Test
    fun `memory source is passed to the engine`() = runBlocking {
        freeMemory = 1L
        val port = freePort()
        settings.update { it.copy(port = port) }
        controller().start()
        val (code, body) = chatStatus(port)
        assertEquals(503, code)
        assertTrue("insufficient_memory" in body, body)
    }

    @Test
    fun `unknown device optimizes before the first answer`() = runBlocking {
        backend = FakeBackend(loadDelayMs = 500)
        val port = freePort()
        settings.update { it.copy(port = port) }
        val profiles = coordinator()
        controller(profiles = profiles).start()

        val (code, body) = chatStatus(port)
        assertEquals(503, code)
        assertTrue("optimizing" in body, body)
        val during = health(port)
        assertTrue("\"profile\":\"optimizing\"" in during, during)
        assertTrue("\"status\":\"unavailable\"" in during, during)

        withTimeout(10_000) { profiles.status.first { it.source == ProfileSource.MEASURED && it.optimizing == null } }
        assertEquals(200, chat(port).statusCode())
        assertTrue("\"profile\":\"measured\"" in health(port))
        assertEquals(Accelerator.CPU, backend.lastPreferred)
        assertEquals(2, backend.lastCpuThreads)
    }

    @Test
    fun `winner is loaded after the automatic optimization`() = runBlocking<Unit> {
        settings.update { it.copy(port = freePort(), selectedModel = "m2") }
        val controller = controller(profiles = coordinator())
        controller.start()
        val running = controller.awaitStatus {
            val engine = (it as? ServerStatus.Running)?.engine
            engine?.loaded != null && !engine.optimizing
        } as ServerStatus.Running
        assertEquals("m2", running.engine.loaded?.id)
        assertEquals(Accelerator.CPU, running.engine.loaded?.accelerator)
        assertNotNull(profileStore().local())
    }

    /** Measurements (strict load) fail or block; the normal load works. [blockStrict]: strict loads hang until cancelled. */
    private class StrictFailingBackend(private val fake: FakeBackend, private val blockStrict: Boolean = false) : InferenceBackend by fake {
        val plainLoads = java.util.concurrent.atomic.AtomicInteger(0)

        override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean, options: EngineOptions): LoadedModel {
            if (!strict) {
                plainLoads.incrementAndGet()
                return fake.load(model, preferred, cpuThreads, false, options)
            }
            if (blockStrict) kotlinx.coroutines.awaitCancellation()
            error("measurement load intentionally fails")
        }
    }

    private suspend fun ServerController.awaitLoaded(id: String) =
        awaitStatus { (it as? ServerStatus.Running)?.engine.let { e -> e?.loaded?.id == id && !e.optimizing } }

    @Test
    fun `a failed optimization while serving loads the model again`() = runBlocking<Unit> {
        backend = FakeBackend()
        val failing = StrictFailingBackend(backend)
        settings.update { it.copy(port = freePort(), selectedModel = "m2") }
        val profiles = coordinator()
        val controller = controller(profiles = profiles, backendFactory = { failing })
        controller.start()
        controller.awaitLoaded("m2")
        assertNotNull(controller.startOptimization("m1")).join()
        assertEquals(OptimizationProblem.ALL_FAILED, profiles.status.value.lastProblem)
        val running = controller.awaitLoaded("m1") as ServerStatus.Running
        assertEquals("m1", running.engine.loaded?.id)
    }

    @Test
    fun `a too warm optimization loads the model again`() = runBlocking<Unit> {
        settings.update { it.copy(port = freePort(), selectedModel = "m2") }
        setHeat(ThermalLevel.MODERATE, 30.0)
        val profiles = coordinator(thermalPollMs = 10, thermalMaxWaitMs = 30)
        val controller = controller(profiles = profiles)
        controller.start()
        val running = controller.awaitLoaded("m2") as ServerStatus.Running
        assertEquals("m2", running.engine.loaded?.id)
        assertEquals(OptimizationProblem.TOO_WARM, profiles.status.value.lastProblem)
    }

    @Test
    fun `a reload failure is only logged`() = runBlocking<Unit> {
        backend = FakeBackend(failLoadFor = setOf("m2"))
        settings.update { it.copy(port = freePort(), selectedModel = "m1") }
        val controller = controller(profiles = coordinator())
        controller.start()
        controller.awaitLoaded("m1")
        assertNotNull(controller.startOptimization("m2")).join()
        withTimeout(3_000) { while (leveledLogs.none { it.first == ServerLog.Level.WARN && "not loaded" in it.second }) delay(10) }
        assertTrue(controller.status.value is ServerStatus.Running)
    }

    @Test
    fun `a user cancel while serving loads the model again`() = runBlocking<Unit> {
        val blocking = StrictFailingBackend(FakeBackend(), blockStrict = true)
        settings.update { it.copy(port = freePort(), selectedModel = "m2") }
        val store = profileStore()
        // No automatic measurement at the start: only the manual one blocks.
        store.recordAttempt(pixel, "m2", 1, AttemptOutcome.CANCELLED)
        val controller = controller(profiles = coordinator(store), backendFactory = { blocking })
        controller.start()
        controller.awaitLoaded("m2")
        val job = assertNotNull(controller.startOptimization("m1"))
        controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.optimizing == true }
        controller.cancelOptimization()
        job.join()
        controller.awaitLoaded("m1")
    }

    @Test
    fun `stopping the server during an optimization does not reload`() = runBlocking<Unit> {
        val blocking = StrictFailingBackend(FakeBackend(), blockStrict = true)
        settings.update { it.copy(port = freePort(), selectedModel = "m2") }
        val store = profileStore()
        // No automatic measurement at the start: only the manual one blocks.
        store.recordAttempt(pixel, "m2", 1, AttemptOutcome.CANCELLED)
        val controller = controller(profiles = coordinator(store), backendFactory = { blocking })
        controller.start()
        controller.awaitLoaded("m2")
        val loadsBefore = blocking.plainLoads.get()
        val job = assertNotNull(controller.startOptimization("m1"))
        controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.optimizing == true }
        controller.stop()
        job.join()
        assertEquals(loadsBefore, blocking.plainLoads.get())
    }

    @Test
    fun `health reports none without profile and optimization disabled`() = runBlocking {
        val store = profileStore()
        store.recordAttempt(pixel, "m1", 1, AttemptOutcome.CANCELLED)
        val port = freePort()
        settings.update { it.copy(port = port) }
        controller(profiles = coordinator(store)).start()
        assertEquals(200, chat(port).statusCode())
        assertTrue("\"profile\":\"none\"" in health(port))
        assertEquals(1, backend.loadCalls.size)
    }

    @Test
    fun `manual optimization works with the server stopped`() = runBlocking {
        backend = FakeBackend(loadDelayMs = 300)
        val port = freePort()
        settings.update { it.copy(port = port) }
        val factoryCalls = java.util.concurrent.atomic.AtomicInteger()
        val profiles = coordinator()
        val controller = controller(backendFactory = { factoryCalls.incrementAndGet(); backend }, profiles = profiles)

        val job = assertNotNull(controller.startOptimization("m1"))
        withTimeout(5_000) { profiles.status.first { it.optimizing != null } }
        assertNull(controller.startOptimization("m2"), "a second optimization is ignored")

        controller.start()
        assertEquals(ServerStatus.BlockedByOptimization, controller.status.value)
        assertTrue(logs.any { "Optimization" in it }, logs.toString())

        job.join()
        assertEquals(ProfileSource.MEASURED, profiles.status.value.source)
        // The rejected start is made up after the measurement, with a new backend.
        controller.awaitStatus { it is ServerStatus.Running }
        assertEquals(2, factoryCalls.get())
        // Only m1 was measured: the CPU candidate and its three refinements (two speculative modes, YNNPACK).
        assertEquals(listOf("m1", "m1", "m1", "m1"), backend.loadCalls)
        // Real time with a fake that does not wait: whether speculative decoding counts as kept (and YNNPACK is tried on top
        // of it) depends on timing noise, so only the order of the steps is fixed.
        assertEquals(listOf(EngineOptions(), EngineOptions(speculativeDecoding = true)), backend.loadOptions.take(2))
        assertTrue(backend.loadOptions[3].ynnpack)
        assertTrue(backend.unloadCalls >= 1)
        assertTrue("\"profile\":\"measured\"" in health(port))
    }

    @Test
    fun `a start refused during a standalone run is carried out when the run ends`() = runBlocking {
        backend = FakeBackend(loadDelayMs = 300)
        val port = freePort()
        settings.update { it.copy(port = port) }
        val profiles = coordinator()
        val controller = controller(profiles = profiles)
        val job = assertNotNull(controller.startOptimization("m1"))
        withTimeout(5_000) { profiles.status.first { it.optimizing != null } }
        controller.start()
        assertEquals(ServerStatus.BlockedByOptimization, controller.status.value)

        job.join()

        controller.awaitStatus { it is ServerStatus.Running }
        assertEquals(200, chat(port).statusCode())
    }

    @Test
    fun `a start refused during a standalone run is carried out after a cancel too`() = runBlocking<Unit> {
        backend = FakeBackend(loadDelayMs = 60_000)
        settings.update { it.copy(port = freePort()) }
        val profiles = coordinator()
        val controller = controller(profiles = profiles)
        val job = assertNotNull(controller.startOptimization("m1"))
        withTimeout(5_000) { profiles.status.first { it.optimizing != null } }
        controller.start()
        assertEquals(ServerStatus.BlockedByOptimization, controller.status.value)

        controller.cancelOptimization()
        job.join()

        controller.awaitStatus { it is ServerStatus.Running }
    }

    @Test
    fun `a standalone run without a refused start leaves the server stopped`() = runBlocking {
        val profiles = coordinator()
        val controller = controller(profiles = profiles)
        assertNotNull(controller.startOptimization("m1")).join()
        kotlinx.coroutines.delay(200)
        assertEquals(ServerStatus.Stopped, controller.status.value)
    }

    @Test
    fun `going to the background cancels a standalone run without saving or counting`() = runBlocking {
        backend = FakeBackend(loadDelayMs = 60_000)
        val store = profileStore()
        val profiles = coordinator(store)
        val controller = controller(profiles = profiles)
        val job = assertNotNull(controller.startOptimization("m1"))
        withTimeout(5_000) { profiles.status.first { it.optimizing != null } }

        controller.appMovedToBackground()
        withTimeout(5_000) { job.join() }

        assertTrue(job.isCancelled)
        assertNull(store.local())
        assertNull(store.attempt(pixel, "m1", 1))
        assertTrue(coordinator(store).shouldAutoOptimize(catalog.find("m1")!!))
        assertEquals(OptimizationProblem.BACKGROUNDED, profiles.status.value.lastProblem)
        assertNull(profiles.status.value.optimizing)
        assertEquals(ServerStatus.Stopped, controller.status.value)
    }

    @Test
    fun `going to the background leaves a run on the running server alone`() = runBlocking {
        backend = FakeBackend(loadDelayMs = 300)
        val store = profileStore()
        // No automatic measurement at start: only the manual run should run.
        store.recordAttempt(pixel, "m1", 1, AttemptOutcome.CANCELLED)
        settings.update { it.copy(port = freePort()) }
        val profiles = coordinator(store)
        val controller = controller(profiles = profiles)
        controller.start()
        val job = assertNotNull(controller.startOptimization("m1"))
        controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.optimizing == true }

        controller.appMovedToBackground()
        job.join()

        assertTrue(!job.isCancelled)
        assertEquals(ProfileSource.MEASURED, profiles.status.value.source)
        assertNull(profiles.status.value.lastProblem)
    }

    @Test
    fun `going to the background without a run changes nothing`() = runBlocking {
        val profiles = coordinator()
        val controller = controller(profiles = profiles)
        controller.appMovedToBackground()
        assertNull(profiles.status.value.lastProblem)
    }

    @Test
    fun `manual optimization uses the running engine and can be cancelled`() = runBlocking {
        backend = FakeBackend(loadDelayMs = 60_000)
        val store = profileStore()
        store.recordAttempt(pixel, "m1", 1, AttemptOutcome.CANCELLED)
        val port = freePort()
        settings.update { it.copy(port = port) }
        val profiles = coordinator(store)
        val controller = controller(profiles = profiles)
        controller.start()

        val job = assertNotNull(controller.startOptimization())
        controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.optimizing == true }
        assertEquals(503, chat(port).statusCode())
        controller.cancelOptimization()
        job.join()

        assertEquals(OptimizationProblem.CANCELLED, profiles.status.value.lastProblem)
        controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.optimizing == false }
        assertTrue("\"profile\":\"none\"" in health(port))
    }

    @Test
    fun `a manual run on the running server records the libraries of the backend from server start`() = runBlocking {
        val started = FakeBackend()
        backend = started
        val libraries = java.util.concurrent.ConcurrentHashMap<InferenceBackend, String>().apply { put(started, "old") }
        val port = freePort()
        settings.update { it.copy(port = port) }
        val profiles = coordinator()
        // After the server start the libraries change: a new backend would report "new", this one does not.
        val controller = controller(profiles = profiles, usedLibraries = { libraries.getValue(it) })
        controller.start()
        // If the optimization created a new backend, it would get "new".
        backend = FakeBackend().also { libraries[it] = "new" }

        assertNotNull(controller.startOptimization("m1")).join()

        // The automatic measurement at server start (unknown device) also records only the state from there.
        assertTrue(recordedLibraries.isNotEmpty() && recordedLibraries.all { it == "old" }, recordedLibraries.toString())
    }

    @Test
    fun `a standalone manual run records the libraries of its own fresh backend`() = runBlocking {
        val fresh = FakeBackend()
        backend = fresh
        val libraries = java.util.concurrent.ConcurrentHashMap<InferenceBackend, String>().apply { put(fresh, "new") }
        val profiles = coordinator()
        val controller = controller(profiles = profiles, usedLibraries = { libraries.getValue(it) })

        assertNotNull(controller.startOptimization("m1")).join()

        assertEquals(listOf("new"), recordedLibraries)
    }

    @Test
    fun `backend creation and hashing never run on the caller thread of a manual standalone run`() = runBlocking {
        val caller = Thread.currentThread()
        val factoryThreads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        val usedThreads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        val profiles = coordinator()
        val controller = controller(
            profiles = profiles,
            usedLibraries = { usedThreads += Thread.currentThread(); "x" },
            backendFactory = { factoryThreads += Thread.currentThread(); backend },
        )

        val job = assertNotNull(controller.startOptimization("m1"))
        job.join()

        assertEquals(1, factoryThreads.size)
        assertEquals(1, usedThreads.size)
        assertTrue(factoryThreads.single() !== caller && usedThreads.single() !== caller)
    }

    @Test
    fun `server start creates the backend off the caller thread`() = runBlocking {
        val caller = Thread.currentThread()
        val threads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        settings.update { it.copy(port = freePort()) }
        val controller = controller(backendFactory = { threads += Thread.currentThread(); backend })
        controller.start()
        assertEquals(1, threads.size)
        assertTrue(threads.single() !== caller)
    }

    @Test
    fun `stop ends a running optimization`() = runBlocking {
        backend = FakeBackend(loadDelayMs = 60_000)
        val store = profileStore()
        settings.update { it.copy(port = freePort()) }
        val controller = controller(profiles = coordinator(store))
        controller.start()
        controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.optimizing == true }
        withTimeout(5_000) { controller.stop() }
        assertEquals(ServerStatus.Stopped, controller.status.value)
        // Not a user cancel and not a process end: the attempt does not count, the next start measures again.
        assertNull(store.attempt(pixel, "m1", 1))
        assertTrue(coordinator(store).shouldAutoOptimize(catalog.find("m1")!!))
    }

    @Test
    fun `restart during the automatic run keeps the attempt count and measures again`() = runBlocking<Unit> {
        backend = FakeBackend(loadDelayMs = 500)
        val store = profileStore()
        settings.update { it.copy(port = freePort()) }
        val factoryCalls = java.util.concurrent.atomic.AtomicInteger()
        val profiles = coordinator(store)
        val controller = controller(profiles = profiles) { factoryCalls.incrementAndGet(); backend }
        controller.start()
        controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.optimizing == true }
        assertEquals(AttemptRecord(AttemptOutcome.INTERRUPTED, 1), store.attempt(pixel, "m1", 1))

        repeat(3) { controller.restart() }

        // The new engine measures again; the attempt still counts only once.
        assertEquals(4, factoryCalls.get())
        assertTrue((controller.status.value as ServerStatus.Running).engine.optimizing)
        assertEquals(AttemptRecord(AttemptOutcome.INTERRUPTED, 1), store.attempt(pixel, "m1", 1))
        withTimeout(10_000) { profiles.status.first { it.source == ProfileSource.MEASURED && it.optimizing == null } }
        assertEquals(AttemptRecord(AttemptOutcome.SUCCESS, 1), store.attempt(pixel, "m1", 1))
        controller.awaitStatus { (it as? ServerStatus.Running)?.engine?.loaded?.id == "m1" }
    }

    @Test
    fun `failed server start ends the automatic run without counting it`() = runBlocking {
        backend = FakeBackend(loadDelayMs = 60_000)
        val store = profileStore()
        val controller = controller(profiles = coordinator(store))
        ServerSocket(0).use { blocker ->
            settings.update { it.copy(port = blocker.localPort) }
            controller.start()
        }
        assertIs<ServerStatus.Failed>(controller.status.value)
        assertNull(store.attempt(pixel, "m1", 1))
    }

    /** Model folder into which models arrive during the test. */
    private class GrowingCatalog : ModelCatalog {
        val models = java.util.concurrent.CopyOnWriteArrayList<ModelFile>()
        override fun list(): List<ModelFile> = models.toList()
        override fun find(id: String): ModelFile? = models.firstOrNull { it.id == id }
    }

    @Test
    fun `loading a model in the app on an unknown device optimizes first and loads the winner`() = runBlocking {
        val models = GrowingCatalog()
        val store = profileStore()
        val profiles = coordinator(store)
        settings.update { it.copy(port = freePort()) }
        val controller = controller(profiles = profiles, catalog = models)
        controller.start()
        // There was no model at the start: no measurement.
        assertNull(profiles.status.value.lastResult)
        models.models += ModelFile("m1", "/m1", 1)

        controller.loadModel("m1")

        assertEquals(ProfileSource.MEASURED, profiles.status.value.source)
        assertNotNull(store.local())
        assertEquals(AttemptRecord(AttemptOutcome.SUCCESS, 1), store.attempt(pixel, "m1", 1))
        val engine = (controller.status.value as ServerStatus.Running).engine
        assertEquals("m1", engine.loaded?.id)
        assertEquals(Accelerator.CPU, engine.loaded?.accelerator)
        assertEquals("m1", settings.current().selectedModel)
    }

    @Test
    fun `load anyway skips the memory check and the optimization and records the measured memory`() = runBlocking {
        freeMemory = 1L
        val models = GrowingCatalog()
        val store = profileStore()
        val profiles = coordinator(store)
        val measurements = com.pocketnode.server.engine.InMemoryMeasurements()
        settings.update { it.copy(port = freePort(), contextTokens = 65536) }
        val controller = controller(profiles = profiles, catalog = models, measurements = measurements)
        controller.start()
        models.models += ModelFile("m1", "/m1", 1)

        controller.loadModel("m1", force = true)

        val engine = (controller.status.value as ServerStatus.Running).engine
        assertEquals("m1", engine.loaded?.id)
        assertEquals(listOf("m1"), backend.loadCalls)
        assertNull(store.attempt(pixel, "m1", 1))
        assertEquals("m1", settings.current().selectedModel)
        assertTrue(leveledLogs.any { (level, message) -> level == ServerLog.Level.WARN && "memory check skipped" in message }, logs.toString())
        // Recorded under the context in use (the fake's 4096) and the one the setting asks for. The value depends on the
        // test process's own memory (the controller reads the real RSS), so only its presence is checked.
        val used = measurements.factorFor(com.pocketnode.server.engine.MeasurementKey("m1", 1, 4096))
        assertNotNull(used)
        assertEquals(used, measurements.factorFor(com.pocketnode.server.engine.MeasurementKey("m1", 1, 65536)))
    }

    @Test
    fun `loading a model in the app after a failed measurement still loads it`() = runBlocking {
        backend = FakeBackend(failAccelerators = setOf(Accelerator.CPU))
        val models = GrowingCatalog()
        val profiles = coordinator()
        settings.update { it.copy(port = freePort()) }
        val controller = controller(profiles = profiles, catalog = models)
        controller.start()
        models.models += ModelFile("m1", "/m1", 1)

        // The measurement (CPU candidates only, CPU broken) fails; afterwards the model is loaded normally (GPU).
        controller.loadModel("m1")

        assertEquals(OptimizationProblem.ALL_FAILED, profiles.status.value.lastProblem)
        assertEquals(listOf("m1", "m1"), backend.loadCalls)
        val engine = (controller.status.value as ServerStatus.Running).engine
        assertEquals("m1", engine.loaded?.id)
        assertEquals(Accelerator.GPU, engine.loaded?.accelerator)
        assertEquals("m1", settings.current().selectedModel)
    }

    @Test
    fun `a request that loads the model lazily does not start the optimization`() = runBlocking {
        val models = GrowingCatalog()
        val profiles = coordinator()
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller(profiles = profiles, catalog = models)
        controller.start()
        models.models += ModelFile("m1", "/m1", 1)

        assertEquals(200, chat(port).statusCode())

        assertNull(profiles.status.value.lastResult)
        assertEquals(ProfileSource.NONE, profiles.status.value.source)
    }

    /** Unload takes a while, like the server stop in the real app. */
    private class SlowUnloadBackend(private val fake: FakeBackend, private val unloadMs: Long) : InferenceBackend by fake {
        val unloadStarted = kotlinx.coroutines.CompletableDeferred<Unit>()

        override suspend fun unload() {
            unloadStarted.complete(Unit)
            delay(unloadMs)
            fake.unload()
        }
    }

    @Test
    fun `a stop during a restart wins and leaves nothing running`() = runBlocking<Unit> {
        val slow = SlowUnloadBackend(FakeBackend(), unloadMs = 500)
        val port = freePort()
        settings.update { it.copy(port = port) }
        val controller = controller(backendFactory = { slow })
        controller.start()

        val restart = scope.async { controller.restart() }
        withTimeout(5_000) { slow.unloadStarted.await() }
        controller.stop()
        restart.await()

        assertEquals(ServerStatus.Stopped, controller.status.value)
        assertFailsWith<java.io.IOException> { health(port) }
    }

    @Test
    fun `a start refused while the standalone run ends in the same moment is not lost`() = runBlocking<Unit> {
        backend = FakeBackend(loadDelayMs = 60_000)
        settings.update { it.copy(port = freePort()) }
        val profiles = coordinator()
        var job: Job? = null
        lateinit var controller: ServerController
        // The refusal is logged before the status becomes Blocked: end the run exactly in that gap, so its
        // completion handler sees a status that is not yet Blocked.
        controller = controller(profiles = profiles, logHook = { message ->
            if ("only after the running optimization" in message) {
                controller.cancelOptimization()
                runBlocking { job!!.join() }
                Thread.sleep(200)
            }
        })
        job = assertNotNull(controller.startOptimization("m1"))
        withTimeout(5_000) { profiles.status.first { it.optimizing != null } }

        controller.start()

        controller.awaitStatus { it is ServerStatus.Running }
    }

    @Test
    fun `a cancel right after starting a manual run leaves a model loaded`() = runBlocking<Unit> {
        val blocking = StrictFailingBackend(FakeBackend(), blockStrict = true)
        settings.update { it.copy(port = freePort(), selectedModel = "m2") }
        val store = profileStore()
        store.recordAttempt(pixel, "m2", 1, AttemptOutcome.CANCELLED)
        val controller = controller(profiles = coordinator(store), backendFactory = { blocking })
        controller.start()
        controller.awaitLoaded("m2")

        val job = assertNotNull(controller.startOptimization("m1"))
        controller.cancelOptimization()
        job.join()

        controller.awaitStatus { (it as? ServerStatus.Running)?.engine.let { e -> e?.loaded != null && !e.optimizing } }
    }

    @Test
    fun `loadModel looks the model up off the caller thread`() = runBlocking<Unit> {
        val caller = Thread.currentThread()
        val lookups = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        val models = object : ModelCatalog {
            val inner = GrowingCatalog()
            override fun list(): List<ModelFile> = inner.list()
            override fun find(id: String): ModelFile? = inner.find(id).also { lookups += Thread.currentThread() }
        }
        val profiles = coordinator()
        settings.update { it.copy(port = freePort()) }
        val controller = controller(profiles = profiles, catalog = models)
        controller.start()
        models.inner.models += ModelFile("m1", "/m1", 1)
        lookups.clear()

        controller.loadModel("m1")

        assertTrue(lookups.isNotEmpty())
        assertTrue(lookups.none { it === caller }, "model lookup ran on the caller thread")
    }
}
