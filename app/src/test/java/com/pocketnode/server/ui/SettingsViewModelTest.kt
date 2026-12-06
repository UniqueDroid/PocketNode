package com.pocketnode.server.ui

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.pocketnode.server.engine.EngineState
import com.pocketnode.server.models.EXTERNAL_STORAGE_AUTHORITY
import com.pocketnode.server.hardware.NetworkAddress
import com.pocketnode.server.service.ServerStatus
import com.pocketnode.server.settings.AcceleratorPreference
import com.pocketnode.server.settings.SettingsChanges
import com.pocketnode.server.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlinx.coroutines.flow.first
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    @TempDir
    lateinit var dir: File
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val status = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
    private var restarts = 0
    private val store by lazy { SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { File(dir, "s.preferences_pb") }) }

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = runBlocking {
        // Cancel first: collectors of the ViewModel resume on Main when the DataStore scope ends.
        scope.coroutineContext[Job]!!.cancelAndJoin()
        Dispatchers.resetMain()
    }

    private val passwordHash = MutableStateFlow<String?>(null)
    private val passwordWrites = mutableListOf<String?>()
    private var addresses = listOf(NetworkAddress("Tailscale", "100.101.102.103"), NetworkAddress("WLAN", "192.168.1.5"))

    private fun viewModel() = SettingsViewModel(
        store,
        SettingsChanges(store, isRunning = { status.value is ServerStatus.Running }, restart = { restarts++ }),
        passwordHash = passwordHash,
        setPassword = { passwordWrites += it; passwordHash.value = it?.let { _ -> "hash" } },
        addresses = { addresses },
    )

    @Test
    fun `invalid port is rejected with a message and not saved`() = runBlocking {
        val vm = viewModel()
        for (text in listOf("80", "abc", "70000", "")) {
            vm.setPort(text).join()
            assertEquals(SettingsMessage.InvalidPort, vm.message.value)
        }
        assertEquals(8080, store.current().port)
        assertEquals(0, restarts)
    }

    @Test
    fun `choosing and clearing the folder updates settings`() = runBlocking {
        val vm = viewModel()
        vm.onFolderPicked(EXTERNAL_STORAGE_AUTHORITY, "primary:AI-Modelle", "/storage/emulated/0").join()
        assertEquals("/storage/emulated/0/AI-Modelle", store.current().modelFolder)
        assertEquals(null, vm.message.value)
        // A rejected id keeps the old folder and sets a message.
        vm.onFolderPicked(EXTERNAL_STORAGE_AUTHORITY, "msf:123", "/storage/emulated/0").join()
        assertEquals("/storage/emulated/0/AI-Modelle", store.current().modelFolder)
        assertEquals(SettingsMessage.FolderNotOnDevice, vm.message.value)
        vm.onFolderPicked(EXTERNAL_STORAGE_AUTHORITY, null, "/storage/emulated/0").join()
        assertEquals(SettingsMessage.FolderNotOnDevice, vm.message.value)
        vm.onFolderPicked("com.example.cloud.documents", "primary:Evil", "/storage/emulated/0").join()
        assertEquals("/storage/emulated/0/AI-Modelle", store.current().modelFolder)
        assertEquals(SettingsMessage.FolderNotOnDevice, vm.message.value)
        // A good pick clears the message; clearing removes the folder. Neither restarts the server.
        status.value = ServerStatus.Running(8080, EngineState())
        vm.onFolderPicked(EXTERNAL_STORAGE_AUTHORITY, "1A2B-3C4D:Models", "/storage/emulated/0").join()
        assertEquals("/storage/1A2B-3C4D/Models", store.current().modelFolder)
        assertEquals(null, vm.message.value)
        vm.clearFolder().join()
        assertEquals(null, store.current().modelFolder)
        assertEquals(0, restarts)
    }

    @Test
    fun `changing the port restarts a running server`() = runBlocking {
        status.value = ServerStatus.Running(8080, EngineState())
        val vm = viewModel()
        vm.setPort("9090").join()
        assertEquals(9090, store.current().port)
        assertEquals(1, restarts)
        assertEquals(null, vm.message.value)
    }

    @Test
    fun `changing the port does not start a stopped server`() = runBlocking {
        val vm = viewModel()
        vm.setPort("9090").join()
        assertEquals(9090, store.current().port)
        assertEquals(0, restarts)
    }

    @Test
    fun `accelerator change restarts a running server`() = runBlocking {
        status.value = ServerStatus.Running(8080, EngineState())
        val vm = viewModel()
        vm.setAccelerator(AcceleratorPreference.CPU).join()
        assertEquals(AcceleratorPreference.CPU, store.current().accelerator)
        assertEquals(1, restarts)
    }

    @Test
    fun `auth switch needs no restart`() = runBlocking {
        status.value = ServerStatus.Running(8080, EngineState())
        viewModel().setAuthDisabled(true).join()
        assertEquals(true, store.current().authDisabled)
        assertEquals(0, restarts)
    }

    @Test
    fun `idle unload change restarts a running server`() = runBlocking {
        status.value = ServerStatus.Running(8080, EngineState())
        viewModel().setIdleUnloadMinutes(30).join()
        assertEquals(30, store.current().idleUnloadMinutes)
        assertEquals(1, restarts)
    }

    @Test
    fun `autostart is saved without a restart`() = runBlocking {
        status.value = ServerStatus.Running(8080, EngineState())
        viewModel().setAutostart(true).join()
        assertEquals(true, store.current().autostart)
        assertEquals(0, restarts)
    }

    @Test
    fun `switching conversation reuse does not restart the server`() = runBlocking {
        status.value = ServerStatus.Running(8080, EngineState())
        val vm = viewModel()
        vm.setConversationReuse(false).join()
        assertEquals(false, store.current().conversationReuse)
        vm.setConversationReuse(true).join()
        assertEquals(true, store.current().conversationReuse)
        assertEquals(0, restarts)
    }

    @Test
    fun `switching internet access does not restart the server`() = runBlocking {
        status.value = ServerStatus.Running(8080, EngineState())
        val vm = viewModel()
        vm.setInternetAccess(false).join()
        assertEquals(false, store.current().internetAccess)
        vm.setInternetAccess(true).join()
        assertEquals(true, store.current().internetAccess)
        assertEquals(0, restarts)
    }

    @Test
    fun `changing the context size does not restart the server`() = runBlocking {
        status.value = ServerStatus.Running(8080, EngineState())
        viewModel().setContextTokens(65536).join()
        assertEquals(65536, store.current().contextTokens)
        assertEquals(0, restarts)
    }

    @Test
    fun `admin password shorter than 8 is refused with a message`() = runBlocking<Unit> {
        val vm = viewModel()
        vm.setAdminPassword("1234567", "1234567").join()
        assertEquals(PasswordMessage.TooShort, vm.passwordMessage.value)
        assertEquals(emptyList(), passwordWrites)
    }

    @Test
    fun `admin password needs the same text twice`() = runBlocking<Unit> {
        val vm = viewModel()
        vm.setAdminPassword("longenough1", "longenough2").join()
        assertEquals(PasswordMessage.Mismatch, vm.passwordMessage.value)
        assertEquals(emptyList(), passwordWrites)
        vm.setAdminPassword("longenough1", "longenough1").join()
        assertNull(vm.passwordMessage.value)
        assertEquals(listOf<String?>("longenough1"), passwordWrites)
        assertEquals(true, vm.adminPasswordSet.first { it != null })
    }

    @Test
    fun `removing the admin password writes null`() = runBlocking<Unit> {
        passwordHash.value = "hash"
        val vm = viewModel()
        assertEquals(true, vm.adminPasswordSet.first { it != null })
        vm.removeAdminPassword().join()
        assertEquals(listOf<String?>(null), passwordWrites)
        assertEquals(false, vm.adminPasswordSet.first { it == false })
    }

    @Test
    fun `a failing password write shows a failure message`() = runBlocking<Unit> {
        val vm = SettingsViewModel(
            store,
            SettingsChanges(store, isRunning = { false }, restart = {}),
            setPassword = { throw java.io.IOException("disk full") },
        )
        vm.setAdminPassword("longenough1", "longenough1").join()
        assertEquals(PasswordMessage.Failed, vm.passwordMessage.value)
    }

    @Test
    fun `settings shows the admin address with the current port`() = runBlocking<Unit> {
        val vm = viewModel()
        assertEquals("http://192.168.1.5:8080/admin/", vm.adminAddress.first { it != null })
        vm.setPort("9090").join()
        assertEquals("http://192.168.1.5:9090/admin/", vm.adminAddress.first { it?.contains(":9090") == true })
    }

    @Test
    fun `the admin address is absent without a network address`() {
        assertNull(adminAddress(emptyList(), 8080))
        assertEquals("http://10.0.0.2:8080/admin/", adminAddress(listOf(NetworkAddress("Ethernet", "10.0.0.2"), NetworkAddress("Tailscale", "100.1.1.1")), 8080))
    }

    @Test
    fun `a failing password removal shows a failure message`() = runBlocking<Unit> {
        val vm = SettingsViewModel(
            store,
            SettingsChanges(store, isRunning = { false }, restart = {}),
            setPassword = { throw java.io.IOException("disk full") },
        )
        vm.removeAdminPassword().join()
        assertEquals(PasswordMessage.Failed, vm.passwordMessage.value)
    }
}
