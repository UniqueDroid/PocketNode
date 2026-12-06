package com.pocketnode.server.ui

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.CombinedModelCatalog
import com.pocketnode.server.engine.DirectoryModelCatalog
import com.pocketnode.server.engine.EngineError
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.EngineState
import com.pocketnode.server.engine.LoadedModel
import com.pocketnode.server.engine.ModelCapabilities
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.models.DownloadResult
import com.pocketnode.server.models.FailureReason
import com.pocketnode.server.models.FileNotReadableException
import com.pocketnode.server.models.ModelImporter
import com.pocketnode.server.service.ServerStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.coroutines.EmptyCoroutineContext
import com.pocketnode.server.hardware.LoadProgress
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ModelsViewModelTest {
    @TempDir
    lateinit var dir: File
    private val status = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
    private val loaded = mutableListOf<String>()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun file(name: String, bytes: Int = 3 * 1024 * 1024) = File(dir, name).writeBytes(ByteArray(bytes))

    private fun viewModel(
        io: CoroutineDispatcher = Dispatchers.Unconfined,
        load: suspend (String, Boolean) -> Unit = { id, force -> loaded += if (force) "$id:force" else id },
    ) = ModelsViewModel(
        catalog = DirectoryModelCatalog(dir),
        importer = ModelImporter(dir),
        status = status,
        loadModel = load,
        io = io,
        startDownload = { url, _ -> startedDownloads += url; DownloadResult.Started("x") },
        cancelDownload = { cancelled += it },
    )

    private val cancelled = mutableListOf<String>()

    private val startedDownloads = mutableListOf<String>()

    @Test
    fun `the folder is listed on the io dispatcher`() {
        file("eins.litertlm")
        val io = StandardTestDispatcher()
        val vm = viewModel(io)
        assertEquals(emptyList<ModelRow>(), vm.state.value.models)
        io.scheduler.advanceUntilIdle()
        assertEquals(listOf("eins"), vm.state.value.models.map { it.id })
    }

    @Test
    fun `rows mark the loaded and the loading model`() {
        val files = listOf(ModelFile("a", "/a", 2 * 1024 * 1024), ModelFile("b", "/b", 1), ModelFile("c", "/c", 1))
        val engine = EngineState(loaded = LoadedModel("a", Accelerator.GPU, 1), loading = "b")
        assertEquals(
            listOf(ModelRow("a", 2, loaded = true, loading = false), ModelRow("b", 0, false, true), ModelRow("c", 0, false, false)),
            modelRows(files, engine),
        )
        assertEquals(listOf(false), modelRows(listOf(ModelFile("a", "/a", 1)), null).map { it.loaded })
    }

    @Test
    fun `models that read images are marked, read on the io dispatcher`() {
        file("eins.litertlm")
        file("zwei.litertlm")
        val io = StandardTestDispatcher()
        val readOn = mutableListOf<String>()
        val vm = ModelsViewModel(
            catalog = DirectoryModelCatalog(dir),
            importer = ModelImporter(dir),
            status = status,
            loadModel = { _, _ -> },
            io = io,
            capabilities = { readOn += it.id; ModelCapabilities(vision = it.id == "zwei") },
        )
        assertEquals(emptyList<String>(), readOn, "nothing is read before the io dispatcher runs")
        io.scheduler.advanceUntilIdle()
        assertEquals(mapOf("eins" to false, "zwei" to true), vm.state.value.models.associate { it.id to it.vision })
    }

    @Test
    fun `load progress shares the engine baseline, rises, and clears with the load`() = runTest {
        var rss = 2_000L
        val vm = ModelsViewModel(
            catalog = DirectoryModelCatalog(dir), importer = ModelImporter(dir), status = status,
            loadModel = { _, _ -> }, io = Dispatchers.Unconfined, readRss = { rss }, sampleContext = EmptyCoroutineContext,
        )
        status.value = ServerStatus.Running(8080, EngineState(loading = "b", loadingRequiredBytes = null, loadStartRssBytes = 1_000L))
        // collector starts mid-load: baseline stays the engine's, not "now"
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.loadProgress.collect {} }
        runCurrent()
        assertEquals(LoadProgress(1_000, null), vm.loadProgress.value)
        assertNull(vm.loadProgress.value?.fraction)
        status.value = ServerStatus.Running(8080, EngineState(loading = "b", loadingRequiredBytes = 4_000L, loadStartRssBytes = 1_000L))
        runCurrent()
        assertEquals(0.25f, vm.loadProgress.value?.fraction)
        rss = 3_000L
        advanceTimeBy(250); runCurrent()
        assertEquals(0.5f, vm.loadProgress.value?.fraction)
        // failure or cancel: all load fields are cleared together
        status.value = ServerStatus.Running(8080, EngineState())
        runCurrent()
        assertNull(vm.loadProgress.value)
    }

    @Test
    fun `list reflects the models folder`() {
        file("eins.litertlm")
        val vm = viewModel()
        assertEquals(listOf("eins"), vm.state.value.models.map { it.id })
        assertEquals(3, vm.state.value.models.single().sizeMb)
    }

    @Test
    fun `delete is refused for the loaded model`() {
        file("eins.litertlm")
        status.value = ServerStatus.Running(8080, EngineState(loaded = LoadedModel("eins", Accelerator.GPU, 1)))
        val vm = viewModel()
        vm.delete("eins")
        assertEquals(ModelsMessage.DeleteLoaded("eins"), vm.state.value.message)
        assertTrue(File(dir, "eins.litertlm").exists())
    }

    @Test
    fun `delete removes an unloaded model`() {
        file("eins.litertlm")
        val vm = viewModel()
        vm.delete("eins")
        assertEquals(emptyList(), vm.state.value.models)
    }

    @Test
    fun `folder models are marked and cannot be deleted`() {
        val external = File(dir, "external").apply { mkdirs() }
        File(external, "ext.litertlm").writeBytes(ByteArray(3 * 1024 * 1024))
        file("own.litertlm")
        val vm = ModelsViewModel(
            catalog = CombinedModelCatalog(DirectoryModelCatalog(dir), folder = { external }),
            importer = ModelImporter(dir),
            status = status,
            loadModel = { id, _ -> loaded += id },
            io = Dispatchers.Unconfined,
        )
        assertEquals(listOf("own" to false, "ext" to true), vm.state.value.models.map { it.id to it.fromFolder })
        vm.delete("ext")
        assertTrue(File(external, "ext.litertlm").exists())
        assertEquals(listOf("own", "ext"), vm.state.value.models.map { it.id })
        assertEquals(null, vm.state.value.message)
    }

    @Test
    fun `a change of the model folder refreshes the list`() {
        val external = File(dir, "external").apply { mkdirs() }
        val folder = MutableStateFlow<String?>(null)
        var current: File? = null
        val vm = ModelsViewModel(
            catalog = CombinedModelCatalog(DirectoryModelCatalog(dir), folder = { current }),
            importer = ModelImporter(dir),
            status = status,
            loadModel = { _, _ -> },
            io = Dispatchers.Unconfined,
            modelFolder = folder,
        )
        assertEquals(emptyList(), vm.state.value.models)
        File(external, "ext.litertlm").writeBytes(ByteArray(1024))
        current = external
        folder.value = external.path
        assertEquals(listOf("ext"), vm.state.value.models.map { it.id })
    }

    @Test
    fun `import result NameTaken becomes a message`() = runTest {
        file("eins.litertlm")
        val vm = viewModel()
        vm.import("eins.litertlm") { ByteArrayInputStream(ByteArray(10)) }.join()
        assertEquals(ModelsMessage.NameTaken("eins"), vm.state.value.message)
        assertEquals(null, vm.state.value.importProgressMb)
    }

    @Test
    fun `successful import refreshes the list`() = runTest {
        val vm = viewModel()
        vm.import("new.litertlm") { ByteArrayInputStream(ByteArray(2 * 1024 * 1024)) }.join()
        assertEquals(listOf("new"), vm.state.value.models.map { it.id })
        assertEquals(ModelsMessage.Imported("new"), vm.state.value.message)
        assertEquals(null, vm.state.value.importProgressMb)
    }

    @Test
    fun `load needs a running server`() {
        file("eins.litertlm")
        val vm = viewModel()
        vm.load("eins")
        assertEquals(ModelsMessage.ServerStopped, vm.state.value.message)
        status.value = ServerStatus.Running(8080, EngineState())
        vm.load("eins")
        assertEquals(listOf("eins"), loaded)
    }

    @Test
    fun `engine failures on load carry their error code and values`() {
        file("eins.litertlm")
        status.value = ServerStatus.Running(8080, EngineState())
        val vm = viewModel(load = { _, _ -> throw EngineException.InsufficientMemory("eins", 2600, 900) })
        vm.load("eins")
        assertEquals(
            ModelsMessage.LoadFailed("eins", EngineError("insufficient_memory", "Not enough free memory for 'eins': 2600 MB needed, 900 MB free", modelId = "eins", requiredMb = 2600, availableMb = 900)),
            vm.state.value.message,
        )
    }

    @Test
    fun `load anyway repeats the load with force and clears the message`() {
        file("eins.litertlm")
        status.value = ServerStatus.Running(8080, EngineState())
        val vm = viewModel(load = { id, force ->
            loaded += if (force) "$id:force" else id
            if (!force) throw EngineException.InsufficientMemory(id, 7920, 7475)
        })
        vm.load("eins")
        assertIs<ModelsMessage.LoadFailed>(vm.state.value.message)
        assertTrue(loadAnywayOffered(vm.state.value.message!!))
        vm.loadAnyway("eins")
        assertEquals(listOf("eins", "eins:force"), loaded)
        assertNull(vm.state.value.message)
    }

    @Test
    fun `load anyway is offered only for a lack of memory`() {
        assertTrue(loadAnywayOffered(ModelsMessage.LoadFailed("x", EngineError("insufficient_memory", "m", modelId = "x", requiredMb = 1, availableMb = 0))))
        assertFalse(loadAnywayOffered(ModelsMessage.LoadFailed("x", EngineError("model_load_failed", "m", modelId = "x"))))
        assertFalse(loadAnywayOffered(ModelsMessage.ServerStopped))
    }

    @Test
    fun `other failures on load keep the raw message`() {
        file("eins.litertlm")
        status.value = ServerStatus.Running(8080, EngineState())
        val vm = viewModel(load = { _, _ -> throw IllegalStateException("boom") })
        vm.load("eins")
        assertEquals(ModelsMessage.LoadFailed("eins", EngineError("load_failed", "boom")), vm.state.value.message)
    }

    @Test
    fun `failure to open the file becomes a message instead of a crash`() = runTest {
        val vm = viewModel()
        vm.import("x.litertlm") { throw SecurityException("Access revoked") }.join()
        assertEquals(ModelsMessage.ImportFailed(FailureReason.Raw("Access revoked")), vm.state.value.message)
        assertEquals(null, vm.state.value.importProgressMb)
    }

    @Test
    fun `unopenable file becomes a typed reason`() = runTest {
        val vm = viewModel()
        vm.import("x.litertlm") { throw FileNotReadableException() }.join()
        assertEquals(ModelsMessage.ImportFailed(FailureReason.FileNotReadable), vm.state.value.message)
    }

    @Test
    fun `rejected download url becomes a message`() {
        val vm = viewModel()
        vm.download("http://example.com/model.task", null)
        assertEquals(ModelsMessage.DownloadRejected(FailureReason.OnlyHttpsModelLinks), vm.state.value.message)
        assertEquals(emptyList<String>(), startedDownloads)
    }

    @Test
    fun `a download can be cancelled`() {
        viewModel().cancelDownload("gemma")
        assertEquals(listOf("gemma"), cancelled)
    }
}
