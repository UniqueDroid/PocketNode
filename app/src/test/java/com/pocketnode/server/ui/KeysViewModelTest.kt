package com.pocketnode.server.ui

import com.pocketnode.server.admin.ApiKeyStore
import com.pocketnode.server.admin.InMemoryKeyPersistence
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class KeysViewModelTest {
    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private suspend fun store() = ApiKeyStore(InMemoryKeyPersistence()).also { it.init() }

    @Test
    fun `create shows the secret once and dismiss clears it`() = runBlocking<Unit> {
        val store = store()
        val vm = KeysViewModel(store)
        vm.create("Laptop").join()
        val secret = assertNotNull(vm.createdSecret.value)
        assertTrue(Regex("pn_[0-9a-f]{32}").matches(secret), secret)
        assertEquals(listOf("Laptop"), vm.keys.value.map { it.name })
        assertNull(vm.message.value)
        vm.dismissSecret()
        assertNull(vm.createdSecret.value)
        // The list never carries the secret again.
        vm.refresh().join()
        assertNull(vm.createdSecret.value)
        assertTrue(vm.keys.value.none { it.hash == secret })
    }

    @Test
    fun `duplicate name shows the error text`() = runBlocking<Unit> {
        val vm = KeysViewModel(store())
        vm.create("Laptop").join()
        vm.dismissSecret()
        vm.create("laptop").join()
        assertEquals(KeysMessage.NameTaken, vm.message.value)
        assertNull(vm.createdSecret.value)
        assertEquals(1, vm.keys.value.size)
        vm.create("   ").join()
        assertEquals(KeysMessage.InvalidName, vm.message.value)
        vm.create("Phone").join()
        assertNull(vm.message.value)
        assertEquals(2, vm.keys.value.size)
    }

    @Test
    fun `rename with a taken name keeps the old name and reports it`() = runBlocking<Unit> {
        val vm = KeysViewModel(store())
        vm.create("A").join()
        vm.create("B").join()
        val b = vm.keys.value.single { it.name == "B" }
        vm.rename(b.id, "a").join()
        assertEquals(KeysMessage.NameTaken, vm.message.value)
        vm.rename(b.id, "C").join()
        assertNull(vm.message.value)
        assertEquals(setOf("A", "C"), vm.keys.value.map { it.name }.toSet())
    }

    @Test
    fun `block and delete update the list`() = runBlocking<Unit> {
        val vm = KeysViewModel(store())
        vm.create("A").join()
        vm.create("B").join()
        val a = vm.keys.value.single { it.name == "A" }
        vm.setBlocked(a.id, true).join()
        assertTrue(vm.keys.value.single { it.name == "A" }.blocked)
        vm.setBlocked(a.id, false).join()
        assertTrue(vm.keys.value.none { it.blocked })
        vm.delete(a.id).join()
        assertEquals(listOf("B"), vm.keys.value.map { it.name })
        // A key that vanished meanwhile is no error for the user; the list just refreshes.
        vm.delete(a.id).join()
        assertNull(vm.message.value)
        assertEquals(listOf("B"), vm.keys.value.map { it.name })
    }

    @Test
    fun `every action waits for the admin state to be ready`() = runBlocking<Unit> {
        val ready = CompletableDeferred<Unit>()
        val persistence = InMemoryKeyPersistence()
        val store = ApiKeyStore(persistence)
        val vm = KeysViewModel(store) { ready.await() }
        val job = vm.create("Laptop")
        assertTrue(job.isActive)
        assertEquals(0, persistence.saveCount)
        store.init()
        ready.complete(Unit)
        job.join()
        assertEquals(1, persistence.saveCount)
        assertTrue(vm.loaded.value)
    }

    @Test
    fun `a store that failed to load reports unavailable and writes nothing`() = runBlocking<Unit> {
        val persistence = object : com.pocketnode.server.admin.ApiKeyPersistence {
            var saves = 0
            override suspend fun load(): List<com.pocketnode.server.admin.ApiKey> = throw IllegalArgumentException("corrupt")
            override suspend fun save(keys: List<com.pocketnode.server.admin.ApiKey>) { saves++ }
        }
        val store = ApiKeyStore(persistence)
        runCatching { store.init() }
        val vm = KeysViewModel(store)
        vm.create("Laptop").join()
        assertEquals(KeysMessage.Unavailable, vm.message.value)
        assertEquals(0, persistence.saves)
    }

    @Test
    fun `a failure that is not a name problem does not claim the name is invalid`() = runBlocking<Unit> {
        val persistence = object : com.pocketnode.server.admin.ApiKeyPersistence {
            override suspend fun load(): List<com.pocketnode.server.admin.ApiKey> = emptyList()
            override suspend fun save(keys: List<com.pocketnode.server.admin.ApiKey>) = throw kotlinx.serialization.SerializationException("bad")
        }
        val store = ApiKeyStore(persistence).also { it.init() }
        val vm = KeysViewModel(store)
        vm.create("Laptop").join()
        assertEquals(KeysMessage.Failed, vm.message.value)
        assertNull(vm.createdSecret.value)
    }

    @Test
    fun `leaving the screen clears the secret so it cannot reappear later`() = runBlocking<Unit> {
        val vm = KeysViewModel(store())
        vm.create("Laptop").join()
        assertNotNull(vm.createdSecret.value)
        vm.dismissSecret() // what the screen does when it leaves the composition
        assertNull(vm.createdSecret.value)
    }
}
