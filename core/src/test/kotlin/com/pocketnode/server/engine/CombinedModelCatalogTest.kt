package com.pocketnode.server.engine

import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CombinedModelCatalogTest {
    @TempDir
    lateinit var root: File

    private fun dir(name: String) = File(root, name).apply { mkdirs() }
    private fun model(dir: File, name: String) = File(dir, name).apply { writeBytes(ByteArray(10)) }

    private fun combined(
        app: File,
        onDuplicate: (String, String) -> Unit = { _, _ -> },
        folder: () -> File?,
    ) = CombinedModelCatalog(DirectoryModelCatalog(app), folder, onDuplicate)

    @Test
    fun `lists app models before folder models`() {
        val app = dir("app")
        val ext = dir("ext")
        model(app, "zeta.litertlm")
        model(ext, "alpha.litertlm")
        assertEquals(listOf("zeta", "alpha"), combined(app) { ext }.list().map { it.id })
    }

    @Test
    fun `folder models are marked FOLDER`() {
        val app = dir("app")
        val ext = dir("ext")
        model(app, "a.litertlm")
        model(ext, "b.litertlm")
        val list = combined(app) { ext }.list()
        assertEquals(listOf(ModelSource.APP, ModelSource.FOLDER), list.map { it.source })
    }

    @Test
    fun `duplicate id keeps the app file and reports the folder file once per list call`() {
        val app = dir("app")
        val ext = dir("ext")
        val appFile = model(app, "same.litertlm")
        val extFile = model(ext, "same.litertlm")
        val reports = mutableListOf<Pair<String, String>>()
        val catalog = combined(app, { id, path -> reports += id to path }) { ext }
        val list = catalog.list()
        assertEquals(1, list.size)
        assertEquals(appFile.absolutePath, list.single().path)
        assertEquals(ModelSource.APP, list.single().source)
        assertEquals(listOf("same" to extFile.absolutePath), reports)
        catalog.list()
        assertEquals(2, reports.size)
    }

    @Test
    fun `null folder lists only app models`() {
        val app = dir("app")
        model(app, "a.litertlm")
        assertEquals(listOf("a"), combined(app) { null }.list().map { it.id })
    }

    @Test
    fun `missing or unreadable folder lists only app models`() {
        val app = dir("app")
        model(app, "a.litertlm")
        val notADir = model(root, "plain.litertlm")
        assertEquals(listOf("a"), combined(app) { File(root, "missing") }.list().map { it.id })
        assertEquals(listOf("a"), combined(app) { notADir }.list().map { it.id })
    }

    @Test
    fun `folder lambda that throws counts as no folder`() {
        val app = dir("app")
        model(app, "a.litertlm")
        val catalog = combined(app) { throw SecurityException("revoked") }
        assertEquals(listOf("a"), catalog.list().map { it.id })
        assertEquals("a", catalog.find("a")?.id)
    }

    @Test
    fun `find rejects traversal ids`() {
        val app = dir("app")
        val ext = dir("ext")
        model(app, "a.litertlm")
        model(ext, "b.litertlm")
        val catalog = combined(app) { ext }
        assertNull(catalog.find("../x"))
        assertNull(catalog.find("a/b"))
        assertNull(catalog.find(""))
    }

    @Test
    fun `find returns a folder model by id`() {
        val app = dir("app")
        val ext = dir("ext")
        val f = model(ext, "b.litertlm")
        val found = combined(app) { ext }.find("b")
        assertEquals(ModelFile("b", f.absolutePath, 10, ModelSource.FOLDER), found)
    }

    @Test
    fun `folder is read on every call`() {
        val app = dir("app")
        val ext = dir("ext")
        model(ext, "b.litertlm")
        var current: File? = null
        val catalog = combined(app) { current }
        assertEquals(emptyList(), catalog.list())
        current = ext
        assertEquals(listOf("b"), catalog.list().map { it.id })
    }
}
